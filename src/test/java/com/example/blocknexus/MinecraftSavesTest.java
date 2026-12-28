package com.example.blocknexus;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.logging.Logger;
import java.util.zip.GZIPOutputStream;

import static com.example.blocknexus.TransferLab.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class MinecraftSavesTest {
    @TempDir Path root;
    private final MinecraftSaves.Checkpoint checkpoint = mock(MinecraftSaves.Checkpoint.class);
    private final java.util.Set<MinecraftSaves.Position> expected = java.util.Set.of(new MinecraftSaves.Position(-1, 2));

    private MinecraftSaves.WorldBatch request(MinecraftSaves saves, org.bukkit.World world, MinecraftSaves.Cause cause) {
        var batch = saves.batch(world, cause);
        batch.chunks.addAll(expected);
        return batch;
    }

    private void verifyCheckpoints(org.bukkit.World world, int count) {
        verify(checkpoint, times(count)).persist(world, expected);
        verify(world, never()).save(anyBoolean());
        verify(world, never()).save();
        verify(world, never()).setAutoSave(anyBoolean());
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(booleans = {false, true})
    void worldReadyBytesAreStagedButNeverPublishedBeforeFlush(boolean failed) throws Exception {
        try (var lab = new TransferLab(root)) {
            lab.recover();
            var server = mock(org.bukkit.Server.class);
            var scheduler = mock(org.bukkit.scheduler.BukkitScheduler.class);
            var world = mock(org.bukkit.World.class);
            when(lab.plugin.namespace()).thenReturn("blocknexus");
            when(lab.plugin.getServer()).thenReturn(server);
            when(server.getScheduler()).thenReturn(scheduler);
            when(server.getPluginManager()).thenReturn(mock(org.bukkit.plugin.PluginManager.class));
            when(world.getUID()).thenReturn(A);
            when(world.isAutoSave()).thenReturn(true);
            when(server.getWorld(A)).thenReturn(world);
            var saves = new MinecraftSaves(lab.plugin, checkpoint);
            var fifo = new ArrayDeque<Runnable>();
            var writer = new DurableTransfers(lab.box, fifo::add, e -> fail("blocked SQL"), Logger.getGlobal());
            var receipt = writer.apply(lab.box.entry(A, STONE, null, 5, 5, -1, "world"),
                requested -> 2, e -> assertEquals(2, e.change()), () -> request(saves, world, MinecraftSaves.Cause.PICKUP));
            var deadline = System.nanoTime() + 2_000_000_000L;
            while (lab.files(".tmp").isEmpty() && System.nanoTime() < deadline) Thread.sleep(5);
            assertEquals(1, lab.files(".tmp").size());
            assertTrue(lab.files(".ready").isEmpty());
            assertEquals(2, lab.box.read(lab.box.unconfirmed().getFirst()).change());
            assertFalse(receipt.committed().toCompletableFuture().isDone());
            doAnswer(call -> {
                assertTrue(lab.files(".ready").isEmpty());
                if (failed) throw new IllegalStateException("failed world flush");
                return null;
            }).when(checkpoint).persist(world, expected);
            saves.close();
            verifyCheckpoints(world, 1);
            assertTrue(lab.files(".tmp").isEmpty());
            if (failed) {
                assertTrue(lab.files(".ready").isEmpty());
                assertEquals(1, lab.box.unconfirmed().size());
                assertFalse(writer.accepting());
                fifo.remove().run();
                assertTrue(receipt.committed().toCompletableFuture().isCompletedExceptionally());
            } else {
                assertEquals(2, lab.box.read(lab.box.ready().getFirst()).change());
                assertFalse(receipt.committed().toCompletableFuture().isDone());
            }
        }
    }

    @Test void longerIntervalBatchesOrdinaryWorkButNeverDelaysFirstOrUrgentFlush() {
        var plugin = mock(NexusPlugin.class);
        var server = mock(org.bukkit.Server.class);
        var scheduler = mock(org.bukkit.scheduler.BukkitScheduler.class);
        var world = mock(org.bukkit.World.class);
        when(plugin.namespace()).thenReturn("blocknexus");
        when(plugin.worldSaveIntervalTicks()).thenReturn(60);
        when(plugin.getServer()).thenReturn(server);
        when(server.getScheduler()).thenReturn(scheduler);
        when(server.getPluginManager()).thenReturn(mock(org.bukkit.plugin.PluginManager.class));
        when(world.getUID()).thenReturn(A);
        when(server.getWorld(A)).thenReturn(world);
        when(world.isAutoSave()).thenReturn(true);
        var tasks = new ArrayDeque<Runnable>();
        var delays = new ArrayDeque<Long>();
        when(scheduler.runTaskLater(eq(plugin), any(Runnable.class), anyLong())).thenAnswer(call -> {
            tasks.add(call.getArgument(1));
            delays.add(call.getArgument(2));
            return null;
        });
        var saves = new MinecraftSaves(plugin, checkpoint);
        var first = request(saves, world, MinecraftSaves.Cause.PICKUP);
        assertEquals(1L, delays.remove());
        tasks.remove().run();
        first.join();
        var ordinary = request(saves, world, MinecraftSaves.Cause.PICKUP);
        assertSame(ordinary, request(saves, world, MinecraftSaves.Cause.PLACEMENT));
        assertEquals(1, tasks.size());
        long delay = delays.remove();
        assertTrue(delay > 20 && delay <= 60);
        assertSame(ordinary, request(saves, world, MinecraftSaves.Cause.CRAFT_DROP));
        verify(scheduler).runTask(eq(plugin), any(Runnable.class));
        saves.close();
        ordinary.join();
        tasks.remove().run();
        verifyCheckpoints(world, 2);
    }

    @Test void urgentTransfersPromoteOnceAndStaleTaskCannotFlushNextBatch() {
        var plugin = mock(org.bukkit.plugin.java.JavaPlugin.class);
        var server = mock(org.bukkit.Server.class);
        var scheduler = mock(org.bukkit.scheduler.BukkitScheduler.class);
        var world = mock(org.bukkit.World.class);
        when(plugin.namespace()).thenReturn("blocknexus");
        when(plugin.getServer()).thenReturn(server);
        when(server.getScheduler()).thenReturn(scheduler);
        when(server.getPluginManager()).thenReturn(mock(org.bukkit.plugin.PluginManager.class));
        when(world.getUID()).thenReturn(A);
        when(server.getWorld(A)).thenReturn(world);
        var saves = new MinecraftSaves(plugin, checkpoint);
        var later = new ArrayDeque<Runnable>();
        var urgent = new ArrayDeque<Runnable>();
        when(scheduler.runTaskLater(eq(plugin), any(Runnable.class), anyLong())).thenAnswer(call -> {
            later.add(call.getArgument(1));
            return null;
        });
        when(scheduler.runTask(eq(plugin), any(Runnable.class))).thenAnswer(call -> {
            urgent.add(call.getArgument(1));
            return null;
        });
        var first = request(saves, world, MinecraftSaves.Cause.PICKUP);
        later.remove().run();
        first.join();
        var batch = request(saves, world, MinecraftSaves.Cause.PICKUP);
        for (int i = 0; i < 100; i++) assertSame(batch, request(saves, world, MinecraftSaves.Cause.CRAFT_DROP));
        assertEquals(1, urgent.size());
        assertFalse(batch.isDone());
        urgent.remove().run();
        batch.join();
        var next = request(saves, world, MinecraftSaves.Cause.CRAFT_DROP);
        assertSame(next, request(saves, world, MinecraftSaves.Cause.CRAFT_DROP));
        assertTrue(urgent.isEmpty());
        later.remove().run();
        assertFalse(next.isDone());
        later.remove().run();
        next.join();
        verifyCheckpoints(world, 3);
        verify(world, never()).save();
    }

    @Test void failedPaperFlushPreservesDisabledAutosaveAndLeavesWholeBatchUnconfirmed() {
        var plugin = mock(org.bukkit.plugin.java.JavaPlugin.class);
        var server = mock(org.bukkit.Server.class);
        var scheduler = mock(org.bukkit.scheduler.BukkitScheduler.class);
        var plugins = mock(org.bukkit.plugin.PluginManager.class);
        var world = mock(org.bukkit.World.class);
        when(plugin.getName()).thenReturn("BlockNexus");
        when(plugin.namespace()).thenReturn("blocknexus");
        when(plugin.getServer()).thenReturn(server);
        when(server.getScheduler()).thenReturn(scheduler);
        when(server.getPluginManager()).thenReturn(plugins);
        when(world.getUID()).thenReturn(A);
        when(server.getWorld(A)).thenReturn(world);
        var automatic = new java.util.concurrent.atomic.AtomicBoolean();
        when(world.isAutoSave()).thenAnswer(call -> automatic.get());
        doAnswer(call -> { automatic.set(call.getArgument(0)); return null; }).when(world).setAutoSave(anyBoolean());
        var failure = new IllegalStateException("injected Paper flush failure");
        doAnswer(call -> {
            assertFalse(world.isAutoSave());
            throw failure;
        }).when(checkpoint).persist(world, expected);
        var saves = new MinecraftSaves(plugin, checkpoint);
        var batch = request(saves, world, MinecraftSaves.Cause.PICKUP);
        assertSame(batch, request(saves, world, MinecraftSaves.Cause.PICKUP));
        assertFalse(batch.isDone());
        saves.close();
        var rejected = assertThrows(java.util.concurrent.CompletionException.class, batch::join);
        assertFalse(automatic.get());
        assertSame(failure, rejected.getCause());
        verifyCheckpoints(world, 1);
        verify(world, never()).save();
    }

    @Test void mixedBatchIncludesEarlierItemPositionsMergeTargetAndAllPlacedBlocks() {
        var plugin = mock(org.bukkit.plugin.java.JavaPlugin.class);
        var server = mock(org.bukkit.Server.class);
        var world = mock(org.bukkit.World.class);
        when(plugin.namespace()).thenReturn("blocknexus");
        when(plugin.getServer()).thenReturn(server);
        when(server.getPluginManager()).thenReturn(mock(org.bukkit.plugin.PluginManager.class));
        when(server.getScheduler()).thenReturn(mock(org.bukkit.scheduler.BukkitScheduler.class));
        when(world.getUID()).thenReturn(A);
        when(server.getWorld(A)).thenReturn(world);
        var saves = new MinecraftSaves(plugin, checkpoint);
        var source = mock(org.bukkit.entity.Item.class);
        var target = mock(org.bukkit.entity.Item.class);
        when(source.getWorld()).thenReturn(world);
        when(target.getWorld()).thenReturn(world);
        var location = new org.bukkit.Location(world, -0.5, 10, 32);
        when(source.getLocation(any(org.bukkit.Location.class))).thenReturn(location);
        when(target.getLocation(any(org.bukkit.Location.class))).thenReturn(new org.bukkit.Location(world, 32, 10, 0));
        var added = mock(com.destroystokyo.paper.event.entity.EntityAddToWorldEvent.class);
        when(added.getEntity()).thenReturn(source);
        saves.added(added);
        location.setX(19);
        saves.sample(null);
        location.setX(1);
        var future = saves.item(source, MinecraftSaves.Cause.DROP);
        var merge = mock(org.bukkit.event.entity.ItemMergeEvent.class);
        when(merge.getEntity()).thenReturn(source);
        when(merge.getTarget()).thenReturn(target);
        saves.merge(merge);
        assertSame(future, saves.blocks(java.util.List.of(new org.bukkit.Location(world, 15, 5, -1),
            new org.bukkit.Location(world, 16, 5, -1), new org.bukkit.Location(world, 16, 6, -1))));
        verifyNoInteractions(checkpoint);
        saves.close();
        future.join();
        verify(checkpoint).persist(world, java.util.Set.of(
            new MinecraftSaves.Position(-1, 2), new MinecraftSaves.Position(1, 2), new MinecraftSaves.Position(0, 2),
            new MinecraftSaves.Position(2, 0), new MinecraftSaves.Position(0, -1), new MinecraftSaves.Position(1, -1)));
        verifyNoMoreInteractions(checkpoint);
        verify(world, never()).save();
        verify(world, never()).save(anyBoolean());
    }

    @Test void onlyActualSavedQuantityBecomesReplayableBehindBlockedWriter() throws Exception {
        try (var lab = new TransferLab(root)) {
            lab.recover();
            var fifo = new ArrayDeque<Runnable>();
            var writer = new DurableTransfers(lab.box, fifo::add, entry -> fail("blocked SQL"), Logger.getGlobal());
            var caller = Thread.currentThread();
            var saves = new java.util.concurrent.atomic.AtomicInteger();
            var result = writer.applyInventory(lab.box.entry(A, STONE, null, 8, 8, -1, "deposit"),
                requested -> 3, actual -> assertEquals(3, actual.balance()), () -> {
                    assertSame(caller, Thread.currentThread());
                    saves.incrementAndGet();
                    try {
                        assertTrue(lab.files(".ready").isEmpty());
                        assertEquals(3, lab.box.read(lab.box.unconfirmed().getFirst()).change());
                    } catch (IOException failure) {
                        fail(failure);
                    }
                });
            assertEquals(1, saves.get());
            assertEquals(3, result.accepted());
            assertFalse(result.committed().toCompletableFuture().isDone());
            assertEquals(1, fifo.size());
            assertEquals(3, lab.box.read(lab.box.ready().getFirst()).change());
            assertTrue(lab.files(".tmp").isEmpty());
        }
        for (int restart = 0; restart < 2; restart++) {
            try (var boot = new TransferLab(root)) {
                boot.recover();
                boot.clean();
                assertEquals(3, boot.sql("SELECT SUM(amount) FROM nexus_storage"));
                assertEquals(3, boot.sql("SELECT SUM(amount) FROM nexus_lifetime_player_totals"));
                assertEquals(1, boot.sql("SELECT last_sequence FROM nexus_transfer_cursors"));
            }
        }
    }

    @Test void cancelledInventoryEffectCannotPublishPlannedQuantity() throws Exception {
        try (var lab = new TransferLab(root)) {
            lab.recover();
            var fifo = new ArrayDeque<Runnable>();
            var writer = new DurableTransfers(lab.box, fifo::add, entry -> fail("blocked SQL"), Logger.getGlobal());
            var receipt = writer.applyInventory(lab.box.entry(A, STONE, null, 8, 8, -1, "cancelled"),
                requested -> 0, actual -> assertEquals(0, actual.change()), () -> fail("nothing to save"));
            assertEquals(0, receipt.accepted());
            assertTrue(lab.files(".tmp").isEmpty());
            assertEquals(0, lab.box.read(lab.box.ready().getFirst()).change());
        }
        try (var boot = new TransferLab(root)) {
            boot.recover();
            boot.clean();
            assertEquals(0, boot.count("storage"));
            assertEquals(0, boot.count("lifetime_player_totals"));
        }
    }

    @Test void throwingInventoryEffectRetainsOnlyTheIntent() throws Exception {
        try (var lab = new TransferLab(root)) {
            lab.recover();
            var writer = new DurableTransfers(lab.box, task -> fail("unexpected SQL"), entry -> fail(), Logger.getGlobal());
            var receipt = writer.applyInventory(lab.box.entry(A, STONE, null, 8, 8, -1, "ambiguous"),
                requested -> { throw new IllegalStateException("uncertain delivery"); },
                actual -> fail("uncertain publication"), () -> fail("uncertain save"));
            assertTrue(receipt.unavailableNow());
            assertFalse(writer.accepting());
            assertTrue(lab.files(".tmp").isEmpty());
            assertTrue(lab.files(".ready").isEmpty());
            assertEquals(1, lab.box.unconfirmed().size());
        }
        try (var boot = new TransferLab(root)) {
            assertThrows(IOException.class, boot::recover);
            assertEquals(0, boot.count("transfer_cursors"));
        }
    }

    @Test void failedInventorySaveDiscardsStagedFileAndFencesSql() throws Exception {
        try (var lab = new TransferLab(root)) {
            lab.recover();
            var fifo = new ArrayDeque<Runnable>();
            var writer = new DurableTransfers(lab.box, fifo::add, entry -> fail("premature SQL"), Logger.getGlobal());
            var server = Thread.currentThread();
            var result = writer.applyInventory(lab.box.entry(A, STONE, null, 8, 8, -1, "deposit"),
                requested -> 3, actual -> assertEquals(3, actual.balance()), () -> {
                    assertSame(server, Thread.currentThread());
                    assertFalse(writer.accepting());
                    throw new IllegalStateException("simulated failed player save");
                });
            assertEquals(3, result.accepted());
            assertFalse(writer.accepting());
            fifo.remove().run();
            assertTrue(result.committed().toCompletableFuture().isCompletedExceptionally());
            assertEquals(3, lab.box.read(lab.box.unconfirmed().getFirst()).change());
            assertTrue(lab.files(".ready").isEmpty());
            assertTrue(lab.files(".tmp").isEmpty());
        }
        try (var boot = new TransferLab(root)) {
            assertThrows(IOException.class, boot::recover);
            assertEquals(0, boot.count("transfer_cursors"));
        }
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(booleans = {false, true})
    void failedWorldSaveKeepsActualQuantityAndBlocksLaterClaimsUntilReview(boolean staged) throws Exception {
        String name;
        try (var lab = new TransferLab(root)) {
            lab.recover();
            var fifo = new ArrayDeque<Runnable>();
            var writer = new DurableTransfers(lab.box, fifo::add, entry -> fail("premature SQL claim"), Logger.getGlobal());
            var save = new CompletableFuture<Void>();
            var first = writer.apply(lab.box.entry(A, STONE, null, 8, 8, -1, "ground entity"),
                requested -> 3, actual -> assertEquals(3, actual.balance()), () -> save);
            assertEquals(3, first.accepted());
            assertFalse(first.committed().toCompletableFuture().isDone());
            assertTrue(lab.files(".ready").isEmpty());
            var intent = lab.box.unconfirmed().getFirst();
            name = intent.getFileName().toString();
            assertEquals(3, lab.box.read(intent).change());
            var later = lab.box.entry(B, STONE, null, 2, 2, -1, "deposit");
            var second = staged
                ? writer.applyInventory(later, requested -> 2, ignored -> {}, () -> {})
                : writer.apply(later, requested -> 2, ignored -> {}, () -> CompletableFuture.completedFuture(null));
            assertEquals(1, lab.files(".ready").size());
            assertTrue(lab.files(".tmp").isEmpty());
            save.completeExceptionally(new IOException("simulated failed world save"));
            assertFalse(writer.accepting());
            fifo.forEach(Runnable::run);
            assertTrue(first.committed().toCompletableFuture().isCompletedExceptionally());
            assertTrue(second.committed().toCompletableFuture().isCompletedExceptionally());
            assertEquals(1, lab.files(".ready").size());
        }
        try (var boot = new TransferLab(root)) {
            assertThrows(IOException.class, boot::recover);
            assertEquals(0, boot.count("transfer_cursors"));
        }
        resolve(root, name, 3);
        for (int restart = 0; restart < 2; restart++) {
            try (var boot = new TransferLab(root)) {
                boot.recover();
                boot.clean();
                assertEquals(5, boot.sql("SELECT SUM(amount) FROM nexus_storage"));
                assertEquals(5, boot.sql("SELECT SUM(amount) FROM nexus_lifetime_player_totals"));
                assertEquals(2, boot.sql("SELECT last_sequence FROM nexus_transfer_cursors"));
            }
        }
    }

    @Test void interruptedPlacementIsNeverAutomaticallyDebited() throws Exception {
        String name;
        try (var lab = new TransferLab(root)) {
            lab.recover();
            var writer = new DurableTransfers(lab.box, task -> {}, entry -> fail(), Logger.getGlobal());
            var reservation = writer.observe(lab.box.entry(A, STONE, null, 2, -1, -1, "placement 1,2,3"));
            var result = writer.finish(reservation, 1, entry -> assertEquals(-1, entry.change()), CompletableFuture::new);
            assertEquals(1, result.accepted());
            name = lab.box.unconfirmed().getFirst().getFileName().toString();
        }
        try (var boot = new TransferLab(root)) {
            assertThrows(IOException.class, boot::recover);
            assertEquals(0, boot.count("transfer_cursors"));
        }
        resolve(root, name, 0);
        try (var boot = new TransferLab(root)) {
            boot.recover();
            boot.clean();
            assertEquals(0, boot.count("transfer_cursors"));
        }
    }

    @Test void markerSpanningBuffersStillRequiresCompleteBoundedSave() throws Exception {
        Path file = root.resolve("large.dat");
        String nonce = UUID.randomUUID().toString();
        for (int extra : new int[]{0, 1}) {
            try (var gzip = new GZIPOutputStream(Files.newOutputStream(file))) {
                gzip.write(new byte[8191]);
                gzip.write(nonce.getBytes(java.nio.charset.StandardCharsets.US_ASCII));
                gzip.write(new byte[8192 - 35 + extra]);
                byte[] chunk = new byte[8192];
                for (int i = 2; i < 2048; i++) gzip.write(chunk);
            }
            if (extra == 0) {
                assertTrue(MinecraftSaves.contains(file, nonce));
                var bytes = Files.readAllBytes(file);
                bytes[bytes.length - 8] ^= 1;
                Files.write(file, bytes);
                assertThrows(IOException.class, () -> MinecraftSaves.contains(file, nonce));
            } else {
                assertThrows(IOException.class, () -> MinecraftSaves.contains(file, nonce));
            }
        }
    }

    @Test void staleOrTruncatedPlayerDataCannotConfirmCurrentSave() throws Exception {
        Path file = root.resolve("player.dat");
        String nonce = UUID.randomUUID().toString();
        try (var gzip = new GZIPOutputStream(Files.newOutputStream(file))) {
            gzip.write(nonce.getBytes(java.nio.charset.StandardCharsets.UTF_8));
        }
        assertTrue(MinecraftSaves.contains(file, nonce));
        assertFalse(MinecraftSaves.contains(file, UUID.randomUUID().toString()));
        byte[] bytes = Files.readAllBytes(file);
        Files.write(file, java.util.Arrays.copyOf(bytes, bytes.length - 1));
        assertThrows(IOException.class, () -> MinecraftSaves.contains(file, nonce));
        Files.write(file, new byte[]{0, 0});
        assertThrows(IOException.class, () -> MinecraftSaves.contains(file, nonce));
        Files.delete(file);
    }
}
