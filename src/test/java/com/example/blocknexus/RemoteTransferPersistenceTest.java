package com.example.blocknexus;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

class RemoteTransferPersistenceTest {
    @TempDir
    Path temporary;

    @Test
    void mysql() throws Exception {
        verify("mysql");
    }

    @Test
    void mariadb() throws Exception {
        verify("mariadb");
    }

    private void verify(String type) throws Exception {
        String property = "blocknexus.test." + type + ".";
        String url = System.getProperty(property + "url");
        assumeTrue(url != null, "Set a disposable, empty database URL to test " + type);
        String username = System.getProperty(property + "user", "root");
        String password = System.getProperty(property + "password", "");
        try (Connection connection = DriverManager.getConnection(url, username, password)) {
            initialiseEmptyDatabase(connection);
            TransferPersistence.requireTransactionalTables(connection, type);
        }

        UUID player = UUID.randomUUID();
        UUID network = UUID.randomUUID();
        var bin = new NetworkedBins.Bin("remote", NexusTrackingManager.TrackingMode.PLAYER, "STONE");
        Path path = temporary.resolve("outbox");
        var outbox = new TransferOutbox(path);
        var deposit = outbox.entry(player, bin, network, 20, 20, 1, "remote test deposit");
        outbox.prepare(deposit);
        outbox.seal(deposit);
        DurableTransfers.Committer writer = entry -> {
            try (Connection connection = DriverManager.getConnection(url, username, password)) {
                TransferPersistence.commit(connection, type, entry);
            }
        };
        assertThrows(SQLException.class, () -> writer.commit(deposit));
        try (Connection connection = DriverManager.getConnection(url, username, password)) {
            assertEquals(0, scalar(connection, "SELECT COUNT(*) FROM nexus_storage"));
            assertEquals(0, scalar(connection, "SELECT COUNT(*) FROM nexus_transfer_cursors"));
            assertEquals(0, scalar(connection, "SELECT COUNT(*) FROM nexus_tracked_items"));
            try (var statement = connection.prepareStatement("INSERT INTO nexus_network_members VALUES (?,?,1,0,0)")) {
                statement.setString(1, network.toString());
                statement.setString(2, player.toString());
                statement.executeUpdate();
            }
        }

        writer.commit(deposit);
        var withdrawal = outbox.entry(player, bin, network, 13, -7, -1, "remote test withdrawal");
        outbox.prepare(withdrawal);
        outbox.seal(withdrawal);
        DurableTransfers.recover(new TransferOutbox(path), writer);
        writer.commit(withdrawal);
        UUID adminTarget = UUID.randomUUID();
        var audit = new TransferOutbox.AdminAudit(new StorageManager.AdminActor(UUID.randomUUID(), "Operator"), 42);
        var adminOffer = outbox.entry(adminTarget, bin, null, 6, 6, -1, "admin offer", audit).withEffect(3);
        writer.commit(adminOffer);
        writer.commit(adminOffer);
        var upgrade = outbox.craftUpgrade(player, "remote", 6, "remote-craft");
        outbox.prepare(upgrade);
        outbox.seal(upgrade);
        writer.commit(upgrade);
        DurableTransfers.recover(outbox, writer);
        try (Connection connection = DriverManager.getConnection(url, username, password)) {
            assertEquals(6, scalar(connection, "SELECT slots FROM nexus_upgrades WHERE world_group='remote'"));
            assertEquals(13, scalar(connection, "SELECT amount FROM nexus_storage WHERE uuid='" + player + "'"));
            assertEquals(3, scalar(connection, "SELECT amount FROM nexus_storage WHERE uuid='" + adminTarget + "'"));
            assertEquals(20, scalar(connection, "SELECT amount FROM nexus_lifetime_player_totals"));
            assertEquals(20, scalar(connection, "SELECT deposited FROM nexus_network_members"));
            assertEquals(7, scalar(connection, "SELECT withdrawn FROM nexus_network_members"));
            assertEquals(1, scalar(connection, "SELECT COUNT(*) FROM nexus_tracked_items WHERE slot=1"));
            assertEquals(3, scalar(connection, "SELECT delta FROM nexus_admin_audit WHERE action='GUI_OFFER'"));
            assertEquals(1, scalar(connection, "SELECT COUNT(*) FROM nexus_admin_audit"));
        }
        assertTrue(outbox.ready().isEmpty());
    }

    private void initialiseEmptyDatabase(Connection connection) throws SQLException {
        try (var rows = connection.getMetaData().getTables(connection.getCatalog(), null, "%", new String[]{"TABLE"})) {
            if (rows.next()) throw new IllegalArgumentException("Remote transfer tests require an empty disposable database");
        }
        try (var statement = connection.createStatement()) {
            statement.execute("CREATE TABLE nexus_storage (uuid VARCHAR(36),mode VARCHAR(16),world_group VARCHAR(512),"
                + " material VARCHAR(128),amount INT,PRIMARY KEY(uuid,mode,world_group,material)) ENGINE=InnoDB");
            statement.execute("CREATE TABLE nexus_tracked_items (uuid VARCHAR(36),world_group VARCHAR(512),slot INT,"
                + " material VARCHAR(128),PRIMARY KEY(uuid,world_group,slot)) ENGINE=InnoDB");
            statement.execute("CREATE TABLE nexus_lifetime_player_totals (uuid VARCHAR(36) PRIMARY KEY,amount BIGINT) ENGINE=InnoDB");
            statement.execute("CREATE TABLE nexus_upgrades (uuid VARCHAR(36), world_group VARCHAR(512), slots INT,"
                + " PRIMARY KEY(uuid,world_group)) ENGINE=InnoDB");
            statement.execute("CREATE TABLE nexus_network_members (network_id VARCHAR(36),player_uuid VARCHAR(36),active INT,"
                + " deposited BIGINT,withdrawn BIGINT,PRIMARY KEY(network_id,player_uuid)) ENGINE=InnoDB");
            statement.execute("CREATE TABLE nexus_admin_audit (ts BIGINT,actor_uuid VARCHAR(36),actor_name VARCHAR(128),"
                + " target_uuid VARCHAR(36),action VARCHAR(64),material VARCHAR(128),delta INTEGER,world_group VARCHAR(512),"
                + " mode VARCHAR(16)) ENGINE=InnoDB");
        }
        TransferPersistence.ensureSchema(connection, " ENGINE=InnoDB");
    }

    private static long scalar(Connection connection, String sql) throws SQLException {
        try (var statement = connection.createStatement(); var rows = statement.executeQuery(sql)) {
            assertTrue(rows.next());
            return rows.getLong(1);
        }
    }
}
