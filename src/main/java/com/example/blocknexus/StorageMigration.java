package com.example.blocknexus;

import org.bukkit.configuration.InvalidConfigurationException;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.plugin.java.JavaPlugin;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;

final class StorageMigration {
    private static final String STATE_FILE = "storage-state.yml";
    private static final String DATASET_TABLE = "blocknexus_dataset";
    private static final int DATASET_ROW = 1;
    private static final int ENDER_CHEST_RESET_ROW = 2;
    private static final int BATCH_SIZE = 500;
    private static final List<Table> TABLES = List.of(
        new Table("nexus_storage", "uuid, mode, world_group, material, amount"),
        new Table("nexus_upgrades", "uuid, world_group, slots"),
        new Table("nexus_tracked_items", "uuid, world_group, slot, material"),
        new Table("nexus_network_members", "network_id, player_uuid, world_group, mode, material, active, deposited, withdrawn"),
        new Table("nexus_player_settings", "uuid, cull_overflow, sound_enabled, trash_filter_enabled"),
        new Table("nexus_trash_filter", "uuid, slot, material, item_stack"),
        new Table(VoidFilterCustody.RECEIPTS, "uuid, edit_id"),
        new Table("nexus_admin_audit", "id, ts, actor_uuid, actor_name, target_uuid, action, material, delta, world_group, mode"),
        new Table(StorageManager.PLAYER_LIFETIME_TABLE, "uuid, amount"),
        new Table(StorageManager.OVERDRAFT_NOTICE_TABLE, "id, player_uuid, departed_uuid, material, amount")
    );
    private static final List<String> RETIRED_TABLES = List.of(
        "archive_bins", "archive_invites", "archive_members",
        "archive_player_state", "archive_storage", "archive_ledgers"
    );
    private static final List<String> LEGACY_METRICS_TABLES = List.of(
        "nexus_lifetime_collected", "nexus_metric_players", "nexus_metric_counters"
    );

    private record Table(String name, String columns) {}

    private record Transfer(boolean copied, UUID enderChestReset) {}

    private record ActiveStorage(String type, String endpoint, UUID dataset, UUID pendingReset) {
        static ActiveStorage read(Path file) throws IOException, InvalidConfigurationException {
            if (Files.notExists(file)) return null;
            YamlConfiguration config = new YamlConfiguration();
            config.load(file.toFile());
            String type = config.getString("type", "");
            String endpoint = config.getString("endpoint", "");
            try {
                if (!StorageDatabase.supportsType(type) || endpoint.isBlank()) {
                    throw new IllegalArgumentException("Missing database location");
                }
                UUID dataset = UUID.fromString(config.getString("dataset", ""));
                String pending = config.getString("pending-reset");
                return new ActiveStorage(type, endpoint, dataset, pending == null ? null : UUID.fromString(pending));
            } catch (IllegalArgumentException e) {
                throw new IOException("Invalid " + STATE_FILE, e);
            }
        }

        static void save(Path file, StorageDatabase database, UUID dataset) throws IOException {
            new ActiveStorage(database.type(), database.endpoint(), dataset, null).save(file);
        }

        void save(Path file) throws IOException {
            YamlConfiguration config = new YamlConfiguration();
            config.options().setHeader(List.of("Block Nexus tracks its active database here. Change storage settings in config.yml."));
            config.set("type", type);
            config.set("endpoint", endpoint);
            config.set("dataset", dataset.toString());
            if (pendingReset != null) config.set("pending-reset", pendingReset.toString());
            NexusConfiguration.writeConfig(config, file);
        }

        boolean matches(StorageDatabase database) {
            return type.equals(database.type()) && endpoint.equals(database.endpoint());
        }
    }

    private StorageMigration() {}

    static boolean scheduleReset(JavaPlugin plugin, StorageDatabase database, boolean schedule)
        throws IOException, InvalidConfigurationException {
        Path stateFile = plugin.getDataFolder().toPath().resolve(STATE_FILE);
        ActiveStorage active = ActiveStorage.read(stateFile);
        if (active == null || !active.matches(database)) {
            throw new IOException("The active database does not match " + STATE_FILE + ".");
        }
        if (schedule == (active.pendingReset() != null)) return false;
        UUID pendingReset = schedule ? UUID.randomUUID() : null;
        new ActiveStorage(active.type(), active.endpoint(), active.dataset(), pendingReset).save(stateFile);
        return true;
    }

    static UUID prepare(JavaPlugin plugin, StorageDatabase destination, TransferOutbox outbox)
        throws IOException, InvalidConfigurationException, SQLException {
        Path stateFile = plugin.getDataFolder().toPath().resolve(STATE_FILE);
        ActiveStorage active = ActiveStorage.read(stateFile);
        var custody = outbox.filterCustody();
        recoverTransfers(plugin, active, destination, outbox);
        recoverFilterCustody(plugin, active, destination, custody);
        if (active == null) {
            try (Connection conn = destination.openConnection()) {
                createDatasetTable(conn, destination);
                UUID dataset = readDataset(conn);
                if (dataset == null) {
                    createStorageTables(conn, destination);
                    dataset = UUID.randomUUID();
                    insertDataset(conn, dataset);
                } else {
                    requireCurrentLayout(conn);
                }
                UUID enderChestReset = readDatasetValue(conn, ENDER_CHEST_RESET_ROW);
                ActiveStorage.save(stateFile, destination, dataset);
                return enderChestReset;
            }
        }

        if (active.pendingReset() != null) {
            applyReset(stateFile, active, destination);
            plugin.getLogger().info("Block Nexus database reset complete.");
            return active.pendingReset();
        }

        if (active.type().equals(destination.type())) {
            try (Connection conn = destination.openExistingConnection()) {
                if (active.matches(destination) && isEmptyDatabase(conn, destination)) {
                    UUID replacement = UUID.randomUUID();
                    initializeReplacement(conn, destination, replacement, stateFile);
                    plugin.getLogger().warning("The recorded Block Nexus database was empty. Created a fresh dataset.");
                    return replacement;
                }
                requireDataset(conn, active.dataset(), "configured");
                requireCurrentLayout(conn);
                UUID enderChestReset = readDatasetValue(conn, ENDER_CHEST_RESET_ROW);
                if (!active.endpoint().equals(destination.endpoint())) {
                    ActiveStorage.save(stateFile, destination, active.dataset());
                }
                return enderChestReset;
            }
        }

        StorageDatabase source = new StorageDatabase(plugin, active.type());
        if (!active.endpoint().equals(source.endpoint())) {
            throw new SQLException("The previous database location changed. Restore its settings in config.yml before switching drivers.");
        }
        Transfer transfer = transfer(plugin, source, destination, active.dataset());
        ActiveStorage.save(stateFile, destination, active.dataset());
        String message = transfer.copied() ? "Nexus storage transfer complete." : "Nexus storage driver changed in place.";
        plugin.getLogger().info(message + " " + destination.name() + " is now active.");
        return transfer.enderChestReset();
    }

    private static void recoverTransfers(JavaPlugin plugin, ActiveStorage active, StorageDatabase destination,
                                         TransferOutbox outbox)
        throws IOException, SQLException {
        if (outbox.ready().isEmpty()) return;
        if (active == null) throw new IOException("Pending Nexus transfers require their original storage-state.yml.");
        StorageDatabase original = active.matches(destination) ? destination : new StorageDatabase(plugin, active.type());
        if (!active.matches(original)) throw new IOException("Restore the previous database settings to recover pending Nexus transfers.");
        try (Connection connection = original.openExistingConnection()) {
            requireDataset(connection, active.dataset(), "transfer outbox");
            TransferPersistence.ensureSchema(connection, original.tableOptions());
            TransferPersistence.requireTransactionalTables(connection, original.type());
        }
        DurableTransfers.recover(outbox, batch -> {
            try (Connection connection = original.openExistingConnection()) {
                TransferPersistence.verifyBatch(connection, batch);
            }
        }, entry -> {
            try (Connection connection = original.openExistingConnection()) {
                TransferPersistence.replay(connection, original.type(), entry);
            }
        });
    }

    private static void recoverFilterCustody(JavaPlugin plugin, ActiveStorage active, StorageDatabase destination,
                                             VoidFilterCustody custody) throws IOException, SQLException {
        for (var entry : custody.entries()) {
            if (entry.state() == VoidFilterCustody.State.RESERVED) {
                custody.finishEdit(entry, false);
            } else if (entry.state() == VoidFilterCustody.State.COMMITTING) {
                if (active == null) throw new IOException("Pending Void Filter edits require their original storage-state.yml.");
                StorageDatabase original = active.matches(destination) ? destination : new StorageDatabase(plugin, active.type());
                if (!active.matches(original)) {
                    throw new IOException("Restore the previous database settings to recover pending Void Filter edits.");
                }
                try (Connection connection = original.openExistingConnection()) {
                    requireDataset(connection, active.dataset(), "Void Filter custody");
                    custody.finishEdit(entry, VoidFilterCustody.wasCommitted(connection, original, entry));
                }
            } else if (VoidFilterCustody.unconfirmed(entry)) {
                plugin.getLogger().warning("Reconcile unconfirmed Void Filter custody with TransferRecovery. "
                    + VoidFilterCustody.describe(entry));
            }
        }
    }

    private static boolean isEmptyDatabase(Connection connection, StorageDatabase database) throws SQLException {
        // SQLite retains sqlite_sequence after the last AUTOINCREMENT table is dropped.
        String sql = database.isRemote()
            ? "SELECT 1 FROM information_schema.TABLES WHERE TABLE_SCHEMA=DATABASE() LIMIT 1"
            : "SELECT 1 FROM sqlite_master WHERE type IN ('table','view') AND name NOT GLOB 'sqlite_*' LIMIT 1";
        try (var statement = connection.createStatement(); var rows = statement.executeQuery(sql)) {
            return !rows.next();
        }
    }

    private static void initializeReplacement(Connection connection, StorageDatabase database, UUID replacement,
                                              Path stateFile) throws SQLException, IOException {
        createDatasetTable(connection, database);
        createStorageTables(connection, database);
        connection.setAutoCommit(false);
        try {
            insertDataset(connection, replacement);
            saveEnderChestReset(connection, replacement);
            connection.commit();
        } catch (SQLException | RuntimeException e) {
            rollback(connection, e);
            throw e;
        }
        ActiveStorage.save(stateFile, database, replacement);
    }

    private static void applyReset(Path stateFile, ActiveStorage active, StorageDatabase database)
        throws IOException, SQLException {
        if (!active.matches(database)) {
            throw new SQLException("A database reset is scheduled. Restore the previous storage settings in config.yml before starting Block Nexus.");
        }
        try (Connection connection = database.openExistingConnection()) {
            UUID replacement = active.pendingReset();
            if (isEmptyDatabase(connection, database)) {
                initializeReplacement(connection, database, replacement, stateFile);
                return;
            }
            UUID current = readDataset(connection);
            requireCurrentLayout(connection);
            if (active.dataset().equals(current)) {
                StorageManager.ensureLifetimePlayerTable(connection, database);
                StorageManager.ensureOverdraftNoticeTable(connection, database);
                VoidFilterCustody.ensureSchema(connection, database);
                Set<String> present = tableNames(connection, database.isRemote());
                List<String> legacyMetrics = LEGACY_METRICS_TABLES.stream().filter(present::contains).toList();
                if (database.isRemote()) {
                    requireTransactionalTables(connection, database.name(), legacyMetrics);
                    // MySQL and MariaDB implicitly commit DDL, so drop retired tables before the data transaction.
                    dropRetiredTables(connection, true);
                }
                connection.setAutoCommit(false);
                try (var statement = connection.createStatement();
                     var replace = connection.prepareStatement("UPDATE " + DATASET_TABLE + " SET dataset=? WHERE id=1 AND dataset=?")) {
                    replace.setString(1, replacement.toString());
                    replace.setString(2, current.toString());
                    if (replace.executeUpdate() != 1) {
                        throw new SQLException("The active dataset changed while resetting the database.");
                    }
                    // The reset ID invalidates unlocks in worlds that aren't loaded at startup.
                    saveEnderChestReset(connection, replacement);
                    for (Table table : TABLES) statement.executeUpdate("DELETE FROM " + table.name());
                    for (String table : legacyMetrics) statement.executeUpdate("DELETE FROM " + table);
                    if (!database.isRemote()) dropRetiredTables(connection, false);
                    connection.commit();
                } catch (SQLException | RuntimeException e) {
                    rollback(connection, e);
                    throw e;
                }
            } else if (!replacement.equals(current)) {
                throw new SQLException("The configured database does not match the scheduled reset in " + STATE_FILE + ".");
            } else {
                // Also finish a committed reset from a build that didn't record the unlock reset.
                saveEnderChestReset(connection, replacement);
            }
            // A retry after the commit never deletes the new dataset's rows.
            ActiveStorage.save(stateFile, database, replacement);
        }
    }

    private static void dropRetiredTables(Connection connection, boolean remote) throws SQLException {
        Set<String> present = tableNames(connection, remote);
        try (var statement = connection.createStatement()) {
            for (String table : RETIRED_TABLES) {
                if (present.contains(table)) statement.executeUpdate("DROP TABLE IF EXISTS " + table);
            }
        } catch (SQLException e) {
            throw new SQLException("Could not remove retired archive tables. Check the database user's DROP privilege. " + e.getMessage(), e);
        }
    }

    private static Set<String> tableNames(Connection connection, boolean remote) throws SQLException {
        String sql = remote
            ? "SELECT TABLE_NAME FROM information_schema.TABLES WHERE TABLE_SCHEMA=DATABASE() AND TABLE_TYPE='BASE TABLE'"
            : "SELECT name FROM sqlite_master WHERE type='table'";
        Set<String> tables = new HashSet<>();
        try (var statement = connection.createStatement(); var rows = statement.executeQuery(sql)) {
            while (rows.next()) tables.add(rows.getString(1));
        }
        return tables;
    }

    private static Transfer transfer(JavaPlugin plugin, StorageDatabase source, StorageDatabase destination, UUID dataset)
        throws SQLException {
        try (Connection input = source.openExistingConnection()) {
            input.setAutoCommit(false);
            requireDataset(input, dataset, "previous");
            requireCurrentLayout(input);
            UUID enderChestReset = readDatasetValue(input, ENDER_CHEST_RESET_ROW);
            try (Connection output = destination.openConnection()) {
                if (source.isRemote() && destination.isRemote() && sameDatabase(input, output)) {
                    requireDataset(output, dataset, "configured");
                    requireCurrentLayout(output);
                    return new Transfer(false, enderChestReset);
                }
                plugin.getLogger().info("Transferring Nexus storage from " + source.name() + " to " + destination.name() + ".");
                createDatasetTable(output, destination);
                UUID targetDataset = readDataset(output);
                if (targetDataset != null && !targetDataset.equals(dataset)) {
                    throw new SQLException("The destination belongs to a different Block Nexus database. Use an empty destination.");
                }
                createStorageTables(output, destination);
                if (destination.isRemote()) requireTransactionalTables(output, destination.name(), List.of());

                output.setAutoCommit(false);
                try {
                    if (targetDataset == null && hasStoredRows(output)) {
                        throw new SQLException("The destination contains Block Nexus data from another installation. Use an empty destination.");
                    }
                    for (Table table : TABLES) copyTable(input, output, table, source, targetDataset != null);
                    if (targetDataset == null) insertDataset(output, dataset);
                    if (enderChestReset != null) saveEnderChestReset(output, enderChestReset);
                    output.commit();
                    return new Transfer(true, enderChestReset);
                } catch (SQLException | RuntimeException e) {
                    rollback(output, e);
                    throw e;
                }
            }
        }
    }

    private static void rollback(Connection connection, Exception failure) {
        try {
            connection.rollback();
        } catch (SQLException rollbackFailure) {
            failure.addSuppressed(rollbackFailure);
        }
    }

    private static boolean sameDatabase(Connection input, Connection output) throws SQLException {
        String sourceSchema;
        boolean caseInsensitive;
        try (var statement = input.createStatement();
             var rows = statement.executeQuery("SELECT DATABASE(), @@lower_case_table_names")) {
            rows.next();
            sourceSchema = rows.getString(1);
            caseInsensitive = rows.getInt(2) != 0;
        }
        String targetSchema;
        try (var statement = output.createStatement();
             var rows = statement.executeQuery("SELECT DATABASE()")) {
            rows.next();
            targetSchema = rows.getString(1);
        }
        if (!(caseInsensitive ? sourceSchema.equalsIgnoreCase(targetSchema) : sourceSchema.equals(targetSchema))) {
            return false;
        }

        // A server-wide lock identifies the same database server even when the JDBC hosts are aliases.
        // Closing input releases it. It must be checked before creating or replacing destination tables.
        String lock = "blocknexus-" + UUID.randomUUID();
        try (var query = input.prepareStatement("SELECT GET_LOCK(?, 0)")) {
            query.setString(1, lock);
            try (var rows = query.executeQuery()) {
                if (!rows.next() || rows.getInt(1) != 1) {
                    throw new SQLException("Could not identify the previous Nexus database server.");
                }
            }
        }
        try (var query = output.prepareStatement("SELECT IS_USED_LOCK(?)")) {
            query.setString(1, lock);
            try (var rows = query.executeQuery()) {
                return rows.next() && rows.getObject(1) != null;
            }
        }
    }

    private static void createDatasetTable(Connection conn, StorageDatabase database) throws SQLException {
        try (var statement = conn.createStatement()) {
            statement.execute("CREATE TABLE IF NOT EXISTS " + DATASET_TABLE
                + " (id INTEGER NOT NULL PRIMARY KEY, dataset VARCHAR(36) NOT NULL)" + database.tableOptions());
        }
    }

    private static void createStorageTables(Connection conn, StorageDatabase database) throws SQLException {
        StorageManager.ensureSchema(conn, database);
        NexusTrackingManager.ensureSchema(conn, database);
        NetworkedBins.ensureSchema(conn, database);
    }

    private static void requireCurrentLayout(Connection conn) throws SQLException {
        try (var statement = conn.createStatement();
             var ignored = statement.executeQuery("SELECT world_group FROM nexus_storage WHERE 1=0")) {
            // Validate the recorded database before initializing storage managers.
        } catch (SQLException e) {
            throw new SQLException("The recorded database uses a different Block Nexus schema. Update the database layout before starting this build.", e);
        }
    }

    private static UUID readDataset(Connection conn) throws SQLException {
        return readDatasetValue(conn, DATASET_ROW);
    }

    private static UUID readDatasetValue(Connection conn, int id) throws SQLException {
        try (var statement = conn.prepareStatement("SELECT dataset FROM " + DATASET_TABLE + " WHERE id=?")) {
            statement.setInt(1, id);
            try (var rows = statement.executeQuery()) {
                return rows.next() ? UUID.fromString(rows.getString(1)) : null;
            }
        }
    }

    private static void requireDataset(Connection conn, UUID expected, String role) throws SQLException {
        if (!expected.equals(readDataset(conn))) {
            throw new SQLException("The " + role + " database does not match " + STATE_FILE + ". Check its storage settings.");
        }
    }

    private static void insertDataset(Connection conn, UUID dataset) throws SQLException {
        insertDatasetValue(conn, DATASET_ROW, dataset);
    }

    private static void insertDatasetValue(Connection conn, int id, UUID value) throws SQLException {
        try (var statement = conn.prepareStatement("INSERT INTO " + DATASET_TABLE + " (id, dataset) VALUES (?, ?)")) {
            statement.setInt(1, id);
            statement.setString(2, value.toString());
            statement.executeUpdate();
        }
    }

    private static void saveEnderChestReset(Connection conn, UUID reset) throws SQLException {
        UUID previous = readDatasetValue(conn, ENDER_CHEST_RESET_ROW);
        if (reset.equals(previous)) return;
        if (previous == null) {
            insertDatasetValue(conn, ENDER_CHEST_RESET_ROW, reset);
            return;
        }
        try (var statement = conn.prepareStatement("UPDATE " + DATASET_TABLE + " SET dataset=? WHERE id=?")) {
            statement.setString(1, reset.toString());
            statement.setInt(2, ENDER_CHEST_RESET_ROW);
            statement.executeUpdate();
        }
    }

    private static boolean hasStoredRows(Connection conn) throws SQLException {
        try (var statement = conn.createStatement()) {
            for (Table table : TABLES) {
                try (var rows = statement.executeQuery("SELECT 1 FROM " + table.name() + " LIMIT 1")) {
                    if (rows.next()) return true;
                }
            }
            return false;
        }
    }

    private static void requireTransactionalTables(Connection conn, String name, List<String> additionalTables)
        throws SQLException {
        try (var query = conn.prepareStatement(
            "SELECT ENGINE FROM information_schema.TABLES WHERE TABLE_SCHEMA=DATABASE() AND TABLE_NAME=?")) {
            List<String> required = new ArrayList<>();
            required.add(DATASET_TABLE);
            for (Table table : TABLES) required.add(table.name());
            required.addAll(additionalTables);
            for (String table : required) {
                query.setString(1, table);
                try (var rows = query.executeQuery()) {
                    if (!rows.next() || !"InnoDB".equalsIgnoreCase(rows.getString(1))) {
                        throw new SQLException(name + " storage requires an InnoDB table for " + table + ".");
                    }
                }
            }
        }
    }

    private static void copyTable(Connection input, Connection output, Table table, StorageDatabase source, boolean replace)
        throws SQLException {
        if (replace) {
            try (var statement = output.createStatement()) {
                statement.executeUpdate("DELETE FROM " + table.name());
            }
        }
        if ((StorageManager.PLAYER_LIFETIME_TABLE.equals(table.name()) || StorageManager.OVERDRAFT_NOTICE_TABLE.equals(table.name())
            || VoidFilterCustody.RECEIPTS.equals(table.name()))
            && !tableNames(input, source.isRemote()).contains(table.name())) {
            return;
        }
        int columns = table.columns().split(",").length;
        String placeholders = String.join(", ", Collections.nCopies(columns, "?"));
        try (var query = input.createStatement();
             var insert = output.prepareStatement("INSERT INTO " + table.name() + " (" + table.columns() + ") VALUES (" + placeholders + ")")) {
            if (source.isMySql()) {
                query.setFetchSize(Integer.MIN_VALUE);
            } else if (source.isMariaDb()) {
                query.setFetchSize(BATCH_SIZE);
            }
            String sourceColumns = table.columns();
            if ("nexus_trash_filter".equals(table.name()) && !StorageManager.hasColumn(input, table.name(), "item_stack")) {
                sourceColumns = "uuid, slot, material, NULL";
            }
            if ("nexus_admin_audit".equals(table.name())) {
                if (!StorageManager.hasColumn(input, table.name(), "world_group")) {
                    sourceColumns = sourceColumns.replace("world_group", "NULL");
                }
                if (!StorageManager.hasColumn(input, table.name(), "mode")) {
                    sourceColumns = sourceColumns.replace(", mode", ", NULL");
                }
            }
            try (var rows = query.executeQuery("SELECT " + sourceColumns + " FROM " + table.name())) {
                int batch = 0;
                while (rows.next()) {
                    for (int column = 1; column <= columns; column++) insert.setObject(column, rows.getObject(column));
                    insert.addBatch();
                    if (++batch == BATCH_SIZE) {
                        insert.executeBatch();
                        batch = 0;
                    }
                }
                if (batch != 0) insert.executeBatch();
            }
        }
    }
}
