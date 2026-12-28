package com.example.blocknexus;

import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import java.io.IOException;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.UUID;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static com.example.blocknexus.TransferLab.*;
import static java.util.concurrent.TimeUnit.SECONDS;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.AdditionalAnswers.delegatesTo;
import static org.mockito.Mockito.*;

/** The later effect can be admitted, but SQL must wait for offline reconciliation. */
class CursorGapRegression {
    @TempDir Path root;
    enum Later { SAME_PLAYER, OTHER_PLAYER, OTHER_GROUP, NETWORK, CONFIRMED_CRAFT, TWO_GAPS, LOST_ACK, NOT_DELIVERED }

    @Test void membershipClaimAlsoSharesTheTransferCursor() throws Exception {
        String name;
        try (var lab = new TransferLab(root)) {
            var manager = lab.start();
            var bins = manager.networkedBins();
            new NexusTrackingManager(lab.plugin, lab.db, manager.databaseWriter());
            StorageTestFixture.link(bins, A, B);
            var gap = manager.reserveCraftUpgrade(GROUP, C, 2, "first");
            assertNotNull(gap);
            var main = new java.util.concurrent.LinkedBlockingQueue<Runnable>();
            var leave = bins.leave(B, STONE, bins.networkId(B, STONE), () -> true, main::add);
            assertFalse(leave.isDone());
            manager.leaveCraftUpgradeUnconfirmed(gap);
            var task = main.poll(5, SECONDS);
            assertNotNull(task, "rejection must release reservations on the main thread");
            task.run();
            assertEquals(NetworkedBins.Status.UNAVAILABLE, leave.get(5, SECONDS).status());
            assertEquals(gap.plan().sequence() - 1, lab.sql("SELECT last_sequence FROM nexus_transfer_cursors"));
            assertEquals(2, lab.count("network_members WHERE active=1"));
            name = lab.box.unconfirmed().getFirst().getFileName().toString();
        }
        resolve(root, name, 1);
        try (var boot = new TransferLab(root)) {
            var manager = boot.start();
            boot.clean();
            assertTrue(manager.networkedBins().linked(A, STONE));
            assertEquals(0, boot.count("overdraft_notices"));
            assertEquals(2, manager.getUpgradedSlots(GROUP, C));
            StorageTestFixture.leave(manager.networkedBins(), B, STONE);
            assertFalse(manager.networkedBins().linked(A, STONE));
        }
    }

    @ParameterizedTest
    @EnumSource(Later.class)
    void reconciliationMustSurviveLaterCommit(Later later) throws Exception {
        boolean delivered = later != Later.NOT_DELIVERED;
        boolean network = later == Later.NETWORK;
        boolean craft = later == Later.CONFIRMED_CRAFT;
        var player = later == Later.SAME_PLAYER ? A : B;
        var bin = later == Later.OTHER_GROUP ? new NetworkedBins.Bin("other", STONE.mode(), "STONE") : STONE;
        var effects = new AtomicInteger();
        var lost = new AtomicBoolean();
        var ownerThread = Thread.currentThread();
        var gaps = new ArrayList<DurableTransfers.Observation>();
        long last;
        UUID writer;
        try (var server = serverThread(); var lab = new TransferLab(root)) {
            var manager = lab.start();
            if (network) {
                new NexusTrackingManager(lab.plugin, lab.db, manager.databaseWriter());
                StorageTestFixture.link(manager.networkedBins(), A, B);
            }
            // Distinct pending owners, as required by NexusUpgradeListener.
            gaps.add(manager.reserveCraftUpgrade(GROUP, A, 2, "first"));
            if (later == Later.TWO_GAPS) gaps.add(manager.reserveCraftUpgrade(GROUP, C, 2, "second"));
            gaps.forEach(org.junit.jupiter.api.Assertions::assertNotNull);
            writer = gaps.getFirst().plan().writer();
            last = gaps.getLast().plan().sequence() + 1;
            var next = craft ? manager.reserveCraftUpgrade(GROUP, B, 2, "later") : null;
            var ordinary = craft ? null : manager.transfer(player, bin, 3, -1, "pickup", amount -> {
                assertSame(ownerThread, Thread.currentThread());
                effects.addAndGet(amount);
                return amount;
            });
            if (craft) assertNotNull(next);
            else assertEquals(3, ordinary.accepted());
            assertFalse((craft ? next.committed() : ordinary.committed().toCompletableFuture()).isDone());
            assertEquals(last, lab.box.read(lab.files(craft ? ".intent" : ".ready").getLast()).sequence());
            gaps.forEach(manager::leaveCraftUpgradeUnconfirmed);
            assertTrue(manager.transfer(B, bin, 1, -1, "blocked", n -> fail()).unavailableNow());
            var laterResult = craft ? manager.settleCraftUpgrade(next, true) : ordinary;
            for (var gap : gaps) assertThrows(ExecutionException.class, () -> gap.committed().get(5, SECONDS));
            assertThrows(ExecutionException.class, () -> laterResult.committed().toCompletableFuture().get(5, SECONDS));
            assertEquals(gaps.size(), lab.box.unconfirmed().size());
            assertEquals(1, lab.files(".ready").size());
            assertEquals(last, lab.box.read(lab.files(".ready").getFirst()).sequence());
            assertEquals(network ? 1 : 0, lab.sql("SELECT COALESCE(MAX(last_sequence),0) FROM nexus_transfer_cursors"));
            assertEquals(0, lab.count("storage"));
            assertEquals(0, lab.count("upgrades"));
            assertEquals(0, lab.count("lifetime_player_totals"));
            assertEquals(0, manager.getUpgradedSlots(GROUP, A));
        }
        for (var gap : gaps) {
            String name;
            try (var boot = new TransferLab(root)) {
                assertThrows(IOException.class, boot::recover);
                var file = boot.box.unconfirmed().getFirst();
                assertEquals(gap.plan(), boot.box.read(file));
                name = file.getFileName().toString();
            }
            resolve(root, name, delivered ? 1 : 0);
            assertThrows(IOException.class, () -> resolve(root, name, 1));
        }
        if (later == Later.LOST_ACK) {
            // Lose the response to the later pickup's actual SQL commit during startup replay.
            try (var boot = new TransferLab(root)) {
                doAnswer(open -> {
                    var real = (Connection) open.callRealMethod();
                    var uncertain = mock(Connection.class, delegatesTo(real));
                    doAnswer(call -> {
                        real.commit();
                        if (StorageTestFixture.scalar(real, "SELECT COUNT(*) FROM nexus_storage") == 1) {
                            lost.set(true);
                            throw new SQLException("injected lost acknowledgment");
                        }
                        return null;
                    }).when(uncertain).commit();
                    return uncertain;
                }).when(boot.db).openExistingConnection();
                assertThrows(SQLException.class, boot::recover);
                assertTrue(lost.get());
                assertEquals(last, boot.sql("SELECT last_sequence FROM nexus_transfer_cursors"));
                assertEquals(1, boot.box.ready().size());
                assertEquals(last, boot.box.read(boot.box.ready().getFirst()).sequence());
            }
        }
        var snapshots = new ArrayList<Integer>();
        for (int restart = 0; restart < 3; restart++) {
            try (var boot = new TransferLab(root)) {
                int resolved = delivered && !lost.get() ? gaps.size() : 0;
                assertEquals(restart == 0 ? resolved + 1 : 0, boot.box.ready().size());
                var manager = boot.start();
                boot.clean();
                assertEquals(1, boot.count("transfer_cursors"));
                assertEquals(last, boot.sql("SELECT last_sequence FROM nexus_transfer_cursors WHERE writer_id='" + writer + "'"));
                assertEquals(craft ? 2 : 0, manager.getUpgradedSlots(GROUP, B));
                assertEquals(0, manager.getUpgradedSlots("other", A));
                assertEquals(craft ? 0 : 3, effects.get());
                assertEquals(craft ? 0 : 1, boot.count("storage"));
                assertEquals(effects.get(), manager.networkedBins().own(player, bin));
                assertEquals(effects.get(), boot.sql("SELECT COALESCE(SUM(amount),0) FROM nexus_lifetime_player_totals WHERE uuid='" + player + "'"));
                assertEquals(network ? 2 : 0, boot.count("network_members WHERE active=1"));
                if (network) {
                    assertEquals(3, manager.networkedBins().available(A, STONE));
                    assertEquals(3, boot.sql("SELECT deposited FROM nexus_network_members WHERE player_uuid='" + B + "'"));
                    assertEquals(0, boot.sql("SELECT SUM(withdrawn) FROM nexus_network_members"));
                }
                assertEquals(0, boot.count("admin_audit"));
                assertEquals(0, boot.count("overdraft_notices"));
                for (var gap : gaps) snapshots.add(manager.getUpgradedSlots(GROUP, gap.plan().player()));
                System.out.printf("%s boot=%d cursor=%d upgrades=%d intents=0 ready=0%n",
                    later, restart, last, boot.count("upgrades"));
            }
        }
        assertEquals(java.util.Collections.nCopies(3 * gaps.size(), delivered ? 2 : 0), snapshots,
            "stored slots after each restart for each reconciled owner");
    }
}
