package com.example.blocknexus;

import org.bukkit.Bukkit;
import org.bukkit.Material;
import org.bukkit.configuration.file.YamlConfiguration;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static com.example.blocknexus.StorageTestFixture.STONE;
import static com.example.blocknexus.StorageTestFixture.scalar;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.mockStatic;

class StorageManagerTest {
    @TempDir
    Path folder;

    @Test
    void pendingPlacementRetainsItsLinkedLedgerAcrossModeChanges() throws Exception {
        var config = new YamlConfiguration();
        config.set("tracking.mode", "player");
        var plugin = StorageTestFixture.plugin(folder, config);
        var database = new StorageDatabase(plugin);
        var storage = new StorageManager(plugin, database, new TransferOutbox(folder.resolve("transfers")));
        var player = NexusTrackingManager.TrackingMode.PLAYER;
        var server = NexusTrackingManager.TrackingMode.SERVER;
        UUID borrower = UUID.randomUUID();
        UUID lender = UUID.randomUUID();
        try {
            storage.setAmount(player, "builders", lender, "STONE", 8);
            storage.setAmount(player, "other", borrower, "STONE", 23);
            storage.setAmount(server, "builders", borrower, "STONE", 31);
            StorageTestFixture.link(storage.networkedBins(), lender, borrower);
            var ledger = storage.placementLedger(borrower, "builders", player, org.bukkit.Material.STONE);
            assertNotNull(ledger.network());
            assertEquals(8, storage.placementAmount(borrower, ledger));
            var reserved = storage.reservePlacementUse(borrower, ledger, "pending placement scope");
            assertNotNull(reserved);
            config.set("tracking.mode", "server");

            var leave = storage.networkedBins().leave(borrower, ledger.bin(), ledger.network(), () -> true, Runnable::run);
            assertEquals(NetworkedBins.Status.BUSY, leave.get(2, TimeUnit.SECONDS).status());
            var settled = storage.settlePlacementUse(reserved, true);
            settled.committed().toCompletableFuture().get(5, TimeUnit.SECONDS);
            assertEquals(-1, storage.getAmount(player, "builders", borrower, "STONE"));
            assertEquals(8, storage.getAmount(player, "builders", lender, "STONE"));
            assertEquals(7, storage.placementAmount(borrower, ledger));
            assertEquals(1, storage.networkedBins().activity(borrower, ledger.bin()).withdrawn());
            assertEquals(23, storage.getAmount(player, "other", borrower, "STONE"));
            assertEquals(31, storage.getAmount(server, "builders", borrower, "STONE"));

            var unused = storage.reservePlacementUse(borrower, ledger, "cancelled placement");
            assertNotNull(unused);
            assertNull(storage.reservePlacementUse(lender, ledger, "competing linked placement"));
            assertEquals(0, storage.settlePlacementUse(unused, false).accepted());
            assertEquals(7, storage.placementAmount(borrower, ledger));
        } finally {
            storage.close();
            assertTrue(storage.databaseWriter().awaitTermination(5, TimeUnit.SECONDS));
        }
    }

    @Test
    void importsLegacyCapacityOnlyAfterACommitAndPreservesExistingScopes() throws Exception {
        var plugin = StorageTestFixture.plugin(folder, new YamlConfiguration());
        var database = new StorageDatabase(plugin);
        var storage = new StorageManager(plugin, database, new TransferOutbox(folder.resolve("transfers")));
        UUID owner = UUID.randomUUID();
        try (var connection = database.openConnection(); var sql = connection.createStatement()) {
            sql.execute("""
                CREATE TRIGGER fail_legacy_import BEFORE INSERT ON nexus_upgrades
                BEGIN SELECT RAISE(ABORT, 'injected legacy import failure'); END
                """);
            assertFalse(storage.importLegacySlots("builders", owner, 7));
            assertEquals(0, storage.getUpgradedSlots("builders", owner));
            assertEquals(0, scalar(connection, "SELECT count(*) FROM nexus_upgrades"));

            sql.execute("DROP TRIGGER fail_legacy_import");
            assertTrue(storage.importLegacySlots("builders", owner, 7));
            assertTrue(storage.importLegacySlots("builders", owner, 8));
            assertEquals(7, storage.getUpgradedSlots("builders", owner));
            assertEquals(0, storage.getUpgradedSlots("other", owner));
            assertEquals(7, scalar(connection, "SELECT slots FROM nexus_upgrades WHERE world_group='builders'"));
        } finally {
            storage.close();
            assertTrue(storage.databaseWriter().awaitTermination(5, TimeUnit.SECONDS));
        }
    }

    @Test
    void bindingSnapshotsKeepWorldScopeAndDistinguishEmptyFromDefault() throws Exception {
        var plugin = StorageTestFixture.plugin(folder, new YamlConfiguration());
        var database = new StorageDatabase(plugin);
        var storage = new StorageManager(plugin, database, new TransferOutbox(folder.resolve("transfers")));
        var tracking = new NexusTrackingManager(plugin, database, storage.databaseWriter());
        UUID owner = UUID.randomUUID();
        try {
            tracking.setSlotMaterial("default", owner, 1, Material.STONE);
            tracking.setSlotMaterial("quarry", owner, 1, Material.DIRT);
            var before = tracking.bindingSnapshot("default", owner);
            assertEquals(1, tracking.findOfferSlot("default", owner, Material.STONE, 3));

            tracking.setSlotMaterial("default", owner, 1, null);
            assertNull(tracking.getSlotMaterial("default", owner, 1, Material.GLASS));
            assertTrue(tracking.getAllSlotMaterials("default", owner).containsKey(1));
            assertFalse(tracking.hasPlayerBinding("default", owner, Material.STONE, 3));
            assertTrue(tracking.hasPlayerBinding("quarry", owner, Material.DIRT, 3));

            tracking.clearSlotToDefault("default", owner, 1);
            assertEquals(Material.GLASS, tracking.getSlotMaterial("default", owner, 1, Material.GLASS));
            assertTrue(tracking.getAllSlotMaterials("default", owner).isEmpty());
            assertEquals(Map.of(1, "STONE"), before.bindings());
            assertTrue(tracking.bindingSnapshot("default", owner).revision() > before.revision());

            storage.databaseWriter().submit(() -> {}).get(5, TimeUnit.SECONDS);
            var reloaded = new NexusTrackingManager(plugin, database, storage.databaseWriter());
            assertEquals(Map.of(1, "DIRT"), reloaded.getAllSlotMaterials("quarry", owner));
            assertTrue(reloaded.getAllSlotMaterials("default", owner).isEmpty());
        } finally {
            storage.close();
            assertTrue(storage.databaseWriter().awaitTermination(5, TimeUnit.SECONDS));
        }
    }

    @Test
    void ranksLongNetBalancesAcrossWorldGroupsWithinTheSelectedMode() throws Exception {
        var config = new YamlConfiguration();
        config.set("tracking.mode", "player");
        var plugin = StorageTestFixture.plugin(folder, config);
        var database = new StorageDatabase(plugin);
        var player = NexusTrackingManager.TrackingMode.PLAYER;
        var server = NexusTrackingManager.TrackingMode.SERVER;
        UUID first = new UUID(0, 1);
        UUID second = new UUID(0, 2);
        UUID third = new UUID(0, 3);
        UUID zero = new UUID(0, 4);
        UUID debt = new UUID(0, 5);

        try (var connection = database.openConnection(); var sql = connection.createStatement()) {
            StorageManager.ensureSchema(connection, database);
            sql.executeUpdate("""
                INSERT INTO nexus_storage (uuid, mode, world_group, material, amount) VALUES
                    ('%2$s', 'player', 'default', 'STONE', 2147483647),
                    ('%2$s', 'player', 'builders', 'STONE', 2147483647),
                    ('%2$s', 'player', 'builders', 'DIRT', 50),
                    ('%1$s', 'player', 'default', 'STONE', 2147483647),
                    ('%1$s', 'player', 'builders', 'STONE', 2147483647),
                    ('%1$s', 'player', 'default', 'DIRT', 60),
                    ('%1$s', 'player', 'builders', 'DIRT', -10),
                    ('%3$s', 'player', 'default', 'STONE', 2147483647),
                    ('%3$s', 'player', 'builders', 'STONE', 53),
                    ('%4$s', 'player', 'default', 'STONE', 10),
                    ('%4$s', 'player', 'builders', 'STONE', -10),
                    ('%5$s', 'player', 'builders', 'STONE', -3),
                    ('%5$s', 'server', 'default', 'STONE', 2147483647),
                    ('%5$s', 'server', 'builders', 'STONE', 55),
                    ('%5$s', 'server', 'builders', 'DIRT', -20),
                    ('%1$s', 'server', 'default', 'STONE', 70),
                    ('invalid', 'player', 'default', 'STONE', 2147483647)
                """.formatted(first, second, third, zero, debt));
            sql.executeUpdate("""
                INSERT INTO nexus_lifetime_player_totals (uuid, amount) VALUES
                    ('%2$s', 5000000001), ('%1$s', 5000000001), ('%5$s', 5000000000)
                """.formatted(first, second, third, zero, debt));
        }

        var storage = new StorageManager(plugin, database, new TransferOutbox(folder.resolve("transfers")));
        try {
            var firstPlace = Map.entry(first, 4_294_967_344L);
            assertEquals(List.of(firstPlace, Map.entry(second, 4_294_967_344L), Map.entry(third, 2_147_483_700L)),
                storage.getTopTotals(0).get(5, TimeUnit.SECONDS));
            assertEquals(List.of(firstPlace), storage.getTopTotals(player, 1).get(5, TimeUnit.SECONDS));

            storage.setAmount(server, "builders", debt, "SAND", 10);
            var serverRanking = List.of(Map.entry(debt, 2_147_483_692L), Map.entry(first, 70L));
            assertEquals(serverRanking, storage.getTopTotals(server, 10).get(5, TimeUnit.SECONDS));
            config.set("tracking.mode", "server");
            assertEquals(serverRanking, storage.getTopTotals(10).get(5, TimeUnit.SECONDS));

            assertEquals(List.of(Map.entry(first, 5_000_000_001L), Map.entry(second, 5_000_000_001L),
                Map.entry(debt, 5_000_000_000L)), storage.getTopLifetimeDeposits(10));
        } finally {
            storage.close();
            assertTrue(storage.databaseWriter().awaitTermination(5, TimeUnit.SECONDS));
        }
    }

    @Test
    void upgradesMaterialOnlyVoidFilterRowsWithoutActivatingThem() throws Exception {
        var plugin = StorageTestFixture.plugin(folder, new YamlConfiguration());
        var database = new StorageDatabase(plugin);
        UUID player = UUID.randomUUID();
        try (var connection = database.openConnection(); var sql = connection.createStatement()) {
            sql.execute("""
                CREATE TABLE nexus_trash_filter (uuid VARCHAR(36) NOT NULL, slot INTEGER NOT NULL,
                    material VARCHAR(128) NOT NULL, PRIMARY KEY (uuid, slot))
                """);
            sql.executeUpdate("INSERT INTO nexus_trash_filter VALUES ('" + player + "', 0, 'STONE')");
        }

        var storage = new StorageManager(plugin, database, new TransferOutbox(folder.resolve("transfers")));
        try (var connection = database.openConnection(); var sql = connection.createStatement();
             var rows = sql.executeQuery("SELECT material, item_stack FROM nexus_trash_filter")) {
            var entry = storage.getTrashFilterEntry(player, 0);
            assertNotNull(entry);
            assertEquals("STONE", entry.materialName());
            assertFalse(entry.isActive());
            assertNull(entry.sample());
            assertTrue(rows.next());
            assertEquals("STONE", rows.getString(1));
            assertNull(rows.getBytes(2));
            assertFalse(rows.next());
        } finally {
            storage.close();
            assertTrue(storage.databaseWriter().awaitTermination(5, TimeUnit.SECONDS));
        }
    }

    @Test
    void auditAddsScopeToNewEntriesAndPreservesLegacyRows() throws Exception {
        var plugin = StorageTestFixture.plugin(folder, new YamlConfiguration());
        var database = new StorageDatabase(plugin);
        UUID target = UUID.randomUUID();
        try (var connection = database.openConnection(); var sql = connection.createStatement()) {
            sql.execute("""
                CREATE TABLE nexus_admin_audit (id INTEGER PRIMARY KEY AUTOINCREMENT, ts BIGINT NOT NULL,
                    actor_uuid VARCHAR(36), actor_name VARCHAR(128), target_uuid VARCHAR(36) NOT NULL,
                    action VARCHAR(64) NOT NULL, material VARCHAR(128), delta INTEGER)
                """);
            sql.execute("INSERT INTO nexus_admin_audit(ts, target_uuid, action) VALUES(1, '" + target + "', 'LEGACY')");
        }

        var scope = new NexusPlugin.AdminScope("builders", NexusTrackingManager.TrackingMode.PLAYER);
        var storage = new StorageManager(plugin, database, new TransferOutbox(folder.resolve("transfers")));
        try {
            storage.setAmount(scope.mode(), scope.worldGroup(), target, "STONE", 10);
            var result = storage.adjustAdminAmount(scope, target, "STONE", -7, true, "ADD",
                new StorageManager.AdminActor(null, "CONSOLE"));
            assertEquals(StorageManager.AdminStatus.APPLIED, result.status());
            try (var connection = database.openConnection(); var sql = connection.createStatement();
                 var rows = sql.executeQuery("SELECT action, world_group, mode, delta FROM nexus_admin_audit ORDER BY id")) {
                assertTrue(rows.next());
                assertEquals("LEGACY", rows.getString("action"));
                assertNull(rows.getString("world_group"));
                assertNull(rows.getString("mode"));
                assertTrue(rows.next());
                assertEquals("ADD", rows.getString("action"));
                assertEquals("builders", rows.getString("world_group"));
                assertEquals("player", rows.getString("mode"));
                assertEquals(-7, rows.getInt("delta"));
                assertFalse(rows.next());
            }
        } finally {
            storage.close();
            assertTrue(storage.databaseWriter().awaitTermination(5, TimeUnit.SECONDS));
        }
    }

    @Test
    void acceptedPhysicalAmountsPublishImmediatelyAndPersistInWriterOrder() throws Exception {
        var plugin = StorageTestFixture.plugin(folder, new YamlConfiguration());
        var database = new StorageDatabase(plugin);
        var outbox = new TransferOutbox(folder.resolve("transfers"));
        StorageMigration.prepare(plugin, database, outbox);
        var storage = new StorageManager(plugin, database, outbox);
        var releaseWriter = new CountDownLatch(1);
        UUID player = UUID.randomUUID();
        var physical = new AtomicInteger(7);
        var effects = new AtomicInteger();

        try (var bukkit = mockStatic(Bukkit.class)) {
            bukkit.when(Bukkit::isPrimaryThread).thenReturn(true);
            var writerGate = storage.databaseWriter().submit(() -> {
                assertTrue(releaseWriter.await(15, TimeUnit.SECONDS));
                return null;
            });

            var deposit = storage.transfer(player, STONE, 12, 0, "partial deposit", offered -> {
                effects.incrementAndGet();
                assertEquals(12, offered);
                return physical.getAndSet(0);
            });
            assertEquals(7, deposit.accepted());
            assertEquals(DurableTransfers.Status.RECOVERABLE_PENDING, deposit.status());
            assertEquals(7, storage.networkedBins().own(player, STONE));
            assertEquals(7, storage.getTopLifetimeDeposits(1).getFirst().getValue());

            var withdrawal = storage.transfer(player, STONE, -20, -1, "partial delivery", available -> {
                effects.incrementAndGet();
                assertEquals(7, available);
                return physical.addAndGet(3);
            });
            assertEquals(3, withdrawal.accepted());
            assertEquals(4, storage.networkedBins().own(player, STONE));
            assertEquals(3, physical.get());
            assertFalse(deposit.committed().toCompletableFuture().isDone());
            assertEquals(2, outbox.ready().size());
            try (var connection = database.openConnection()) {
                assertEquals(0, scalar(connection, "SELECT COUNT(*) FROM nexus_storage"));
            }

            releaseWriter.countDown();
            writerGate.get(5, TimeUnit.SECONDS);
            withdrawal.committed().toCompletableFuture().get(5, TimeUnit.SECONDS);
            assertTrue(deposit.committed().toCompletableFuture().isDone());
            assertEquals(2, effects.get());
            assertTrue(outbox.ready().isEmpty());
            try (var connection = database.openConnection()) {
                assertEquals(4, scalar(connection, "SELECT amount FROM nexus_storage"));
                assertEquals(7, scalar(connection, "SELECT amount FROM nexus_lifetime_player_totals"));
                assertEquals(1, scalar(connection, "SELECT COUNT(*) FROM nexus_tracked_items WHERE slot=0 AND material='STONE'"));
            }
        } finally {
            releaseWriter.countDown();
            storage.close();
            assertTrue(storage.databaseWriter().awaitTermination(5, TimeUnit.SECONDS));
        }
    }

    @Test
    void reservationSerializesTheSharedPoolUntilNativeUseSettles() throws Exception {
        var plugin = StorageTestFixture.plugin(folder, new YamlConfiguration());
        var storage = new StorageManager(plugin, new StorageDatabase(plugin), new TransferOutbox(folder.resolve("transfers")));
        UUID builder = UUID.randomUUID();
        UUID partner = UUID.randomUUID();

        try (var bukkit = mockStatic(Bukkit.class)) {
            bukkit.when(Bukkit::isPrimaryThread).thenReturn(true);
            storage.setAmount(STONE.mode(), STONE.worldGroup(), partner, STONE.material(), 5);
            var bins = storage.networkedBins();
            StorageTestFixture.link(bins, builder, partner);

            var ledger = storage.placementLedger(builder, STONE.worldGroup(), STONE.mode(), org.bukkit.Material.STONE);
            var unused = storage.reservePlacementUse(builder, ledger, "cancelled native placement");
            assertNotNull(unused);
            assertNull(storage.reservePlacementUse(partner, ledger, "overlapping reservation"));
            var blocked = storage.transfer(partner, STONE, -5, -1, "overlapping withdrawal",
                amount -> fail("A blocked withdrawal ran its physical effect"));
            assertTrue(blocked.unavailableNow());
            assertEquals(0, storage.settlePlacementUse(unused, false).accepted());
            assertEquals(5, bins.total(partner, STONE));

            var used = storage.reservePlacementUse(builder, ledger, "native placement");
            assertNotNull(used);
            var result = storage.settlePlacementUse(used, true);
            assertEquals(1, result.accepted());
            result.committed().toCompletableFuture().get(5, TimeUnit.SECONDS);
            assertEquals(-1, bins.own(builder, STONE));
            assertEquals(4, bins.available(partner, STONE));
            assertEquals(List.of(Map.entry(partner, 5L)),
                storage.getTopTotals(STONE.mode(), 10).get(5, TimeUnit.SECONDS));
            assertEquals(new NetworkedBins.Activity(0, 1), bins.activity(builder, STONE));
        } finally {
            storage.close();
            assertTrue(storage.databaseWriter().awaitTermination(5, TimeUnit.SECONDS));
        }
    }
}
