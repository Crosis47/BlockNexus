package com.example.blocknexus;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.UUID;

final class TransferPersistence {
    private static final String CURSORS = "nexus_transfer_cursors";
    private record Stock(UUID player, NetworkedBins.Bin bin) {}

    private TransferPersistence() {}

    static void ensureSchema(Connection connection, String tableOptions) throws SQLException {
        try (var statement = connection.createStatement()) {
            statement.execute("CREATE TABLE IF NOT EXISTS " + CURSORS
                + " (writer_id VARCHAR(36) NOT NULL PRIMARY KEY, last_sequence BIGINT NOT NULL)" + tableOptions);
        }
    }

    static void requireTransactionalTables(Connection connection, String type) throws SQLException {
        if ("sqlite".equals(type)) return;
        try (var statement = connection.createStatement();
             var rows = statement.executeQuery("""
                 SELECT COUNT(*)
                 FROM information_schema.tables
                 WHERE table_schema=DATABASE() AND engine='InnoDB'
                   AND table_name IN ('nexus_storage','nexus_tracked_items','nexus_lifetime_player_totals',
                                      'nexus_network_members','nexus_transfer_cursors','nexus_admin_audit','nexus_upgrades')
                 """)) {
            if (!rows.next() || rows.getInt(1) != 7) {
                throw new SQLException("All Nexus transfer tables must use InnoDB.");
            }
        }
    }

    // Only the current cursor can be an ordinary commit awaiting outbox cleanup. Older
    // records may have been overtaken by a previous version. Never discard or rewind them.
    static void replay(Connection connection, String type, TransferOutbox.Entry transfer) throws SQLException {
        commit(connection, type, transfer, true);
    }

    // Validate the entire chain before deleting any evidence. An exact cursor is a retry
    // after commit, so its effect is already included in the database starting balance.
    static void verifyBatch(Connection connection, List<TransferOutbox.Entry> batch) throws SQLException {
        var balances = new HashMap<Stock, Long>();
        var cursors = new HashMap<UUID, Long>();
        try (var query = connection.prepareStatement("SELECT last_sequence FROM " + CURSORS + " WHERE writer_id=?")) {
            for (var entry : batch) {
                Long cursor = cursors.get(entry.writer());
                if (cursor == null) {
                    query.setString(1, entry.writer().toString());
                    try (var rows = query.executeQuery()) {
                        cursor = rows.next() ? rows.getLong(1) : 0L;
                    }
                    cursors.put(entry.writer(), cursor);
                }
                if (entry.sequence() < cursor) verifyReplayCursor(connection, entry);
                if (entry.sequence() <= cursor || entry.craftUpgrade() || entry.change() == 0) continue;
                var key = new Stock(entry.player(), entry.bin());
                Long previous = balances.get(key);
                verifyBalance(entry, previous == null ? storedBalance(connection, entry, false) : previous);
                balances.put(key, (long) entry.balance());
            }
        }
    }

    private static long storedBalance(Connection connection, TransferOutbox.Entry entry, boolean lock) throws SQLException {
        try (var query = connection.prepareStatement(
            "SELECT amount FROM nexus_storage WHERE uuid=? AND mode=? AND world_group=? AND material=?"
                + (lock ? " FOR UPDATE" : ""))) {
            query.setString(1, entry.player().toString());
            query.setString(2, entry.bin().mode().name().toLowerCase(Locale.ROOT));
            query.setString(3, entry.bin().worldGroup());
            query.setString(4, entry.bin().material());
            try (var rows = query.executeQuery()) {
                return rows.next() ? rows.getLong(1) : 0L;
            }
        }
    }

    private static void verifyBalance(TransferOutbox.Entry entry, long previous) throws SQLException {
        if ((long) entry.balance() - entry.change() != previous) {
            throw new SQLException("Nexus replay balance mismatch for " + entry.writer() + "/" + entry.sequence()
                + " player=" + entry.player() + " bin=" + entry.bin() + " previous=" + previous
                + " change=" + entry.change() + " recorded=" + entry.balance()
                + ". Preserve the outbox and reconcile against the original database and Minecraft saves.");
        }
    }

    private static void verifyReplayCursor(Connection connection, TransferOutbox.Entry transfer) throws SQLException {
        try (var query = connection.prepareStatement("SELECT last_sequence FROM " + CURSORS + " WHERE writer_id=?")) {
            query.setString(1, transfer.writer().toString());
            try (var rows = query.executeQuery()) {
                if (!rows.next()) throw new SQLException("Missing Nexus cursor for " + transfer.writer());
                if (rows.getLong(1) != transfer.sequence()) {
                    throw new SQLException("Nexus transfer " + transfer.writer() + "/" + transfer.sequence()
                        + " for " + transfer.player() + " (" + transfer.context() + ") is behind cursor "
                        + rows.getLong(1) + ". Cannot verify whether it committed. Preserve the outbox and reconcile "
                        + "against the original database and Minecraft saves before restarting.");
                }
            }
        }
    }

    static void commit(Connection connection, String type, TransferOutbox.Entry transfer) throws SQLException {
        commit(connection, type, transfer, false);
    }

    private static void commit(Connection connection, String type, TransferOutbox.Entry transfer, boolean replay)
        throws SQLException {
        if ("sqlite".equals(type)) configureSqliteTransaction(connection);
        connection.setAutoCommit(false);
        try {
            if (claim(connection, type, transfer)) {
                if (transfer.craftUpgrade()) {
                    if (transfer.change() == 1) saveUpgrade(connection, type, transfer);
                } else {
                    if (replay && transfer.change() != 0) {
                        // SQLite already holds the writer lock from claim(). Lock the remote stock row too.
                        verifyBalance(transfer, storedBalance(connection, transfer, !"sqlite".equals(type)));
                    }
                    saveStockTransfer(connection, type, transfer);
                }
            } else if (replay) {
                verifyReplayCursor(connection, transfer);
            }
            connection.commit();
        } catch (SQLException | RuntimeException failure) {
            try {
                connection.rollback();
            } catch (SQLException rollback) {
                failure.addSuppressed(rollback);
            }
            throw failure;
        }
    }

    private static void saveStockTransfer(Connection connection, String type, TransferOutbox.Entry transfer) throws SQLException {
        if (transfer.change() != 0) saveBalance(connection, type, transfer);
        if (transfer.bindingSlot() >= 0) saveBinding(connection, type, transfer);
        if (transfer.network() != null && transfer.change() != 0) saveNetworkActivity(connection, transfer);
        if (transfer.adminAudit() != null) {
            saveAdminTransferAudit(connection, transfer);
        } else if (transfer.change() > 0) {
            saveLifetime(connection, type, transfer);
        }
    }

    private static void saveUpgrade(Connection connection, String type, TransferOutbox.Entry transfer) throws SQLException {
        try (var statement = connection.prepareStatement(
            "INSERT INTO nexus_upgrades (uuid,world_group,slots) VALUES (?,?,?) "
                + StorageDatabase.upsertFor(type, "uuid, world_group", "slots"))) {
            statement.setString(1, transfer.player().toString());
            statement.setString(2, transfer.bin().worldGroup());
            statement.setInt(3, transfer.balance());
            statement.executeUpdate();
        }
    }

    static void configureSqliteTransaction(Connection connection) throws SQLException {
        try (var statement = connection.createStatement()) {
            statement.execute("PRAGMA busy_timeout=5000");
            statement.execute("PRAGMA synchronous=FULL");
        }
    }

    private static void saveAdminTransferAudit(Connection connection, TransferOutbox.Entry transfer) throws SQLException {
        var bin = transfer.bin();
        var scope = new NexusPlugin.AdminScope(bin.worldGroup(), bin.mode());
        var audit = transfer.adminAudit();
        if (transfer.bindingSlot() >= 0) {
            String action = transfer.clearsBinding() ? "GUI_CLEAR_NODE" : "GUI_BIND_NODE";
            StorageManager.insertAdminAudit(connection, scope, transfer.player(), action, bin.material(), 0,
                audit.actor(), audit.timestamp());
        }
        if (transfer.change() == 0) return;
        String action = transfer.change() > 0 ? "GUI_OFFER" : "GUI_WITHDRAW";
        StorageManager.insertAdminAudit(connection, scope, transfer.player(), action, bin.material(), transfer.change(),
            audit.actor(), audit.timestamp());
    }

    static boolean claim(Connection connection, String type, TransferOutbox.Entry transfer) throws SQLException {
        String writer = transfer.writer().toString();
        try (var insert = connection.prepareStatement("INSERT INTO " + CURSORS
            + " (writer_id,last_sequence) VALUES (?,0) " + StorageDatabase.upsertFor(type, "writer_id", "writer_id"))) {
            insert.setString(1, writer);
            insert.executeUpdate();
        }
        try (var advance = connection.prepareStatement("UPDATE " + CURSORS
            + " SET last_sequence=? WHERE writer_id=? AND last_sequence<?")) {
            advance.setLong(1, transfer.sequence());
            advance.setString(2, writer);
            advance.setLong(3, transfer.sequence());
            return advance.executeUpdate() == 1;
        }
    }

    private static void saveBalance(Connection connection, String type, TransferOutbox.Entry transfer) throws SQLException {
        try (var statement = connection.prepareStatement(
            "INSERT INTO nexus_storage (uuid,mode,world_group,material,amount) VALUES (?,?,?,?,?) "
                + StorageDatabase.upsertFor(type, "uuid, mode, world_group, material", "amount"))) {
            statement.setString(1, transfer.player().toString());
            statement.setString(2, transfer.bin().mode().name().toLowerCase(java.util.Locale.ROOT));
            statement.setString(3, transfer.bin().worldGroup());
            statement.setString(4, transfer.bin().material());
            statement.setInt(5, transfer.balance());
            statement.executeUpdate();
        }
    }

    private static void saveBinding(Connection connection, String type, TransferOutbox.Entry transfer) throws SQLException {
        try (var statement = connection.prepareStatement(
            "INSERT INTO nexus_tracked_items (uuid,world_group,slot,material) VALUES (?,?,?,?) "
                + StorageDatabase.upsertFor(type, "uuid, world_group, slot", "material"))) {
            statement.setString(1, transfer.player().toString());
            statement.setString(2, transfer.bin().worldGroup());
            statement.setInt(3, transfer.bindingSlot());
            statement.setString(4, transfer.bindingMaterial());
            statement.executeUpdate();
        }
    }

    private static void saveNetworkActivity(Connection connection, TransferOutbox.Entry transfer) throws SQLException {
        try (var statement = connection.prepareStatement(
            "UPDATE nexus_network_members SET deposited=deposited+?, withdrawn=withdrawn+?"
                + " WHERE network_id=? AND player_uuid=? AND active=1")) {
            statement.setInt(1, Math.max(0, transfer.change()));
            statement.setLong(2, Math.max(0L, -(long) transfer.change()));
            statement.setString(3, transfer.network().toString());
            statement.setString(4, transfer.player().toString());
            if (statement.executeUpdate() != 1) throw new SQLException("Missing active Nexus node membership");
        }
    }

    private static void saveLifetime(Connection connection, String type, TransferOutbox.Entry transfer) throws SQLException {
        String table = StorageManager.PLAYER_LIFETIME_TABLE;
        try (var statement = connection.prepareStatement("INSERT INTO " + table + " (uuid,amount) VALUES (?,?) "
            + StorageDatabase.incrementFor(type, table, "uuid"))) {
            statement.setString(1, transfer.player().toString());
            statement.setInt(2, transfer.change());
            statement.executeUpdate();
        }
    }
}
