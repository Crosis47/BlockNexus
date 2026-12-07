package com.example.blocknexus;

import com.example.blocknexus.NexusTrackingManager.TrackingMode;
import org.bukkit.Bukkit;
import org.bukkit.Material;
import org.bukkit.configuration.file.YamlConfiguration;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.net.URI;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;
import static org.mockito.Mockito.*;

class WriterConnectionTest {
    @TempDir
    Path folder;

    @ParameterizedTest
    @ValueSource(strings = {"sqlite", "mysql", "mariadb"})
    void drainsMixedWritesAndReconnectsBeforeReadingActiveHistory(String type) throws Exception {
        var plugin = StorageTestFixture.plugin(folder, config(type));
        var database = spy(new StorageDatabase(plugin));
        AtomicInteger opens = new AtomicInteger();
        doAnswer(invocation -> {
            opens.incrementAndGet();
            return invocation.callRealMethod();
        }).when(database).openConnection();
        var storage = new StorageManager(plugin, database, new TransferOutbox(folder.resolve("outbox")));
        var writer = storage.databaseWriter();
        Connection last = null;
        try {
            var tracking = new NexusTrackingManager(plugin, database, writer);
            int before = opens.get();
            UUID owner = UUID.randomUUID();
            verifyMixedQueue(storage, tracking, owner);
            var first = writer.submit(() -> writer.query(connection -> connection)).get(5, TimeUnit.SECONDS);
            assertEquals(before + 1, opens.get(), "storage and tracking share one writer session");

            verifyFailedTransactionRollsBack(storage, owner);
            assertTrue(first.isClosed(), "a failure retired the first JDBC session");
            assertEquals(before + 2, opens.get(), "the next query opened a replacement session");

            if (database.isRemote()) {
                long connectionId = writer.submit(() -> writer.query(connection -> scalar(connection, "SELECT CONNECTION_ID()")))
                    .get(5, TimeUnit.SECONDS);
                try (var client = database.openConnection(); var statement = client.createStatement()) {
                    statement.execute("KILL CONNECTION " + connectionId);
                }
                // Allow the writer's idle check to discover the server-side disconnect before issuing SQL.
                Thread.sleep(1_100);
                assertEquals(288, storage.getTopTotals(TrackingMode.PLAYER, 1).get(5, TimeUnit.SECONDS).getFirst().getValue());
                long reconnected = writer.submit(() -> writer.query(connection -> scalar(connection, "SELECT CONNECTION_ID()")))
                    .get(5, TimeUnit.SECONDS);
                assertNotEquals(connectionId, reconnected);
            } else {
                verifySqliteSettings(database, writer);
            }

            verifyActiveHistory(database, storage);
            last = writer.submit(() -> writer.query(connection -> connection)).get(5, TimeUnit.SECONDS);
        } finally {
            storage.close();
            assertTrue(writer.awaitTermination(10, TimeUnit.SECONDS));
        }
        assertNotNull(last);
        assertTrue(last.isClosed(), "executor termination closes the retained connection");
    }

    private static void verifyMixedQueue(StorageManager storage, NexusTrackingManager tracking, UUID owner) throws Exception {
        var acknowledgements = Collections.synchronizedList(new ArrayList<Integer>());
        var completions = new ArrayList<java.util.concurrent.CompletableFuture<Void>>();
        var bin = new NetworkedBins.Bin("bench", TrackingMode.PLAYER, "STONE");
        try (var bukkit = mockStatic(Bukkit.class)) {
            bukkit.when(Bukkit::isPrimaryThread).thenReturn(true);
            for (int number = 1; number <= 256; number++) {
                storage.setAmount(TrackingMode.PLAYER, "bench", owner, "DIRT", number);
                tracking.setSlotMaterial("bench", owner, number % 9, Material.STONE);
                storage.setUpgradedSlotsExact("bench", owner, number);
                if (number % 8 == 0) {
                    int marker = number;
                    var result = storage.transfer(owner, bin, 1, -1, "ordered writer fixture", accepted -> accepted);
                    assertEquals(1, result.accepted());
                    completions.add(result.committed().thenRun(() -> acknowledgements.add(marker)).toCompletableFuture());
                }
            }
        }
        assertEquals(288, storage.getTopTotals(TrackingMode.PLAYER, 1).get(30, TimeUnit.SECONDS).getFirst().getValue());
        for (var completion : completions) completion.get(5, TimeUnit.SECONDS);
        assertEquals(IntStream.rangeClosed(1, 32).map(number -> number * 8).boxed().toList(), acknowledgements);
    }

    private static void verifyFailedTransactionRollsBack(StorageManager storage, UUID owner) throws Exception {
        var writer = storage.databaseWriter();
        var failed = writer.submit(() -> {
            writer.update(connection -> {
                connection.setAutoCommit(false);
                try (var statement = connection.prepareStatement("UPDATE nexus_storage SET amount=999 WHERE uuid=?")) {
                    statement.setString(1, owner.toString());
                    assertEquals(2, statement.executeUpdate());
                }
                throw new SQLException("injected before commit");
            });
            return null;
        });
        assertInstanceOf(SQLException.class, assertThrows(ExecutionException.class,
            () -> failed.get(5, TimeUnit.SECONDS)).getCause());
        assertEquals(288, storage.getTopTotals(TrackingMode.PLAYER, 1).get(5, TimeUnit.SECONDS).getFirst().getValue());
        assertTrue(writer.submit(() -> writer.query(Connection::getAutoCommit)).get(5, TimeUnit.SECONDS));
    }

    private static void verifySqliteSettings(StorageDatabase database, StorageDatabase.OrderedWriter writer) throws Exception {
        try (var connection = database.openExistingConnection(); var statement = connection.createStatement();
             var mode = statement.executeQuery("PRAGMA journal_mode")) {
            assertTrue(mode.next());
            assertEquals("wal", mode.getString(1));
            assertEquals(5_000, scalar(connection, "PRAGMA busy_timeout"));
            assertEquals(2, scalar(connection, "PRAGMA synchronous"));
        }
        writer.submit(() -> writer.query(connection -> {
            assertEquals(1, scalar(connection, "PRAGMA synchronous"));
            assertEquals(5_000, scalar(connection, "PRAGMA busy_timeout"));
            TransferPersistence.configureSqliteTransaction(connection);
            assertEquals(2, scalar(connection, "PRAGMA synchronous"));
            connection.setAutoCommit(false);
            connection.commit();
            return null;
        })).get(5, TimeUnit.SECONDS);
        assertEquals(1, writer.submit(() -> writer.query(connection -> scalar(connection, "PRAGMA synchronous")))
            .get(5, TimeUnit.SECONDS));
    }

    private static void verifyActiveHistory(StorageDatabase database, StorageManager storage) throws Exception {
        UUID active = UUID.randomUUID(), closed = UUID.randomUUID(), singleton = UUID.randomUUID();
        UUID first = UUID.randomUUID(), second = UUID.randomUUID();
        UUID former = UUID.randomUUID(), left = UUID.randomUUID(), only = UUID.randomUUID();
        try (var connection = database.openConnection()) {
            NetworkedBins.ensureSchema(connection, database);
            try (var statement = connection.prepareStatement("""
                INSERT INTO nexus_network_members
                  (network_id, player_uuid, world_group, mode, material, active, deposited, withdrawn)
                VALUES (?,?,'history','PLAYER','STONE',?,7,3)
                """)) {
                member(statement, active, first, true);
                member(statement, active, second, true);
                member(statement, active, former, false);
                member(statement, closed, left, false);
                member(statement, singleton, only, true);
                statement.executeBatch();
            }
        }

        var reloaded = new NetworkedBins(storage, database);
        var bin = new NetworkedBins.Bin("history", TrackingMode.PLAYER, "STONE");
        assertEquals(java.util.Set.of(first, second), java.util.Set.copyOf(reloaded.members(first, bin)));
        assertEquals(new NetworkedBins.Activity(7, 3), reloaded.activity(first, bin));
        assertFalse(reloaded.linked(former, bin));
        assertFalse(reloaded.linked(only, bin));
        try (var connection = database.openConnection(); var statement = connection.createStatement();
             var rows = statement.executeQuery(NetworkedBins.ACTIVE_HISTORY_SQL)) {
            var players = new java.util.HashSet<UUID>();
            while (rows.next()) players.add(UUID.fromString(rows.getString("player_uuid")));
            assertEquals(java.util.Set.of(first, second, former), players);
        }
    }

    private static void member(java.sql.PreparedStatement statement, UUID network, UUID player, boolean active) throws SQLException {
        statement.setString(1, network.toString());
        statement.setString(2, player.toString());
        statement.setInt(3, active ? 1 : 0);
        statement.addBatch();
    }

    private static long scalar(Connection connection, String sql) throws SQLException {
        return StorageTestFixture.scalar(connection, sql);
    }

    private static YamlConfiguration config(String type) {
        var config = new YamlConfiguration();
        config.set("storage.type", type);
        if (type.equals("sqlite")) return config;

        String property = "blocknexus.test.writer." + type + ".";
        String url = System.getProperty(property + "url");
        assumeTrue(url != null, "Set a dedicated disposable database URL for the " + type + " writer fixture");
        assertTrue(url.startsWith("jdbc:" + type + "://"));
        var endpoint = URI.create(url.substring(5));
        assertNull(endpoint.getUserInfo());
        assertNull(endpoint.getRawQuery());
        assertNotNull(endpoint.getHost());
        assertTrue(endpoint.getPath().matches("/[A-Za-z0-9_-]{1,64}"));
        String setting = "storage." + type + ".";
        config.set(setting + "host", endpoint.getHost());
        config.set(setting + "port", endpoint.getPort() < 0 ? 3306 : endpoint.getPort());
        config.set(setting + "database", endpoint.getPath().substring(1));
        config.set(setting + "username", System.getProperty(property + "user", "root"));
        config.set(setting + "password", System.getProperty(property + "password", ""));
        config.set(setting + "ssl-mode", System.getProperty(property + "ssl-mode", type.equals("mysql") ? "REQUIRED" : "trust"));
        return config;
    }
}
