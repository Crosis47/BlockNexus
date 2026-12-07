package com.example.blocknexus;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.logging.Logger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class DurableTransfersTest {
    private static final NetworkedBins.Bin BIN = new NetworkedBins.Bin("builders",
        NexusTrackingManager.TrackingMode.PLAYER, "STONE");
    private static final Logger LOGGER = Logger.getLogger(DurableTransfers.class.getName());

    @TempDir
    Path temporary;

    @Test
    void failedSqlAndPluginShutdownRecoverOnlyTheAcceptedQuantityInOrder() throws Exception {
        var outbox = new TransferOutbox(temporary.resolve("outbox"));
        var contents = new AtomicInteger(7);
        var attempt = new CountDownLatch(1);
        var writer = Executors.newSingleThreadExecutor();
        var accepted = new AtomicInteger();
        var transfers = new DurableTransfers(outbox, writer, transfer -> {
            attempt.countDown();
            throw new SQLException("Injected failure");
        }, LOGGER);
        UUID player = UUID.randomUUID();
        try {
            var deposit = transfers.apply(outbox.entry(player, BIN, null, 10, 10, 0, "test deposit"), requested -> {
                int moved = Math.min(requested, contents.get());
                contents.addAndGet(-moved);
                return moved;
            }, entry -> accepted.set(entry.balance()));
            assertEquals(7, deposit.accepted());
            assertEquals(DurableTransfers.Status.RECOVERABLE_PENDING, deposit.status());
            assertEquals(7, accepted.get());
            assertEquals(0, contents.get());

            var withdrawal = transfers.apply(outbox.entry(player, BIN, null, 5, -2, -1, "test withdrawal"), requested -> {
                contents.addAndGet(requested);
                return requested;
            }, entry -> accepted.set(entry.balance()));
            assertEquals(2, withdrawal.accepted());
            assertEquals(5, accepted.get());
            assertTrue(attempt.await(2, TimeUnit.SECONDS));
            assertFalse(deposit.committed().toCompletableFuture().isDone());
        } finally {
            writer.shutdownNow();
            assertTrue(writer.awaitTermination(3, TimeUnit.SECONDS));
        }

        String database = setupDatabase();
        DurableTransfers.recover(new TransferOutbox(temporary.resolve("outbox")), entry -> commit(database, entry));
        try (Connection connection = DriverManager.getConnection(database)) {
            assertEquals(5, number(connection, "SELECT amount FROM nexus_storage"));
            assertEquals(7, number(connection, "SELECT amount FROM nexus_lifetime_player_totals"));
            assertEquals(1, number(connection, "SELECT count(*) FROM nexus_tracked_items WHERE slot=0 AND material='STONE'"));
        }
        assertEquals(2, contents.get());
        assertTrue(outbox.ready().isEmpty());
    }

    @Test
    void rolledBackNetworkTransferRetriesAndAmbiguousCommitReplayIsIdempotent() throws Exception {
        String database = setupDatabase();
        var outbox = new TransferOutbox(temporary.resolve("outbox"));
        UUID player = UUID.randomUUID();
        UUID network = UUID.randomUUID();
        var deposit = outbox.entry(player, BIN, network, 15, 15, 1, "test deposit");
        outbox.prepare(deposit);
        outbox.seal(deposit);

        assertThrows(SQLException.class, () -> commit(database, deposit));
        try (Connection connection = DriverManager.getConnection(database)) {
            assertEquals(0, number(connection, "SELECT count(*) FROM nexus_storage"));
            assertEquals(0, number(connection, "SELECT count(*) FROM nexus_tracked_items"));
            assertEquals(0, number(connection, "SELECT count(*) FROM nexus_transfer_cursors"));
            try (var insert = connection.prepareStatement(
                "INSERT INTO nexus_network_members VALUES (?,?,1,0,0)")) {
                insert.setString(1, network.toString());
                insert.setString(2, player.toString());
                insert.executeUpdate();
            }
        }
        // Simulate a commit reaching the database before the caller can acknowledge the local record.
        commit(database, deposit);
        DurableTransfers.recover(outbox, entry -> commit(database, entry));
        var withdrawal = outbox.entry(player, BIN, network, 7, -8, -1, "test withdrawal");
        commit(database, withdrawal);
        commit(database, deposit);
        commit(database, withdrawal);
        try (Connection connection = DriverManager.getConnection(database)) {
            assertEquals(7, number(connection, "SELECT amount FROM nexus_storage"));
            assertEquals(15, number(connection, "SELECT amount FROM nexus_lifetime_player_totals"));
            assertEquals(15, number(connection, "SELECT deposited FROM nexus_network_members"));
            assertEquals(8, number(connection, "SELECT withdrawn FROM nexus_network_members"));
            assertEquals(1, number(connection, "SELECT count(*) FROM nexus_tracked_items WHERE slot=1"));
        }
        assertTrue(outbox.ready().isEmpty());
    }

    @Test
    void writerRetriesWithoutApplyingThePhysicalEffectAgain() throws Exception {
        String database = setupDatabase();
        var outbox = new TransferOutbox(temporary.resolve("outbox"));
        AtomicInteger effects = new AtomicInteger();
        AtomicInteger attempts = new AtomicInteger();
        try (var writer = Executors.newSingleThreadExecutor()) {
            var transfers = new DurableTransfers(outbox, writer, entry -> {
                commit(database, entry);
                if (attempts.incrementAndGet() == 1) throw new SQLException("Lost commit response");
            }, LOGGER);
            var result = transfers.apply(outbox.entry(UUID.randomUUID(), BIN, null, 4, 4, -1, "test pickup"),
                amount -> {
                    effects.incrementAndGet();
                    return amount;
                }, entry -> {});
            result.committed().toCompletableFuture().get(5, TimeUnit.SECONDS);
            assertEquals(2, attempts.get());
            assertEquals(1, effects.get());
            try (Connection connection = DriverManager.getConnection(database)) {
                assertEquals(4, number(connection, "SELECT amount FROM nexus_storage"));
                assertEquals(4, number(connection, "SELECT amount FROM nexus_lifetime_player_totals"));
            }
        }
    }

    @Test
    void unconfirmedPhysicalEffectStopsAutomaticRecovery() throws Exception {
        var outbox = new TransferOutbox(temporary.resolve("outbox"));
        outbox.prepare(outbox.entry(UUID.randomUUID(), BIN, null, 3, 3, -1, "test cursor"));
        var ready = outbox.entry(UUID.randomUUID(), BIN, null, 1, 1, -1, "test pickup");
        outbox.prepare(ready);
        outbox.seal(ready);
        AtomicBoolean called = new AtomicBoolean();
        assertThrows(IOException.class, () -> DurableTransfers.recover(outbox, entry -> called.set(true)));
        assertFalse(called.get());
        try (var recovery = new TransferOutbox(temporary.resolve("outbox"))) {
            recovery.acquire();
            var intent = recovery.unconfirmed().getFirst();
            recovery.resolve(intent.getFileName().toString(), 2);
            assertTrue(recovery.unconfirmed().isEmpty());
        }
        String database = setupDatabase();
        DurableTransfers.recover(outbox, entry -> commit(database, entry));
        try (Connection connection = DriverManager.getConnection(database)) {
            assertEquals(3, number(connection, "SELECT SUM(amount) FROM nexus_storage"));
        }
    }

    @Test
    void observedNativeUseKeepsItsPlaceInTheWriterAndUnusedReservationsRelease() throws Exception {
        String database = setupDatabase();
        var outbox = new TransferOutbox(temporary.resolve("outbox"));
        UUID player = UUID.randomUUID();
        try (var writer = Executors.newSingleThreadExecutor()) {
            var transfers = new DurableTransfers(outbox, writer, entry -> commit(database, entry), LOGGER);
            var unused = transfers.observe(outbox.entry(player, BIN, null, 8, -1, -1, "cancelled use"));
            var nativeUse = transfers.observe(outbox.entry(player, BIN, null, 8, -1, -1, "native use"));
            var later = transfers.apply(outbox.entry(player, BIN, null, 12, 4, -1, "pickup"), amount -> amount, entry -> {});
            assertFalse(later.committed().toCompletableFuture().isDone());
            assertEquals(DurableTransfers.Status.UNCHANGED, transfers.finish(unused, 0, entry -> {}).status());
            assertFalse(later.committed().toCompletableFuture().isDone());
            assertEquals(1, transfers.finish(nativeUse, 1, entry -> {}).accepted());
            later.committed().toCompletableFuture().get(3, TimeUnit.SECONDS);
            try (Connection connection = DriverManager.getConnection(database)) {
                assertEquals(12, number(connection, "SELECT amount FROM nexus_storage"));
                assertEquals(4, number(connection, "SELECT amount FROM nexus_lifetime_player_totals"));
            }
        }
        assertTrue(outbox.ready().isEmpty());
    }

    @Test
    void failedLocalPrepareLeavesThePhysicalItemsUntouched() throws Exception {
        Path directory = temporary.resolve("outbox");
        var outbox = new TransferOutbox(directory);
        Files.delete(directory);
        Files.createFile(directory);
        var transfers = new DurableTransfers(outbox, Runnable::run, entry -> {}, LOGGER);
        AtomicBoolean called = new AtomicBoolean();
        var audit = new TransferOutbox.AdminAudit(new StorageManager.AdminActor(UUID.randomUUID(), "Operator"), 42);
        var result = transfers.apply(outbox.entry(UUID.randomUUID(), BIN, null, 5, 5, -1, "admin offer", audit),
            amount -> {
                called.set(true);
                return amount;
            }, entry -> called.set(true));
        assertTrue(result.unavailableNow());
        assertFalse(called.get());
    }

    @Test
    void adminAuditFailureRollsBackTheAcceptedBalanceAndReplaysTheAuditOnce() throws Exception {
        String database = setupDatabase();
        var outbox = new TransferOutbox(temporary.resolve("outbox"));
        UUID target = UUID.randomUUID();
        UUID actor = UUID.randomUUID();
        var audit = new TransferOutbox.AdminAudit(new StorageManager.AdminActor(actor, "Operator"), 42);
        var plan = outbox.entry(target, BIN, null, 7, 7, 0, "admin offer", audit);
        var offered = plan.withEffect(3);
        outbox.prepare(plan);
        outbox.seal(offered);

        try (var connection = DriverManager.getConnection(database); var sql = connection.createStatement()) {
            sql.execute("""
                CREATE TRIGGER fail_transfer_audit BEFORE INSERT ON nexus_admin_audit
                WHEN NEW.action='GUI_OFFER' BEGIN SELECT RAISE(ABORT, 'injected audit failure'); END
                """);
            assertThrows(SQLException.class, () -> commit(database, offered));
            assertEquals(0, number(connection, "SELECT COUNT(*) FROM nexus_storage"));
            assertEquals(0, number(connection, "SELECT COUNT(*) FROM nexus_tracked_items"));
            assertEquals(0, number(connection, "SELECT COUNT(*) FROM nexus_admin_audit"));
            assertEquals(0, number(connection, "SELECT COUNT(*) FROM nexus_transfer_cursors"));
            sql.execute("DROP TRIGGER fail_transfer_audit");
        }

        DurableTransfers.recover(outbox, entry -> commit(database, entry));
        commit(database, offered);
        var withdrawn = outbox.entry(target, BIN, null, 0, -3, -1, "admin withdrawal", audit).withEffect(2);
        commit(database, withdrawn);
        commit(database, withdrawn);
        var empty = outbox.entry(target, BIN, null, 2, 1, -1, "admin offer", audit).withEffect(0);
        commit(database, empty);
        var boundWithoutOffer = outbox.entry(target, BIN, null, 1, 0, 1, "admin offer", audit);
        commit(database, boundWithoutOffer);
        try (var connection = DriverManager.getConnection(database)) {
            assertEquals(1, number(connection, "SELECT amount FROM nexus_storage"));
            assertEquals(2, number(connection, "SELECT COUNT(*) FROM nexus_tracked_items"));
            assertEquals(0, number(connection, "SELECT COUNT(*) FROM nexus_lifetime_player_totals"));
            assertEquals(4, number(connection, "SELECT COUNT(*) FROM nexus_admin_audit"));
            assertEquals(3, number(connection, "SELECT delta FROM nexus_admin_audit WHERE action='GUI_OFFER'"));
            assertEquals(-2, number(connection, "SELECT delta FROM nexus_admin_audit WHERE action='GUI_WITHDRAW'"));
            assertEquals(4, number(connection, "SELECT COUNT(*) FROM nexus_admin_audit WHERE ts=42 AND actor_uuid='" + actor
                + "' AND target_uuid='" + target + "' AND world_group='builders' AND mode='player' AND material='STONE'"));
        }
    }

    @Test
    void confirmedCraftReplaysCapacityOnceAndLeavesAnUnconfirmedCraftForReconciliation() throws Exception {
        String database = setupDatabase();
        var outbox = new TransferOutbox(temporary.resolve("outbox"));
        UUID player = UUID.randomUUID();
        var attempt = outbox.craftUpgrade(player, "builders", 5, "first");
        var cancelled = outbox.craftUpgrade(player, "other", 4, "second");
        outbox.prepare(attempt);
        outbox.prepare(cancelled);
        outbox.seal(attempt.withEffect(1));
        assertThrows(IOException.class, () -> DurableTransfers.recover(outbox, entry -> commit(database, entry)));
        outbox.resolve(outbox.unconfirmed().getFirst().getFileName().toString(), 0);

        // A committed upgrade may be replayed if the server stopped before acknowledging it.
        commit(database, attempt);
        DurableTransfers.recover(outbox, entry -> commit(database, entry));
        var later = outbox.craftUpgrade(player, "builders", 6, "later");
        commit(database, later);
        commit(database, attempt);
        commit(database, outbox.craftUpgrade(player, "other", 4, "cancelled-noop").withEffect(0));

        try (var connection = DriverManager.getConnection(database)) {
            assertEquals(6, number(connection, "SELECT slots FROM nexus_upgrades WHERE world_group='builders'"));
            assertEquals(1, number(connection, "SELECT count(*) FROM nexus_upgrades"));
            assertEquals(0, number(connection, "SELECT count(*) FROM nexus_storage"));
            assertEquals(0, number(connection, "SELECT count(*) FROM nexus_lifetime_player_totals"));
        }
        assertTrue(outbox.ready().isEmpty());
    }

    private String setupDatabase() throws SQLException {
        String database = "jdbc:sqlite:" + temporary.resolve("test.db");
        try (Connection connection = DriverManager.getConnection(database); var sql = connection.createStatement()) {
            sql.execute("CREATE TABLE nexus_storage (uuid TEXT, mode TEXT, world_group TEXT, material TEXT, amount INT,"
                + " PRIMARY KEY(uuid,mode,world_group,material))");
            sql.execute("CREATE TABLE nexus_tracked_items (uuid TEXT, world_group TEXT, slot INT, material TEXT,"
                + " PRIMARY KEY(uuid,world_group,slot))");
            sql.execute("CREATE TABLE nexus_lifetime_player_totals (uuid TEXT PRIMARY KEY, amount BIGINT)");
            sql.execute("CREATE TABLE nexus_network_members (network_id TEXT, player_uuid TEXT, active INT, deposited BIGINT,"
                + " withdrawn BIGINT, PRIMARY KEY(network_id,player_uuid))");
            sql.execute("CREATE TABLE nexus_admin_audit (ts BIGINT, actor_uuid TEXT, actor_name TEXT, target_uuid TEXT,"
                + " action TEXT, material TEXT, delta INTEGER, world_group TEXT, mode TEXT)");
            sql.execute("CREATE TABLE nexus_upgrades (uuid TEXT, world_group TEXT, slots INT, PRIMARY KEY(uuid,world_group))");
            TransferPersistence.ensureSchema(connection, "");
        }
        return database;
    }

    private static void commit(String database, TransferOutbox.Entry entry) throws SQLException {
        try (Connection connection = DriverManager.getConnection(database)) {
            TransferPersistence.commit(connection, "sqlite", entry);
        }
    }

    private static long number(Connection connection, String query) throws SQLException {
        try (var sql = connection.createStatement(); var rows = sql.executeQuery(query)) {
            assertTrue(rows.next());
            return rows.getLong(1);
        }
    }
}
