package com.example.blocknexus;

import com.example.blocknexus.NexusTrackingManager.TrackingMode;
import org.bukkit.Material;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.plugin.java.JavaPlugin;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.SQLException;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

import static com.example.blocknexus.StorageTestFixture.STONE;
import static com.example.blocknexus.StorageTestFixture.scalar;
import static com.example.blocknexus.StorageTestFixture.seal;
import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

class RemoteStorageMigrationTest {
    @TempDir
    Path folder;

    @ParameterizedTest(name = "SQLite to {0} transfer and retry")
    @ValueSource(strings = {"mysql", "mariadb"})
    void switchRecoversSourceRollsBackPartialCopyAndReplacesOnRetry(String type) throws Exception {
        String property = "blocknexus.test.migration." + type + ".";
        String url = System.getProperty(property + "url");
        assumeTrue(url != null, "Set a dedicated disposable database URL for " + type + " migration");
        assertTrue(url.startsWith("jdbc:" + type + "://"), "Use a JDBC URL for " + type);
        var endpoint = URI.create(url.substring(5));
        assertNull(endpoint.getUserInfo(), "Supply credentials via the user and password properties");
        assertNull(endpoint.getRawQuery(), "Supply sslMode via the ssl-mode property");
        assertNull(endpoint.getRawFragment());
        assertNotNull(endpoint.getHost(), "Supply a database host");
        assertTrue(endpoint.getPath().matches("/[A-Za-z0-9_-]{1,64}"), "Supply a database name");

        var config = new YamlConfiguration();
        var plugin = StorageTestFixture.plugin(folder, config);
        var sqlite = new StorageDatabase(plugin);
        Path outboxPath = folder.resolve("transfers");
        var outbox = new TransferOutbox(outboxPath);
        StorageMigration.prepare(plugin, sqlite, outbox);
        var state = folder.resolve("storage-state.yml");
        byte[] sqliteState = Files.readAllBytes(state);
        UUID player = UUID.randomUUID();
        try (var connection = sqlite.openConnection(); var sql = connection.createStatement();
             var audit = connection.prepareStatement("INSERT INTO nexus_admin_audit(ts, target_uuid, action) VALUES(1, ?, 'LEGACY')")) {
            sql.execute("DROP TABLE " + VoidFilterCustody.RECEIPTS);
            sql.execute("ALTER TABLE nexus_admin_audit DROP COLUMN world_group");
            sql.execute("ALTER TABLE nexus_admin_audit DROP COLUMN mode");
            audit.setString(1, player.toString());
            audit.executeUpdate();
        }
        var deposit = outbox.entry(player, STONE, null, 23, 23, 0, "pending before backend switch");
        seal(outbox, deposit);

        String setting = "storage." + type + ".";
        config.set("storage.type", type);
        config.set(setting + "host", endpoint.getHost());
        config.set(setting + "port", endpoint.getPort() == -1 ? 3306 : endpoint.getPort());
        config.set(setting + "database", endpoint.getPath().substring(1));
        config.set(setting + "username", System.getProperty(property + "user", "root"));
        config.set(setting + "password", System.getProperty(property + "password", ""));
        config.set(setting + "ssl-mode", System.getProperty(property + "ssl-mode", type.equals("mysql") ? "DISABLED" : "disable"));
        var destination = new StorageDatabase(plugin);

        try (var connection = destination.openConnection()) {
            try (var rows = connection.getMetaData().getTables(connection.getCatalog(), null, "%", new String[]{"TABLE"})) {
                assertFalse(rows.next(), "Migration tests require a dedicated empty disposable database");
            }
            StorageManager.ensureSchema(connection, destination);
            try (var sql = connection.createStatement()) {
                sql.execute("""
                    CREATE TRIGGER reject_nexus_copy BEFORE INSERT ON nexus_lifetime_player_totals
                    FOR EACH ROW SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT = 'Injected copy failure'
                    """);
            }
        }

        SQLException failure = assertThrows(SQLException.class, () -> StorageMigration.prepare(plugin, destination, outbox));
        assertTrue(failure.getMessage().contains("Injected copy failure"), failure.getMessage());
        assertArrayEquals(sqliteState, Files.readAllBytes(state));
        assertTrue(outbox.ready().isEmpty());
        try (var connection = sqlite.openConnection()) {
            assertEquals(23, scalar(connection, "SELECT amount FROM nexus_storage"));
        }
        try (var connection = destination.openConnection(); var sql = connection.createStatement()) {
            assertEquals(0, scalar(connection, "SELECT COUNT(*) FROM nexus_storage"));
            assertEquals(0, scalar(connection, "SELECT COUNT(*) FROM blocknexus_dataset"));
            sql.execute("DROP TRIGGER reject_nexus_copy");
        }

        StorageMigration.prepare(plugin, destination, new TransferOutbox(outboxPath));
        assertEquals(type, YamlConfiguration.loadConfiguration(state.toFile()).getString("type"));

        // Simulate a completed copy whose active-state update was lost before restart.
        Files.write(state, sqliteState);
        try (var connection = destination.openConnection(); var sql = connection.createStatement()) {
            sql.executeUpdate("UPDATE nexus_storage SET amount=99");
            sql.executeUpdate("UPDATE nexus_lifetime_player_totals SET amount=99");
        }
        StorageMigration.prepare(plugin, destination, new TransferOutbox(outboxPath));
        assertEquals(type, YamlConfiguration.loadConfiguration(state.toFile()).getString("type"));

        var remoteOutbox = new TransferOutbox(outboxPath);
        var remoteDeposit = remoteOutbox.entry(player, STONE, null, 26, 3, -1, "commit before acknowledgement");
        seal(remoteOutbox, remoteDeposit);
        try (var connection = destination.openConnection();
             var audit = connection.prepareStatement("""
                 INSERT INTO nexus_admin_audit(ts, target_uuid, action, delta, world_group, mode)
                 VALUES(2, ?, 'ADD', 3, 'builders', 'player')
                 """)) {
            assertEquals(23, scalar(connection, "SELECT amount FROM nexus_storage"));
            assertEquals(23, scalar(connection, "SELECT amount FROM nexus_lifetime_player_totals"));
            assertEquals(1, scalar(connection, "SELECT COUNT(*) FROM nexus_admin_audit WHERE world_group IS NULL AND mode IS NULL"));
            audit.setString(1, player.toString());
            audit.executeUpdate();
            TransferPersistence.commit(connection, type, remoteDeposit);
        }
        StorageMigration.prepare(plugin, destination, remoteOutbox);
        assertTrue(remoteOutbox.ready().isEmpty());
        try (var connection = destination.openConnection()) {
            assertEquals(26, scalar(connection, "SELECT amount FROM nexus_storage"));
            assertEquals(26, scalar(connection, "SELECT amount FROM nexus_lifetime_player_totals"));
            assertEquals(1, scalar(connection, "SELECT COUNT(*) FROM nexus_tracked_items WHERE slot=0"));
        }

        // A committed clear whose publication was lost must resolve against the remote source at the switch.
        var sample = new VoidFilterCustody.Entry(UUID.randomUUID(), player, false, "STONE",
            "test sample payload", 1, VoidFilterCustody.State.COMMITTING);
        remoteOutbox.filterCustody().save(sample);
        try (var connection = destination.openConnection(); var sql = connection.createStatement()) {
            sql.executeUpdate("INSERT INTO nexus_trash_filter(uuid, slot, material, item_stack) VALUES ('"
                + player + "', 0, 'STONE', 'test sample payload')");
            connection.setAutoCommit(false);
            assertEquals(1, sql.executeUpdate("DELETE FROM nexus_trash_filter WHERE uuid='" + player + "' AND slot=0"));
            VoidFilterCustody.recordCommit(connection, destination, sample);
            connection.commit();
        }
        config.set("storage.type", "sqlite");
        var switchedOutbox = new TransferOutbox(outboxPath);
        StorageMigration.prepare(plugin, sqlite, switchedOutbox);
        assertEquals(java.util.List.of(sample.withState(VoidFilterCustody.State.RETURN)),
            switchedOutbox.filterCustody().returns(player));
        assertEquals("sqlite", YamlConfiguration.loadConfiguration(state.toFile()).getString("type"));
        try (var connection = sqlite.openConnection()) {
            assertEquals(1, scalar(connection, "SELECT COUNT(*) FROM nexus_admin_audit WHERE world_group='builders' AND mode='player'"));
            assertEquals(26, scalar(connection, "SELECT amount FROM nexus_storage"));
            assertEquals(26, scalar(connection, "SELECT amount FROM nexus_lifetime_player_totals"));
            assertEquals(0, scalar(connection, "SELECT COUNT(*) FROM nexus_trash_filter"));
        }
        verifyRemoteAdminMerge(destination, plugin);
        verifyRemoteNetwork(destination, plugin);
    }

    private void verifyRemoteNetwork(StorageDatabase database, JavaPlugin plugin) throws Exception {
        var storage = new StorageManager(plugin, database, new TransferOutbox(folder.resolve("network-transfers")));
        try {
            var bins = storage.networkedBins();
            UUID sender = UUID.randomUUID();
            UUID player = UUID.randomUUID();
            assertTrue(bins.invite(sender, player, STONE));
            var binding = new NexusTrackingManager.NetworkBinding(0, Map.of());
            var joined = bins.accept(player, bins.invitations(player).getFirst(), null,
                () -> true, () -> true, () -> binding, Runnable::run).get(10, TimeUnit.SECONDS);
            assertEquals(NetworkedBins.Status.COMMITTED, joined.status());
            try (var conn = database.openConnection();
                 var duplicate = conn.prepareStatement("""
                     INSERT INTO nexus_network_members
                         (network_id, player_uuid, world_group, mode, material, active, deposited, withdrawn)
                     VALUES (?,?,?,'PLAYER','STONE',1,0,0)
                     """)) {
                assertEquals(2, scalar(conn, "SELECT COUNT(*) FROM nexus_network_members WHERE active=1"));
                assertEquals(1, scalar(conn, "SELECT COUNT(*) FROM nexus_tracked_items WHERE slot=0 AND material='STONE'"
                    + " AND uuid='" + player + "'"));
                duplicate.setString(1, UUID.randomUUID().toString());
                duplicate.setString(2, player.toString());
                duplicate.setString(3, STONE.worldGroup());
                assertThrows(SQLException.class, duplicate::executeUpdate);
            }
            StorageTestFixture.leave(bins, player, STONE);
            try (var conn = database.openConnection()) {
                assertEquals(0, scalar(conn, "SELECT COUNT(*) FROM nexus_network_members WHERE active=1"));
            }
        } finally {
            storage.close();
            assertTrue(storage.databaseWriter().awaitTermination(5, TimeUnit.SECONDS));
        }
    }

    private void verifyRemoteAdminMerge(StorageDatabase database, JavaPlugin plugin) throws Exception {
        var storage = new StorageManager(plugin, database, new TransferOutbox(folder.resolve("admin-transfers")));
        try {
            var tracking = new NexusTrackingManager(plugin, database, storage.databaseWriter());
            UUID target = UUID.randomUUID();
            String group = "admin-merge";
            storage.setAmount(TrackingMode.SERVER, group, target, "STONE", 23);
            storage.setAmount(TrackingMode.PLAYER, group, target, "DIRT", 8);
            storage.setUpgradedSlotsExact(group, target, 6);
            tracking.setSlotMaterial(group, target, 3, Material.DIRT);
            var plan = storage.previewAdminMerge(tracking, group, target, 1, name -> true, name -> true);
            var actor = new StorageManager.AdminActor(null, "Console");
            try (var connection = database.openConnection(); var sql = connection.createStatement()) {
                sql.execute("""
                    CREATE TRIGGER reject_nexus_admin BEFORE INSERT ON nexus_admin_audit FOR EACH ROW
                    BEGIN
                        IF NEW.action = 'MERGE_SERVER_TO_PLAYER_SLOTS' THEN
                            SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT='Injected admin audit failure';
                        END IF;
                    END
                    """);
                assertEquals(StorageManager.AdminStatus.FAILED, storage.mergeAdminLedger(tracking, plan, actor).status());
                assertEquals(8, scalar(connection, "SELECT SUM(amount) FROM nexus_storage WHERE world_group='admin-merge' AND mode='player'"));
                assertEquals(6, scalar(connection, "SELECT slots FROM nexus_upgrades WHERE world_group='admin-merge'"));
                assertEquals(1, scalar(connection, "SELECT COUNT(*) FROM nexus_tracked_items WHERE world_group='admin-merge' AND slot=3 AND material='DIRT'"));
                assertEquals(0, scalar(connection, "SELECT COUNT(*) FROM nexus_admin_audit WHERE world_group='admin-merge'"));
                sql.execute("DROP TRIGGER reject_nexus_admin");

                assertEquals(StorageManager.AdminStatus.APPLIED, storage.mergeAdminLedger(tracking, plan, actor).status());
                assertEquals(23, scalar(connection, "SELECT SUM(amount) FROM nexus_storage WHERE world_group='admin-merge' AND mode='player'"));
                assertEquals(1, scalar(connection, "SELECT slots FROM nexus_upgrades WHERE world_group='admin-merge'"));
                assertEquals(1, scalar(connection, "SELECT COUNT(*) FROM nexus_tracked_items WHERE world_group='admin-merge' AND slot=0 AND material='STONE'"));
                assertEquals(3, scalar(connection, "SELECT COUNT(*) FROM nexus_admin_audit WHERE world_group='admin-merge' AND mode='player'"));
            }
        } finally {
            storage.close();
            assertTrue(storage.databaseWriter().awaitTermination(5, TimeUnit.SECONDS));
        }
    }
}
