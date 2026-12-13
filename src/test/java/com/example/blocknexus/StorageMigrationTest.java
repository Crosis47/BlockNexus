package com.example.blocknexus;

import org.bukkit.configuration.file.YamlConfiguration;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.SQLException;
import java.util.UUID;

import static com.example.blocknexus.StorageTestFixture.STONE;
import static com.example.blocknexus.StorageTestFixture.scalar;
import static com.example.blocknexus.StorageTestFixture.seal;
import static org.junit.jupiter.api.Assertions.*;

class StorageMigrationTest {
    @TempDir
    Path folder;

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void emptyRecordedDatabaseGetsFreshTablesAndStableResetId(boolean scheduled) throws Exception {
        var plugin = StorageTestFixture.plugin(folder, new YamlConfiguration());
        var database = new StorageDatabase(plugin);
        var outbox = new TransferOutbox(folder.resolve("transfers"));
        StorageMigration.prepare(plugin, database, outbox);
        var state = folder.resolve("storage-state.yml").toFile();
        String original = YamlConfiguration.loadConfiguration(state).getString("dataset");
        if (scheduled) assertTrue(StorageMigration.scheduleReset(plugin, database, true));
        String pending = YamlConfiguration.loadConfiguration(state).getString("pending-reset");
        try (var connection = database.openConnection(); var sql = connection.createStatement()) {
            var tables = new java.util.ArrayList<String>();
            try (var rows = sql.executeQuery("SELECT name FROM sqlite_master WHERE type='table' AND name NOT LIKE 'sqlite_%'")) {
                while (rows.next()) tables.add(rows.getString(1));
            }
            for (String table : tables) sql.execute("DROP TABLE " + table);
        }

        UUID reset = StorageMigration.prepare(plugin, database, outbox);
        assertNotNull(reset);
        assertNotEquals(original, reset.toString());
        if (scheduled) assertEquals(pending, reset.toString());
        assertEquals(reset.toString(), YamlConfiguration.loadConfiguration(state).getString("dataset"));
        assertEquals(reset, StorageMigration.prepare(plugin, database, outbox));
        try (var connection = database.openConnection()) {
            for (String table : java.util.List.of("nexus_storage", "nexus_network_members", "nexus_tracked_items")) {
                assertEquals(0, scalar(connection, "SELECT COUNT(*) FROM " + table));
            }
        }
    }

    @Test
    void missingDatasetTableAloneDoesNotAuthorizeReinitialization() throws Exception {
        var plugin = StorageTestFixture.plugin(folder, new YamlConfiguration());
        var database = new StorageDatabase(plugin);
        var outbox = new TransferOutbox(folder.resolve("transfers"));
        StorageMigration.prepare(plugin, database, outbox);
        var state = folder.resolve("storage-state.yml");
        byte[] original = Files.readAllBytes(state);
        try (var connection = database.openConnection(); var sql = connection.createStatement()) {
            sql.execute("DROP TABLE blocknexus_dataset");
        }
        assertThrows(SQLException.class, () -> StorageMigration.prepare(plugin, database, outbox));
        assertArrayEquals(original, Files.readAllBytes(state));
    }

    @Test
    void resetReconcilesFilterCustodyBeforeClearingReceipts() throws Exception {
        var plugin = StorageTestFixture.plugin(folder, new YamlConfiguration());
        var database = new StorageDatabase(plugin);
        Path outboxPath = folder.resolve("transfers");
        var outbox = new TransferOutbox(outboxPath);
        StorageMigration.prepare(plugin, database, outbox);

        var custody = outbox.filterCustody();
        var cleared = filterEdit(false, VoidFilterCustody.State.COMMITTING);
        var offered = filterEdit(true, VoidFilterCustody.State.COMMITTING);
        var interrupted = filterEdit(true, VoidFilterCustody.State.RESERVED);
        var rolledBack = filterEdit(true, VoidFilterCustody.State.COMMITTING);
        var ambiguous = filterEdit(false, VoidFilterCustody.State.DELIVERING);
        for (var entry : java.util.List.of(cleared, offered, interrupted, rolledBack, ambiguous)) custody.save(entry);
        try (var connection = database.openConnection()) {
            VoidFilterCustody.recordCommit(connection, database, cleared);
            VoidFilterCustody.recordCommit(connection, database, offered);
        }

        assertTrue(StorageMigration.scheduleReset(plugin, database, true));
        var restarted = new TransferOutbox(outboxPath);
        assertNotNull(StorageMigration.prepare(plugin, database, restarted));
        var recovered = restarted.filterCustody();
        for (var entry : java.util.List.of(cleared, interrupted, rolledBack)) {
            assertEquals(java.util.List.of(entry.withState(VoidFilterCustody.State.RETURN)), recovered.returns(entry.player()));
        }
        assertNull(recovered.entry(offered.id()));
        assertEquals(ambiguous, recovered.entry(ambiguous.id()));
        assertTrue(recovered.returns(ambiguous.player()).isEmpty());
        recovered.resolve(ambiguous.id() + ".filter", 1);
        assertEquals(1, recovered.returns(ambiguous.player()).getFirst().amount());
        assertEquals(ambiguous.serialized(), recovered.returns(ambiguous.player()).getFirst().serialized());
        try (var connection = database.openConnection()) {
            assertEquals(0, scalar(connection, "SELECT COUNT(*) FROM " + VoidFilterCustody.RECEIPTS));
        }
    }

    private static VoidFilterCustody.Entry filterEdit(boolean offer, VoidFilterCustody.State state) {
        return new VoidFilterCustody.Entry(UUID.randomUUID(), UUID.randomUUID(), offer, "STONE",
            "test sample payload", offer ? 1 : 2, state);
    }

    @Test
    void restartRecoversCommittedAndPendingEntriesOnceAndRetainsTheDataset() throws Exception {
        var config = new YamlConfiguration();
        var firstPlugin = StorageTestFixture.plugin(folder, config);
        var firstDatabase = new StorageDatabase(firstPlugin);
        Path outboxPath = folder.resolve("transfers");
        Path state = folder.resolve("storage-state.yml");
        var firstOutbox = new TransferOutbox(outboxPath);
        assertNull(StorageMigration.prepare(firstPlugin, firstDatabase, firstOutbox));
        String originalState = Files.readString(state);

        UUID player = UUID.randomUUID();
        var deposit = firstOutbox.entry(player, STONE, null, 19, 19, 1, "commit before acknowledgement");
        seal(firstOutbox, deposit);
        try (var connection = firstDatabase.openConnection()) {
            TransferPersistence.commit(connection, firstDatabase.type(), deposit);
        }
        seal(firstOutbox, firstOutbox.entry(player, STONE, null, 14, -5, -1, "pending withdrawal"));

        var restartedPlugin = StorageTestFixture.plugin(folder, config);
        var restartedDatabase = new StorageDatabase(restartedPlugin);
        var restartedOutbox = new TransferOutbox(outboxPath);
        assertNull(StorageMigration.prepare(restartedPlugin, restartedDatabase, restartedOutbox));
        assertTrue(restartedOutbox.ready().isEmpty());
        assertNull(StorageMigration.prepare(restartedPlugin, restartedDatabase, new TransferOutbox(outboxPath)));
        assertEquals(originalState, Files.readString(state));
        try (var connection = restartedDatabase.openConnection()) {
            assertEquals(14, scalar(connection, "SELECT amount FROM nexus_storage"));
            assertEquals(19, scalar(connection, "SELECT amount FROM nexus_lifetime_player_totals"));
            assertEquals(1, scalar(connection, "SELECT COUNT(*) FROM nexus_tracked_items WHERE slot=1"));
            assertEquals(1, scalar(connection, "SELECT COUNT(*) FROM nexus_transfer_cursors"));
        }
    }

    @Test
    void wrongSqliteEndpointLeavesPendingTransferAndActiveStateForRetry() throws Exception {
        var config = new YamlConfiguration();
        var plugin = StorageTestFixture.plugin(folder, config);
        var source = new StorageDatabase(plugin);
        var outbox = new TransferOutbox(folder.resolve("transfers"));
        StorageMigration.prepare(plugin, source, outbox);
        Path state = folder.resolve("storage-state.yml");
        String originalState = Files.readString(state);
        seal(outbox, outbox.entry(UUID.randomUUID(), STONE, null, 6, 6, -1, "pending deposit"));

        config.set("storage.sqlite.file", "incorrect.db");
        var incorrect = new StorageDatabase(plugin);
        assertThrows(java.io.IOException.class, () -> StorageMigration.prepare(plugin, incorrect, outbox));
        assertEquals(originalState, Files.readString(state));
        assertEquals(1, outbox.ready().size());
        assertFalse(Files.exists(folder.resolve("incorrect.db")));

        config.set("storage.sqlite.file", "storage.db");
        StorageMigration.prepare(plugin, new StorageDatabase(plugin), outbox);
        assertTrue(outbox.ready().isEmpty());
        try (var connection = source.openConnection()) {
            assertEquals(6, scalar(connection, "SELECT amount FROM nexus_storage"));
        }
    }

    @Test
    void mismatchedDatasetStopsRestartBeforeReplayingTheOutbox() throws Exception {
        var config = new YamlConfiguration();
        var plugin = StorageTestFixture.plugin(folder, config);
        var database = new StorageDatabase(plugin);
        var outbox = new TransferOutbox(folder.resolve("transfers"));
        StorageMigration.prepare(plugin, database, outbox);
        seal(outbox, outbox.entry(UUID.randomUUID(), STONE, null, 6, 6, -1, "pending deposit"));

        try (var connection = database.openConnection(); var statement = connection.createStatement()) {
            statement.executeUpdate("UPDATE blocknexus_dataset SET dataset='" + UUID.randomUUID() + "' WHERE id=1");
        }
        SQLException error = assertThrows(SQLException.class, () -> StorageMigration.prepare(plugin, database, outbox));
        assertTrue(error.getMessage().contains("does not match storage-state.yml"), error.getMessage());
        assertEquals(1, outbox.ready().size());
        try (var connection = database.openConnection()) {
            assertEquals(0, scalar(connection, "SELECT COUNT(*) FROM nexus_storage"));
        }
    }
}
