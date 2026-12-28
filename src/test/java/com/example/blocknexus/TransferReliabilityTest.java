package com.example.blocknexus;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.SQLException;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicInteger;

import static com.example.blocknexus.TransferLab.*;
import static java.util.concurrent.TimeUnit.SECONDS;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mockStatic;

class TransferReliabilityTest {
    @TempDir Path root;

    @Test void legacyOvertakenRecordIsRetainedForReviewWithoutRewindingTheCursor() throws Exception {
        String name;
        try (var lab = new TransferLab(root)) {
            lab.recover();
            var upgrade = lab.box.craftUpgrade(A, GROUP, 2, "legacy");
            lab.box.prepare(upgrade);
            name = lab.box.unconfirmed().getFirst().getFileName().toString();
            var later = lab.box.entry(B, STONE, null, 3, 3, -1, "pickup");
            StorageTestFixture.seal(lab.box, later);
            // Construct the persisted state produced by the old writer, before the fix.
            try (var c = lab.db.openConnection()) {
                TransferPersistence.commit(c, lab.db.type(), later);
            }
            lab.box.acknowledge(later);
        }
        resolve(root, name, 1);
        for (int i = 0; i < 2; i++) {
            try (var boot = new TransferLab(root)) {
                var failure = assertThrows(SQLException.class, boot::recover);
                assertTrue(failure.getMessage().contains("behind cursor 2"));
                assertEquals(1, boot.files(".intent").size());
                assertEquals(1, boot.box.ready().size());
                assertEquals(0, boot.count("upgrades"));
                assertEquals(2, boot.sql("SELECT last_sequence FROM nexus_transfer_cursors"));
                assertEquals(3, boot.sql("SELECT amount FROM nexus_storage WHERE uuid='" + B + "'"));
                assertEquals(3, boot.sql("SELECT amount FROM nexus_lifetime_player_totals"));
            }
        }
    }

    @Test void earlierConfirmedWorkDrainsAndLaterPartialEffectWaitsForReconciliation() throws Exception {
        String name;
        try (var server = serverThread(); var lab = new TransferLab(root)) {
            var m = lab.start();
            var first = m.reserveCraftUpgrade(GROUP, A, 2, "first");
            var gap = m.reserveCraftUpgrade(GROUP, B, 2, "gap");
            var later = m.transfer(C, STONE, 5, -1, "partial", amount -> 3);
            assertEquals(3, later.accepted());
            m.leaveCraftUpgradeUnconfirmed(gap);
            m.settleCraftUpgrade(first, true).committed().toCompletableFuture().get(5, SECONDS);
            assertThrows(java.util.concurrent.ExecutionException.class,
                () -> later.committed().toCompletableFuture().get(5, SECONDS));
            assertEquals(1, lab.sql("SELECT last_sequence FROM nexus_transfer_cursors"));
            assertEquals(2, lab.sql("SELECT slots FROM nexus_upgrades WHERE uuid='" + A + "'"));
            assertEquals(0, lab.count("storage"));
            name = lab.box.unconfirmed().getFirst().getFileName().toString();
            assertEquals(3, lab.box.read(lab.files(".ready").getFirst()).change());
        }
        resolve(root, name, 1);
        try (var boot = new TransferLab(root)) {
            var m = boot.start();
            assertEquals(2, m.getUpgradedSlots(GROUP, A));
            assertEquals(2, m.getUpgradedSlots(GROUP, B));
            assertEquals(3, m.networkedBins().own(C, STONE));
            assertEquals(3, boot.sql("SELECT amount FROM nexus_lifetime_player_totals"));
            assertEquals(3, boot.sql("SELECT last_sequence FROM nexus_transfer_cursors"));
            boot.clean();
        }
    }

    @Test void interruptedObservationCannotBeOvertakenByTheNextWriterTask() throws Exception {
        try (var lab = new TransferLab(root); var writer = lab.db.newWriter()) {
            lab.recover();
            var tasks = new java.util.ArrayDeque<Runnable>();
            var transfers = new DurableTransfers(lab.box, tasks::add,
                e -> writer.update(c -> TransferPersistence.commit(c, "sqlite", e)), lab.plugin.getLogger());
            var first = transfers.observe(lab.box.craftUpgrade(A, GROUP, 2, "interrupted"));
            var later = transfers.apply(lab.box.entry(B, STONE, null, 4, 4, -1, "pickup"), n -> n, e -> {});
            var observation = tasks.remove();
            writer.submit(() -> {
                Thread.currentThread().interrupt();
                observation.run();
            }).get(5, SECONDS);
            writer.submit(tasks.remove()).get(5, SECONDS);
            var failure = assertThrows(java.util.concurrent.ExecutionException.class,
                () -> first.committed().get(5, SECONDS));
            assertInstanceOf(InterruptedException.class, failure.getCause());
            assertThrows(java.util.concurrent.ExecutionException.class,
                () -> later.committed().toCompletableFuture().get(5, SECONDS));
            assertFalse(transfers.accepting());
            assertEquals(0, lab.count("transfer_cursors"));
            transfers.finish(first, 1, e -> {});
            assertEquals(2, lab.box.ready().size());
        }
        try (var boot = new TransferLab(root)) {
            var m = boot.start();
            assertEquals(2, m.getUpgradedSlots(GROUP, A));
            assertEquals(4, m.networkedBins().own(B, STONE));
            assertEquals(2, boot.sql("SELECT last_sequence FROM nexus_transfer_cursors"));
            boot.clean();
        }
    }

    @Test void interruptedDrainPreservesSuccessorsUntilReplay() throws Exception {
        try (var lab = new TransferLab(root); var writer = lab.db.newWriter()) {
            lab.recover();
            var attempts = new AtomicInteger();
            var tasks = new java.util.ArrayDeque<Runnable>();
            var transfers = new DurableTransfers(lab.box, tasks::add, e -> {
                attempts.incrementAndGet();
                writer.update(c -> TransferPersistence.commit(c, "sqlite", e));
                Thread.currentThread().interrupt();
                throw new SQLException("lost response at shutdown");
            }, lab.plugin.getLogger());
            var first = transfers.apply(lab.box.entry(A, STONE, null, 5, 5, -1, "pickup"), n -> n, e -> {});
            var later = transfers.apply(lab.box.entry(A, STONE, null, 3, -2, -1, "withdrawal"), n -> n, e -> {});
            while (!tasks.isEmpty()) writer.submit(tasks.remove()).get(5, SECONDS);
            assertTrue(first.committed().toCompletableFuture().isCompletedExceptionally());
            assertTrue(later.committed().toCompletableFuture().isCompletedExceptionally());
            assertEquals(1, attempts.get());
            assertEquals(1, lab.sql("SELECT last_sequence FROM nexus_transfer_cursors"));
            assertEquals(5, lab.sql("SELECT amount FROM nexus_storage"));
            assertEquals(2, lab.box.ready().size());
        }
        for (int i = 0; i < 2; i++) {
            try (var boot = new TransferLab(root)) {
                var manager = boot.start();
                assertEquals(3, manager.networkedBins().own(A, STONE));
                assertEquals(5, boot.sql("SELECT amount FROM nexus_lifetime_player_totals"));
                assertEquals(2, boot.sql("SELECT last_sequence FROM nexus_transfer_cursors"));
                boot.clean();
            }
        }
    }

    @Test void deliveredAmbiguityWithoutOvertakeRestoresCapacity() throws Exception {
        String intent;
        try (var lab = new TransferLab(root)) {
            var manager = lab.start();
            var upgrade = manager.reserveCraftUpgrade(GROUP, A, 2, "only");
            assertNotNull(upgrade);
            manager.leaveCraftUpgradeUnconfirmed(upgrade);
            intent = lab.box.unconfirmed().getFirst().getFileName().toString();
        }
        try (var lab = new TransferLab(root)) {
            assertThrows(IOException.class, lab::recover);
            assertEquals(0, lab.count("transfer_cursors"));
        }
        resolve(root, intent, 1);
        for (int attempt = 0; attempt < 2; attempt++) {
            try (var lab = new TransferLab(root)) {
                assertEquals(2, lab.start().getUpgradedSlots(GROUP, A));
                assertEquals(1, lab.count("upgrades"));
                assertEquals(1, lab.sql("SELECT last_sequence FROM nexus_transfer_cursors"));
                assertEquals(0, lab.count("admin_audit"));
                lab.clean();
            }
        }
    }

    @Test void offThreadTransferCannotEvenPrepareAnIntent() throws Exception {
        try (var lab = new TransferLab(root)) {
            var m = lab.start();
            CompletableFuture.runAsync(() -> {
                try (var api = mockStatic(org.bukkit.Bukkit.class)) {
                    api.when(org.bukkit.Bukkit::isPrimaryThread).thenReturn(false);
                    assertThrows(IllegalStateException.class, () -> m.transfer(A, STONE, 1, -1, "async", n -> fail()));
                }
            }).get(5, SECONDS);
            lab.clean();
            assertEquals(0, lab.count("transfer_cursors"));
            assertEquals(0, lab.count("storage"));
        }
    }

    @Test void disableDuringOutageReplaysTheEntireBacklog() throws Exception {
        var physical = new AtomicInteger(128);
        var main = Thread.currentThread();
        var failed = new CountDownLatch(1);
        try (var server = serverThread(); var lab = new TransferLab(root)) {
            var manager = lab.start();
            doAnswer(call -> {
                failed.countDown();
                throw new SQLException("injected database outage");
            }).when(lab.db).openConnection();
            for (int i = 0; i < 128; i++) {
                var result = manager.transfer(i % 2 == 0 ? A : B, STONE, 1, -1, "deposit", n -> {
                    assertSame(main, Thread.currentThread());
                    assertTrue(physical.addAndGet(-n) >= 0);
                    return n;
                });
                assertEquals(1, result.accepted());
                assertFalse(result.committed().toCompletableFuture().isDone());
            }
            assertTrue(failed.await(5, SECONDS));
            assertEquals(128, lab.box.ready().size());
            assertEquals(128, lab.files(".intent").size());
            assertEquals(64, manager.networkedBins().own(A, STONE));
            manager.close(); // exercise the actual timeout, interrupt and queued task removal
            assertTrue(manager.transfer(A, STONE, 1, -1, "disabled", n -> fail()).unavailableNow());
            assertTrue(manager.databaseWriter().awaitTermination(10, SECONDS));
            assertEquals(128, lab.box.ready().size());
        }
        for (int attempt = 0; attempt < 2; attempt++) {
            try (var lab = new TransferLab(root)) {
                var m = lab.start();
                assertEquals(0, physical.get());
                for (var id : new UUID[]{A, B}) {
                    assertEquals(64, m.networkedBins().own(id, STONE));
                    assertEquals(64, lab.sql("SELECT amount FROM nexus_lifetime_player_totals WHERE uuid='" + id + "'"));
                }
                assertEquals(128, lab.sql("SELECT last_sequence FROM nexus_transfer_cursors"));
                assertEquals(2, lab.count("storage"));
                lab.clean();
            }
        }
    }

    @Test void signedNetworkDebtSurvivesRestartAndDepartureChargesOnlyCreditors() throws Exception {
        var inventory = new AtomicInteger();
        try (var server = serverThread(); var lab = new TransferLab(root)) {
            var m = lab.start();
            new NexusTrackingManager(lab.plugin, lab.db, m.databaseWriter());
            m.setAmount(STONE.mode(), GROUP, A, "STONE", 8);
            StorageTestFixture.link(m.networkedBins(), A, B);
            m.transfer(B, STONE, -3, -1, "withdrawal", inventory::addAndGet).committed().toCompletableFuture().get(5, SECONDS);
            assertEquals(-3, m.networkedBins().own(B, STONE));
        }
        try (var lab = new TransferLab(root)) {
            var m = lab.start();
            assertEquals(-3, m.networkedBins().own(B, STONE));
            assertEquals(5, m.networkedBins().available(A, STONE));
            var departure = StorageTestFixture.leave(m.networkedBins(), B, STONE);
            assertEquals(3, departure.shortfall());
            assertEquals(1, departure.notices().size());
            assertEquals(A, departure.notices().getFirst().recipient());
            assertEquals(3, departure.notices().getFirst().amount());
        }
        try (var lab = new TransferLab(root)) {
            var m = lab.start();
            assertEquals(0, m.networkedBins().own(B, STONE));
            assertEquals(5, m.networkedBins().own(A, STONE));
            assertEquals(8, inventory.get() + lab.sql("SELECT SUM(amount) FROM nexus_storage"));
            assertEquals(0, lab.count("network_members WHERE active=1"));
            assertEquals(1, lab.count("overdraft_notices WHERE player_uuid='" + A + "' AND departed_uuid='" + B + "' AND amount=3"));
            assertEquals(0, lab.count("admin_audit"));
            lab.clean();
        }
    }

    @Test void interruptedPlacementWithSavedBlockReservesPoolAndReplaysSealedDebit() throws Exception {
        var entered = new CountDownLatch(1);
        int savedBlocks;
        try (var server = serverThread(); var lab = new TransferLab(root)) {
            var m = lab.start();
            m.setAmount(STONE.mode(), GROUP, A, "STONE", 4);
            m.databaseWriter().submit(() -> {}).get(5, SECONDS);
            var ledger = new StorageManager.PlacementLedger(STONE, null);
            var cancelled = m.reservePlacementUse(A, ledger, "cancelled");
            assertNotNull(cancelled);
            assertEquals(0, m.settlePlacementUse(cancelled, false).accepted());
            cancelled.committed().get(5, SECONDS);
            assertEquals(4, m.placementAmount(A, ledger));
            m.databaseWriter().execute(() -> {
                entered.countDown();
                try {
                    new CountDownLatch(1).await();
                } catch (InterruptedException stop) {
                    Thread.currentThread().interrupt();
                }
            });
            assertTrue(entered.await(5, SECONDS));
            var use = m.reservePlacementUse(A, ledger, "placement");
            assertNotNull(use);
            assertTrue(m.transfer(A, STONE, 1, -1, "reserved", n -> fail()).unavailableNow());
            savedBlocks = 1; // model the chunk snapshot independently from the SQL transaction
            assertEquals(1, m.settlePlacementUse(use, true).accepted());
            assertEquals(4, lab.sql("SELECT amount FROM nexus_storage"));
            assertEquals(1, lab.box.ready().size());
            m.databaseWriter().shutdownNow();
        }
        try (var lab = new TransferLab(root)) {
            assertEquals(4, savedBlocks + lab.start().networkedBins().own(A, STONE));
            assertEquals(2, lab.sql("SELECT last_sequence FROM nexus_transfer_cursors"));
            assertEquals(0, lab.count("lifetime_player_totals"));
            lab.clean();
        }
    }

    @Test void bindingAndClearAuditSurviveReplayOnce() throws Exception {
        try (var lab = new TransferLab(root)) {
            lab.recover();
            var actor = new TransferOutbox.AdminAudit(new StorageManager.AdminActor(B, "Operator"), 42);
            var bind = lab.box.entry(A, STONE, null, 0, 0, 0, "node binding edit", actor);
            var clear = lab.box.entry(A, STONE, null, 0, 0, 0, TransferOutbox.CLEAR_NODE_CONTEXT, actor);
            lab.box.seal(bind);
            try (var c = lab.db.openConnection()) {
                TransferPersistence.commit(c, "sqlite", bind);
            }
            assertEquals(1, lab.count("tracked_items WHERE material='STONE'"));
            lab.box.seal(clear);
        }
        for (int i = 0; i < 2; i++) {
            try (var boot = new TransferLab(root)) {
                boot.recover();
                assertEquals(1, boot.count("tracked_items WHERE material='__EMPTY__' AND slot=0 AND uuid='" + A + "'"));
                assertEquals(2, boot.count("admin_audit"));
                for (String action : new String[]{"GUI_BIND_NODE", "GUI_CLEAR_NODE"}) {
                    assertEquals(1, boot.count("admin_audit WHERE actor_uuid='" + B + "' AND target_uuid='" + A
                        + "' AND action='" + action + "' AND world_group='builders' AND delta=0 AND material='STONE'"));
                }
                assertEquals(2, boot.sql("SELECT last_sequence FROM nexus_transfer_cursors"));
                assertEquals(0, boot.count("storage"));
                boot.clean();
            }
        }
    }

    @Test void independentVersionOneRecordStillReplays() throws Exception {
        try (var lab = new TransferLab(root)) {
            lab.recover();
        }
        var path = TransferOutbox.directory(root).resolve("%020d-%s.ready".formatted(1, C));
        try (var out = new DataOutputStream(Files.newOutputStream(path))) {
            out.writeInt(0x424E0001);
            out.writeUTF(C.toString());
            out.writeLong(1);
            out.writeUTF(A.toString());
            out.writeUTF(GROUP);
            out.writeUTF("PLAYER");
            out.writeUTF("STONE");
            out.writeBoolean(false);
            out.writeInt(5);
            out.writeInt(5);
            out.writeInt(-1);
            out.writeUTF("legacy");
        }
        try (var lab = new TransferLab(root)) {
            assertEquals(5, lab.start().networkedBins().own(A, STONE));
            assertEquals(5, lab.sql("SELECT amount FROM nexus_lifetime_player_totals"));
            lab.clean();
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"magic", "truncated", "trailing", "intent"})
    void malformedRecordBlocksRepeatedRecovery(String damage) throws Exception {
        Path path;
        try (var lab = new TransferLab(root)) {
            lab.recover();
            var e = lab.box.entry(A, STONE, null, 4, 4, -1, "deposit");
            lab.box.prepare(e);
            if (damage.equals("intent")) path = lab.box.unconfirmed().getFirst();
            else {
                lab.box.seal(e);
                path = lab.box.ready().getFirst();
            }
        }
        byte[] bytes = Files.readAllBytes(path);
        if (damage.equals("magic")) bytes[0] ^= 1;
        else bytes = java.util.Arrays.copyOf(bytes, bytes.length + (damage.equals("trailing") ? 1 : -1));
        Files.write(path, bytes);
        for (int i = 0; i < 2; i++) {
            try (var lab = new TransferLab(root)) {
                assertThrows(IOException.class, lab::recover);
                assertEquals(0, lab.count("storage"));
                assertEquals(0, lab.count("transfer_cursors"));
                assertArrayEquals(bytes, Files.readAllBytes(path));
                assertEquals(1, lab.files(".intent").size());
            }
        }
    }
}
