package com.example.blocknexus;

import com.example.blocknexus.NexusTrackingManager.TrackingMode;
import org.bukkit.Bukkit;
import org.bukkit.configuration.file.YamlConfiguration;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.Duration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Supplier;
import java.util.stream.Collectors;

import static com.example.blocknexus.StorageTestFixture.STONE;
import static com.example.blocknexus.StorageTestFixture.leave;
import static com.example.blocknexus.StorageTestFixture.link;
import static com.example.blocknexus.StorageTestFixture.scalar;
import static org.junit.jupiter.api.Assertions.*;
import static com.example.blocknexus.NetworkedBins.Status.*;
import static org.mockito.AdditionalAnswers.delegatesTo;
import static org.mockito.Mockito.*;

class NetworkedBinsTest {
    @Test
    void memberAdjustmentsReconcileCurrentBalanceWithNetworkHistory() {
        var history = new NetworkedBins.Activity(1297, 760);
        assertEquals("+395", new NetworkedBinsGUI.MemberBalance(history, 932).adjustments());
        assertEquals("0", new NetworkedBinsGUI.MemberBalance(history, 537).adjustments());
        assertEquals("-541", new NetworkedBinsGUI.MemberBalance(history, -4).adjustments());
    }

    @TempDir
    Path folder;

    private StorageDatabase database;
    private StorageManager storage;
    private final LinkedBlockingQueue<Runnable> mainTasks = new LinkedBlockingQueue<>();
    private final Executor main = mainTasks::add;
    private static final NexusTrackingManager.NetworkBinding EMPTY_NODE =
        new NexusTrackingManager.NetworkBinding(0, Map.of());

    @BeforeEach
    void open() throws Exception {
        var plugin = StorageTestFixture.plugin(folder, new YamlConfiguration());
        database = spy(new StorageDatabase(plugin));
        storage = new StorageManager(plugin, database, new TransferOutbox(folder.resolve("transfers")));
        new NexusTrackingManager(plugin, database, storage.databaseWriter());
    }

    @AfterEach
    void close() throws InterruptedException {
        if (storage == null) return;
        storage.close();
        assertTrue(storage.databaseWriter().awaitTermination(5, TimeUnit.SECONDS));
    }

    @Test
    void mergeOverdraftDepartureAndDissolutionConserveSharedStock() throws Exception {
        UUID builder = UUID.randomUUID();
        UUID mason = UUID.randomUUID();
        UUID miner = UUID.randomUUID();
        UUID helper = UUID.randomUUID();
        storage.setAmount(STONE.mode(), STONE.worldGroup(), mason, STONE.material(), 11);
        storage.setAmount(STONE.mode(), STONE.worldGroup(), miner, STONE.material(), 29);
        var bins = storage.networkedBins();
        link(bins, builder, mason);
        link(bins, miner, helper);
        link(bins, builder, miner);

        assertEquals(Set.of(builder, mason, miner, helper), Set.copyOf(bins.members(builder, STONE)));
        assertEquals(40, bins.total(builder, STONE));
        try (var bukkit = mockStatic(Bukkit.class)) {
            bukkit.when(Bukkit::isPrimaryThread).thenReturn(true);
            var withdrawal = storage.transfer(builder, STONE, -13, -1, "shared withdrawal", amount -> amount);
            assertEquals(13, withdrawal.accepted());
            withdrawal.committed().toCompletableFuture().get(5, TimeUnit.SECONDS);
        }
        assertEquals(-13, bins.own(builder, STONE));
        assertEquals(27, bins.available(helper, STONE));

        var departure = leave(bins, builder, STONE);
        assertNotNull(departure);
        assertEquals(13, departure.shortfall());
        var charges = departure.notices().stream().collect(Collectors.toMap(
            StorageManager.OverdraftNotice::recipient, StorageManager.OverdraftNotice::amount));
        assertEquals(4, charges.get(mason));
        assertEquals(9, charges.get(miner));
        assertEquals(0, charges.get(helper));
        assertEquals(0, bins.own(builder, STONE));
        assertEquals(7, bins.own(mason, STONE));
        assertEquals(20, bins.own(miner, STONE));
        assertEquals(27, bins.total(miner, STONE));

        assertNotNull(leave(bins, helper, STONE));
        assertNotNull(leave(bins, miner, STONE));
        assertFalse(bins.linked(mason, STONE));
        assertFalse(bins.linked(miner, STONE));
        var reloaded = new NetworkedBins(storage, database);
        assertTrue(reloaded.members(mason, STONE).isEmpty());
        try (var connection = database.openConnection()) {
            assertEquals(27, scalar(connection, "SELECT SUM(amount) FROM nexus_storage"));
            assertEquals(13, scalar(connection, "SELECT SUM(withdrawn) FROM nexus_network_members"));
            assertEquals(0, scalar(connection, "SELECT COUNT(*) FROM nexus_network_members WHERE active=1"));
            assertEquals(3, scalar(connection, "SELECT COUNT(*) FROM nexus_overdraft_notices"));
        }
    }

    @Test
    void scopedMembershipAndStockFollowWritesDepartureAndRejoin() throws Exception {
        var bins = storage.networkedBins();
        UUID owner = UUID.randomUUID();
        UUID peer = UUID.randomUUID();
        var dirt = new NetworkedBins.Bin(STONE.worldGroup(), TrackingMode.PLAYER, "DIRT");
        var quarry = new NetworkedBins.Bin("quarry", TrackingMode.PLAYER, "STONE");
        var server = new NetworkedBins.Bin(STONE.worldGroup(), TrackingMode.SERVER, "STONE");
        for (var bin : List.of(STONE, dirt, quarry, server)) {
            storage.setAmount(bin.mode(), bin.worldGroup(), owner, bin.material(), 24);
            storage.setAmount(bin.mode(), bin.worldGroup(), peer, bin.material(), 12);
            assertTrue(bins.invite(peer, owner, bin));
            assertEquals(COMMITTED, StorageTestFixture.accept(bins, owner, bin).status());
        }
        assertEquals(Set.of("DIRT", "STONE"), bins.materials(owner, STONE));
        assertEquals(Set.of("STONE"), bins.materials(owner, quarry));
        assertEquals(Set.of("STONE"), bins.materials(owner, server));

        storage.setAmount(STONE.mode(), STONE.worldGroup(), owner, "STONE", 0);
        assertEquals(Map.of("DIRT", 24), storage.scopedBalances(STONE.mode(), STONE.worldGroup(), owner));
        storage.setAmount(STONE.mode(), STONE.worldGroup(), peer, "STONE", 20);
        assertEquals(20, bins.total(owner, STONE));
        try (var bukkit = mockStatic(Bukkit.class)) {
            bukkit.when(Bukkit::isPrimaryThread).thenReturn(true);
            var transfer = storage.transfer(owner, STONE, -8, -1, "scoped stock check", amount -> amount);
            assertEquals(8, transfer.accepted());
            transfer.committed().toCompletableFuture().get(5, TimeUnit.SECONDS);
        }
        assertEquals(Map.of("DIRT", 24, "STONE", -8), storage.scopedBalances(STONE.mode(), STONE.worldGroup(), owner));
        assertEquals(Map.of("DIRT", 24), storage.getAllNonZeroAmounts(STONE.mode(), STONE.worldGroup(), owner));
        assertEquals(12, bins.total(owner, STONE));

        assertEquals(8, leave(bins, owner, STONE).shortfall());
        assertEquals(Set.of("DIRT"), bins.materials(owner, STONE));
        assertFalse(bins.linked(peer, STONE));
        assertEquals(12, bins.total(peer, STONE));
        assertEquals(36, bins.total(owner, quarry));
        assertEquals(36, bins.total(owner, server));

        assertTrue(bins.invite(peer, owner, STONE));
        assertEquals(COMMITTED, StorageTestFixture.accept(bins, owner, STONE).status());
        assertEquals(Set.of("DIRT", "STONE"), bins.materials(owner, STONE));
        var reloaded = new NetworkedBins(storage, database);
        assertEquals(Set.of("DIRT", "STONE"), reloaded.materials(owner, STONE));
        assertEquals(12, reloaded.total(owner, STONE));
    }

    @Test
    void mergeCombinesActivityOnceAndRetainsItForReturningMembers() throws Exception {
        UUID sender = UUID.randomUUID();
        UUID recipient = UUID.randomUUID();
        UUID senderBorrower = UUID.randomUUID();
        UUID recipientBorrower = UUID.randomUUID();
        UUID returning = UUID.randomUUID();
        UUID former = UUID.randomUUID();
        var bins = storage.networkedBins();
        link(bins, sender, senderBorrower);
        link(bins, sender, returning);
        try (var bukkit = mockStatic(Bukkit.class)) {
            bukkit.when(Bukkit::isPrimaryThread).thenReturn(true);
            transfer(sender, 30);
            transfer(senderBorrower, -7);
            transfer(returning, 8);
            transfer(returning, -3);
            leave(bins, returning, STONE);

            link(bins, recipient, recipientBorrower);
            link(bins, recipient, returning);
            link(bins, recipient, former);
            transfer(recipient, 21);
            transfer(recipientBorrower, -9);
            transfer(returning, 4);
            transfer(returning, -2);
            transfer(former, 6);
            transfer(former, -2);
            leave(bins, former, STONE);
        }
        var stock = Map.of(sender, 30, senderBorrower, -7, recipient, 21, recipientBorrower, -9, returning, 7, former, 4);
        assertSignedStock(stock);
        UUID surviving = bins.networkId(sender, STONE);
        UUID absorbed = bins.networkId(recipient, STONE);
        assertTrue(bins.invite(sender, recipient, STONE));
        var invite = bins.invitations(recipient).getFirst();
        AtomicBoolean inScope = new AtomicBoolean(true);
        Supplier<CompletableFuture<NetworkedBins.Result>> merge = () ->
            bins.accept(recipient, invite, absorbed, inScope::get, () -> true,
                () -> NexusTrackingManager.NetworkBinding.BOUND, main);

        var rolledBack = merge.get();
        Runnable validate = takeMainTask();
        assertEquals(BUSY, merge.get().get().status());
        inScope.set(false);
        validate.run();
        assertEquals(CHANGED, finish(rolledBack).status());
        var reloaded = new NetworkedBins(storage, database);
        assertEquals(absorbed, reloaded.networkId(returning, STONE));
        assertEquals(new NetworkedBins.Activity(4, 2), reloaded.activity(returning, STONE));
        assertEquals(new NetworkedBins.Activity(30, 0), reloaded.activity(sender, STONE));
        assertSignedStock(stock);

        inScope.set(true);
        verifyCommitRetry(merge);
        assertEquals(CHANGED, merge.get().get().status());
        assertFalse(bins.invite(sender, recipient, STONE));
        assertEquals(surviving, bins.networkId(returning, STONE));
        assertEquals(Set.of(sender, senderBorrower, recipient, recipientBorrower, returning), Set.copyOf(bins.members(sender, STONE)));
        assertEquals(new NetworkedBins.Activity(30, 0), bins.activity(sender, STONE));
        assertEquals(new NetworkedBins.Activity(0, 7), bins.activity(senderBorrower, STONE));
        assertEquals(new NetworkedBins.Activity(21, 0), bins.activity(recipient, STONE));
        assertEquals(new NetworkedBins.Activity(0, 9), bins.activity(recipientBorrower, STONE));
        assertEquals(new NetworkedBins.Activity(12, 5), bins.activity(returning, STONE));
        assertFalse(bins.linked(former, STONE));
        assertEquals(42, bins.total(sender, STONE));
        assertSignedStock(stock);

        link(bins, sender, former);
        assertEquals(new NetworkedBins.Activity(6, 2), bins.activity(former, STONE));
        assertEquals(46, bins.total(sender, STONE));
        assertSignedStock(stock);
        reloaded = new NetworkedBins(storage, database);
        for (UUID member : bins.members(sender, STONE)) {
            assertEquals(bins.activity(member, STONE), reloaded.activity(member, STONE));
        }
    }

    private void transfer(UUID player, int delta) throws Exception {
        var transfer = storage.transfer(player, STONE, delta, -1, "network activity test", amount -> amount);
        assertEquals(Math.abs(delta), transfer.accepted());
        transfer.committed().toCompletableFuture().get(5, TimeUnit.SECONDS);
    }

    private void assertSignedStock(Map<UUID, Integer> expected) throws SQLException {
        for (var entry : expected.entrySet()) {
            assertEquals(entry.getValue(), storage.networkedBins().own(entry.getKey(), STONE));
        }
        Map<UUID, Integer> persisted = new HashMap<>();
        try (var conn = database.openConnection(); var sql = conn.createStatement();
             var rows = sql.executeQuery("SELECT uuid, amount FROM nexus_storage")) {
            while (rows.next()) persisted.put(UUID.fromString(rows.getString(1)), rows.getInt(2));
        }
        assertEquals(expected, persisted);
    }

    @Test
    void departingCreditorLeavesEnoughStockToCoverTheOtherMembersDebt() throws Exception {
        UUID creditor = UUID.randomUUID();
        UUID borrower = UUID.randomUUID();
        var bins = storage.networkedBins();
        storage.setAmount(STONE.mode(), STONE.worldGroup(), creditor, STONE.material(), 25);
        link(bins, creditor, borrower);
        try (var bukkit = mockStatic(Bukkit.class)) {
            bukkit.when(Bukkit::isPrimaryThread).thenReturn(true);
            var withdrawal = storage.transfer(borrower, STONE, -8, -1, "shared withdrawal", amount -> amount);
            assertEquals(8, withdrawal.accepted());
            withdrawal.committed().toCompletableFuture().get(5, TimeUnit.SECONDS);
        }
        assertEquals(17, bins.total(creditor, STONE));
        assertNotNull(leave(bins, creditor, STONE));
        assertEquals(17, bins.own(creditor, STONE));
        assertEquals(0, bins.own(borrower, STONE));
        assertFalse(bins.linked(borrower, STONE));
    }

    @Test
    void competingInvitesShareOneNodeAndMembershipScope() throws Exception {
        var bins = storage.networkedBins();
        UUID player = UUID.randomUUID();
        UUID sender = UUID.randomUUID();
        var dirt = new NetworkedBins.Bin(STONE.worldGroup(), STONE.mode(), "DIRT");
        assertTrue(bins.invite(sender, player, STONE));
        assertTrue(bins.invite(UUID.randomUUID(), player, STONE));
        assertTrue(bins.invite(UUID.randomUUID(), player, dirt));
        var offers = bins.invitations(player);
        var first = bins.accept(player, offers.getFirst(), null, () -> true, () -> true, () -> EMPTY_NODE, main);
        var second = bins.accept(player, offers.get(1), null, () -> true, () -> true, () -> EMPTY_NODE, main);
        var third = bins.accept(player, offers.get(2), null, () -> true, () -> true, () -> EMPTY_NODE, main);

        assertFalse(first.isDone());
        assertEquals(BUSY, second.get().status());
        assertEquals(BUSY, third.get().status());
        assertFalse(bins.linked(player, STONE));
        assertEquals(COMMITTED, finish(first).status());
        assertEquals(Set.of(sender, player), Set.copyOf(bins.members(player, STONE)));
        assertEquals(2, count("nexus_network_members WHERE active=1"));
        assertEquals(1, count("nexus_tracked_items WHERE slot=0 AND material='STONE'"));
        // The database also rejects a duplicate active claim made without the server's reservations.
        try (var conn = database.openConnection(); var sql = conn.prepareStatement("""
            INSERT INTO nexus_network_members (network_id, player_uuid, world_group, mode, material, active, deposited, withdrawn)
            VALUES (?,?,?,'PLAYER','STONE',1,0,0)
            """)) {
            sql.setString(1, UUID.randomUUID().toString());
            sql.setString(2, player.toString());
            sql.setString(3, STONE.worldGroup());
            assertThrows(SQLException.class, sql::executeUpdate);
        }
    }

    @Test
    void duplicateOffersKeepTheirIdentityDeadlineAndNotification() throws Exception {
        var clock = new AtomicLong();
        var bins = new NetworkedBins(storage, database, clock::get);
        UUID sender = UUID.randomUUID();
        UUID player = UUID.randomUUID();
        assertTrue(bins.invite(sender, player, STONE));
        var offer = bins.invitations(player).getFirst();
        assertEquals(List.of(offer), bins.takeUnreadInvitations(player));

        clock.set(Duration.ofMinutes(4).toNanos());
        assertFalse(bins.invite(sender, player, STONE));
        assertEquals(List.of(offer), bins.invitations(player));
        assertTrue(bins.takeUnreadInvitations(player).isEmpty());
        var accepting = bins.accept(player, offer, null, () -> true, () -> true, () -> EMPTY_NODE, main);
        var validate = takeMainTask();

        clock.set(offer.expiresAt());
        assertTrue(bins.pendingInvitations().isEmpty());
        assertFalse(bins.dismissInvitation(player, offer.id()));
        assertTrue(bins.invite(sender, player, STONE));
        var replacement = bins.invitations(player).getFirst();
        assertNotEquals(offer.id(), replacement.id());
        validate.run();
        assertEquals(CHANGED, finish(accepting).status());
        assertEquals(List.of(replacement), bins.takeUnreadInvitations(player));
        assertEquals(0, count("nexus_network_members"));
        assertEquals(0, count("nexus_tracked_items"));
    }

    @Test
    void networkMembersShareAnOfferAndAnOldViewCannotAcceptItsPromotedVersion() throws Exception {
        var bins = storage.networkedBins();
        UUID sender = UUID.randomUUID();
        UUID member = UUID.randomUUID();
        UUID player = UUID.randomUUID();
        assertTrue(bins.invite(sender, player, STONE));
        var standalone = bins.invitations(player).getFirst();
        assertEquals(List.of(standalone), bins.takeUnreadInvitations(player));
        link(bins, sender, member);

        var promoted = bins.invitations(player).getFirst();
        assertEquals(standalone.id(), promoted.id());
        assertEquals(standalone.expiresAt(), promoted.expiresAt());
        assertEquals(bins.networkId(member, STONE), promoted.network());
        assertFalse(bins.invite(member, player, STONE));
        assertEquals(List.of(promoted), bins.invitations(player));
        assertTrue(bins.takeUnreadInvitations(player).isEmpty());
        assertFalse(bins.dismissInvitation(member, promoted.id()));
        assertEquals(CHANGED, bins.accept(player, standalone, null, () -> true, () -> true,
            () -> EMPTY_NODE, main).get().status());
        assertEquals(COMMITTED, finish(bins.accept(player, promoted, null, () -> true, () -> true,
            () -> EMPTY_NODE, main)).status());
        assertTrue(bins.invitations(player).isEmpty());
    }

    @Test
    void invitationLimitsKeepExistingOffersAndReleaseExpiredCapacity() throws Exception {
        var clock = new AtomicLong();
        var bins = new NetworkedBins(storage, database, clock::get);
        UUID player = UUID.randomUUID();
        UUID sender = UUID.randomUUID();
        for (int i = 0; i < NetworkedBins.MAX_INVITES_PER_RECIPIENT; i++) {
            assertTrue(bins.invite(UUID.randomUUID(), player, STONE));
        }
        var original = bins.invitations(player);
        assertFalse(bins.invite(sender, player, STONE));
        assertEquals(original, bins.invitations(player));
        for (int i = original.size(); i < NetworkedBins.MAX_PENDING_INVITES; i++) {
            assertTrue(bins.invite(sender, UUID.randomUUID(), STONE));
        }
        UUID other = UUID.randomUUID();
        assertFalse(bins.invite(sender, other, STONE));
        assertTrue(bins.dismissInvitation(player, original.getFirst().id()));
        assertFalse(bins.dismissInvitation(player, original.getFirst().id()));
        assertTrue(bins.invite(sender, other, STONE));
        clock.set(original.getFirst().expiresAt());
        assertTrue(bins.pendingInvitations().isEmpty());
        assertTrue(bins.invite(sender, player, STONE));
    }

    @Test
    void commitRevalidatesOriginalScopeInvitationAndNode() throws Exception {
        var bins = storage.networkedBins();
        UUID sender = UUID.randomUUID();
        UUID player = UUID.randomUUID();
        AtomicBoolean originalScope = new AtomicBoolean(true);
        AtomicBoolean empty = new AtomicBoolean(true);

        assertTrue(bins.invite(sender, player, STONE));
        var invite = bins.invitations(player).getFirst();
        var moved = bins.accept(player, invite, null, originalScope::get, () -> true, () -> EMPTY_NODE, main);
        Runnable validate = takeMainTask();
        originalScope.set(false);
        validate.run();
        assertEquals(CHANGED, finish(moved).status());

        var replaced = bins.accept(player, invite, null, () -> true, () -> true, () -> EMPTY_NODE, main);
        validate = takeMainTask();
        assertTrue(bins.dismissInvitation(player, invite.id()));
        assertTrue(bins.invite(sender, player, STONE));
        validate.run();
        assertEquals(CHANGED, finish(replaced).status());

        var filled = bins.accept(player, bins.invitations(player).getFirst(), null,
            () -> true, () -> true, () -> empty.get() ? EMPTY_NODE : null, main);
        validate = takeMainTask();
        empty.set(false);
        validate.run();
        assertEquals(NO_NODE, finish(filled).status());
        assertEquals(0, count("nexus_network_members"));
        assertEquals(0, count("nexus_tracked_items"));
    }

    @Test
    void joinRollsBackBindingWhenMembershipWriteFailsAndCanBeRetried() throws Exception {
        var bins = storage.networkedBins();
        UUID player = UUID.randomUUID();
        assertTrue(bins.invite(UUID.randomUUID(), player, STONE));
        var invite = bins.invitations(player).getFirst();
        execute("""
            CREATE TRIGGER reject_membership BEFORE INSERT ON nexus_network_members
            BEGIN SELECT RAISE(ABORT, 'injected membership failure'); END
            """);

        assertEquals(UNAVAILABLE, finish(bins.accept(player, invite, null, () -> true, () -> true,
            () -> EMPTY_NODE, main)).status());
        assertFalse(bins.linked(player, STONE));
        assertEquals(0, count("nexus_tracked_items"));
        assertEquals(0, count("nexus_network_members"));

        execute("DROP TRIGGER reject_membership");
        assertEquals(COMMITTED, finish(bins.accept(player, invite, null, () -> true, () -> true,
            () -> EMPTY_NODE, main)).status());
        assertEquals(1, count("nexus_tracked_items"));
        assertEquals(2, count("nexus_network_members WHERE active=1"));
    }

    @Test
    void unavailableConnectionAndLostCommitAcknowledgementsLeaveOneLogicalResult() throws Exception {
        var bins = storage.networkedBins();
        UUID lender = UUID.randomUUID();
        UUID borrower = UUID.randomUUID();
        storage.setAmount(STONE.mode(), STONE.worldGroup(), lender, STONE.material(), 10);
        storage.databaseWriter().submit(() -> {}).get(5, TimeUnit.SECONDS);
        assertTrue(bins.invite(lender, borrower, STONE));
        var invite = bins.invitations(borrower).getFirst();
        retireWriterConnection();
        doThrow(new SQLException("injected unavailable connection")).doCallRealMethod().when(database).openConnection();
        assertEquals(UNAVAILABLE, finish(bins.accept(borrower, invite, null, () -> true, () -> true,
            () -> EMPTY_NODE, main)).status());
        assertFalse(bins.linked(borrower, STONE));
        verifyCommitRetry(() -> bins.accept(borrower, invite, null, () -> true, () -> true, () -> EMPTY_NODE, main));
        assertEquals(1, count("nexus_tracked_items"));
        assertEquals(2, count("nexus_network_members WHERE active=1"));

        try (var bukkit = mockStatic(Bukkit.class)) {
            bukkit.when(Bukkit::isPrimaryThread).thenReturn(true);
            storage.transfer(borrower, STONE, -4, -1, "shared withdrawal", amount -> amount)
                .committed().toCompletableFuture().get(5, TimeUnit.SECONDS);
        }
        UUID network = bins.networkId(borrower, STONE);
        execute("""
            CREATE TRIGGER reject_notice BEFORE INSERT ON nexus_overdraft_notices
            BEGIN SELECT RAISE(ABORT, 'injected settlement failure'); END
            """);
        assertEquals(UNAVAILABLE, finish(bins.leave(borrower, STONE, network, () -> true, main)).status());
        assertEquals(-4, bins.own(borrower, STONE));
        assertEquals(10, bins.own(lender, STONE));
        assertEquals(2, count("nexus_network_members WHERE active=1"));
        execute("DROP TRIGGER reject_notice");

        assertEquals(4, verifyCommitRetry(() -> bins.leave(borrower, STONE, network, () -> true, main)).departure().shortfall());
        assertEquals(0, bins.own(borrower, STONE));
        assertEquals(6, bins.own(lender, STONE));
        assertEquals(0, count("nexus_network_members WHERE active=1"));
        assertEquals(1, count("nexus_overdraft_notices"));
        assertEquals(CHANGED, bins.leave(borrower, STONE, network, () -> true, main).get().status());
    }

    private NetworkedBins.Result verifyCommitRetry(
            Supplier<CompletableFuture<NetworkedBins.Result>> submit) throws Exception {
        retireWriterConnection();
        var real = database.openConnection();
        var uncertain = mock(Connection.class, delegatesTo(real));
        var committed = new CompletableFuture<Thread>();
        doAnswer(invocation -> {
            real.commit();
            committed.complete(Thread.currentThread());
            throw new SQLException("injected lost commit acknowledgement");
        }).when(uncertain).commit();
        doReturn(uncertain).doCallRealMethod().when(database).openConnection();

        var result = submit.get();
        takeMainTask().run();
        assertNotSame(Thread.currentThread(), committed.get(5, TimeUnit.SECONDS));
        assertFalse(result.isDone());
        Thread serverThread = Thread.currentThread();
        var completion = result.thenApply(outcome -> {
            assertSame(serverThread, Thread.currentThread());
            return outcome;
        });
        takeMainTask().run();
        assertEquals(COMMITTED, completion.get(5, TimeUnit.SECONDS).status());
        return completion.get();
    }

    private void retireWriterConnection() throws Exception {
        var writer = storage.databaseWriter();
        writer.submit(writer::closeConnection).get(5, TimeUnit.SECONDS);
    }

    private long count(String from) throws SQLException {
        try (var conn = database.openConnection()) {
            return scalar(conn, "SELECT COUNT(*) FROM " + from);
        }
    }

    private void execute(String statement) throws SQLException {
        try (var conn = database.openConnection(); var sql = conn.createStatement()) {
            sql.execute(statement);
        }
    }

    private NetworkedBins.Result finish(CompletableFuture<NetworkedBins.Result> result) throws Exception {
        while (!result.isDone()) takeMainTask().run();
        return result.get(5, TimeUnit.SECONDS);
    }

    private Runnable takeMainTask() throws InterruptedException {
        var task = mainTasks.poll(7, TimeUnit.SECONDS);
        assertNotNull(task, "No network task reached the simulated server thread");
        return task;
    }
}
