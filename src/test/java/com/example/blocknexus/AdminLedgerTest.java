package com.example.blocknexus;

import com.example.blocknexus.NexusPlugin.AdminScope;
import com.example.blocknexus.NexusTrackingManager.TrackingMode;
import com.example.blocknexus.StorageManager.AdminActor;
import com.example.blocknexus.StorageManager.AdminStatus;
import org.bukkit.Bukkit;
import org.bukkit.Material;
import org.bukkit.configuration.file.YamlConfiguration;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

import static com.example.blocknexus.StorageTestFixture.STONE;
import static com.example.blocknexus.StorageTestFixture.leave;
import static com.example.blocknexus.StorageTestFixture.link;
import static com.example.blocknexus.StorageTestFixture.scalar;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.mockStatic;

class AdminLedgerTest {
    private static final String GROUP = "builders";
    private static final AdminScope PLAYER = new AdminScope(GROUP, TrackingMode.PLAYER);
    private static final AdminScope SERVER = new AdminScope(GROUP, TrackingMode.SERVER);
    private static final AdminActor ACTOR = new AdminActor(null, "Console");

    @TempDir
    Path folder;

    private StorageDatabase database;
    private StorageManager storage;
    private NexusTrackingManager tracking;

    @BeforeEach
    void open() throws Exception {
        var plugin = StorageTestFixture.plugin(folder, new YamlConfiguration());
        database = new StorageDatabase(plugin);
        storage = new StorageManager(plugin, database, new TransferOutbox(folder.resolve("transfers")));
        tracking = new NexusTrackingManager(plugin, database, storage.databaseWriter());
    }

    @AfterEach
    void close() throws InterruptedException {
        storage.close();
        assertTrue(storage.databaseWriter().awaitTermination(5, TimeUnit.SECONDS));
    }

    @Test
    void rejectsAdminEditsToOfflineDebtorAndCreditorUntilNormalSettlement() throws Exception {
        UUID debtor = UUID.randomUUID();
        UUID creditor = UUID.randomUUID();
        storage.setAmount(TrackingMode.PLAYER, GROUP, creditor, "STONE", 25);
        tracking.setSlotMaterial(GROUP, debtor, 0, Material.STONE);
        tracking.setSlotMaterial(GROUP, creditor, 0, Material.STONE);
        storage.setUpgradedSlotsExact(GROUP, debtor, 7);
        var bins = storage.networkedBins();
        link(bins, creditor, debtor);
        transfer(debtor, STONE, -8);

        assertEquals(AdminStatus.LINKED, storage.resetAdminLedger(tracking, PLAYER, debtor, 1, ACTOR).status());
        assertEquals(AdminStatus.LINKED, storage.resetAdminLedger(tracking, PLAYER, creditor, 1, ACTOR).status());
        assertEquals(AdminStatus.LINKED, storage.adjustAdminAmount(PLAYER, creditor, "STONE", -25, true, "ADD", ACTOR).status());
        assertEquals(AdminStatus.LINKED, storage.adjustAdminAmount(PLAYER, debtor, "STONE", 0, false, "SET", ACTOR).status());
        assertEquals(AdminStatus.LINKED, storage.mergeAdminLedger(tracking, preview(debtor), ACTOR).status());
        assertEquals(-8, bins.own(debtor, STONE));
        assertEquals(25, bins.own(creditor, STONE));
        assertEquals(17, bins.total(debtor, STONE));
        assertEquals(7, storage.getUpgradedSlots(GROUP, debtor));
        assertEquals(Material.STONE, tracking.getSlotMaterial(GROUP, debtor, 0, Material.AIR));
        assertEquals(0, value("SELECT COUNT(*) FROM nexus_admin_audit"));
        assertEquals(2, value("SELECT COUNT(*) FROM nexus_network_members WHERE active=1"));

        assertNotNull(leave(bins, debtor, STONE));
        assertEquals(17, value("SELECT SUM(amount) FROM nexus_storage"));
        assertEquals(0, value("SELECT COUNT(*) FROM nexus_network_members WHERE active=1"));
        assertEquals(8, value("SELECT SUM(amount) FROM nexus_overdraft_notices"));
        assertEquals(AdminStatus.APPLIED, storage.resetAdminLedger(tracking, PLAYER, debtor, 1, ACTOR).status());
        assertEquals(17, bins.own(creditor, STONE));
        assertEquals(Material.AIR, tracking.getSlotMaterial(GROUP, debtor, 0, Material.AIR));
    }

    @Test
    void revisionsDetectChangesOnEitherSideEvenWhenBalancesReturnToTheirPreviewedValue() throws Exception {
        UUID target = UUID.randomUUID();
        var sourceBin = new NetworkedBins.Bin(GROUP, TrackingMode.SERVER, "STONE");
        storage.setAmount(TrackingMode.SERVER, GROUP, target, "STONE", 19);
        storage.setAmount(TrackingMode.PLAYER, GROUP, target, "STONE", 7);

        var original = preview(target);
        transfer(target, sourceBin, 2);
        assertEquals(AdminStatus.STALE, storage.mergeAdminLedger(tracking, original, ACTOR).status());
        var withDeposit = preview(target);
        transfer(target, STONE, -2);
        transfer(target, STONE, 2);
        assertEquals(withDeposit.snapshot().destination().amounts(), preview(target).snapshot().destination().amounts());
        assertEquals(AdminStatus.STALE, storage.mergeAdminLedger(tracking, withDeposit, ACTOR).status());

        var beforeLayoutEdit = preview(target);
        tracking.setSlotMaterial(GROUP, target, 0, Material.DIRT);
        tracking.clearSlotToDefault(GROUP, target, 0);
        storage.setUpgradedSlotsExact(GROUP, target, 8);
        assertEquals(AdminStatus.STALE, storage.mergeAdminLedger(tracking, beforeLayoutEdit, ACTOR).status());

        var confirmed = preview(target);
        storage.setAmount(TrackingMode.SERVER, "other", target, "STONE", 88);
        assertEquals(AdminStatus.APPLIED, storage.mergeAdminLedger(tracking, confirmed, ACTOR).status());
        assertEquals(21, storage.getAmount(TrackingMode.PLAYER, GROUP, target, "STONE"));
        assertEquals(21, storage.getAmount(TrackingMode.SERVER, GROUP, target, "STONE"));
        assertEquals(88, storage.getAmount(TrackingMode.SERVER, "other", target, "STONE"));
        assertEquals(14, value("SELECT delta FROM nexus_admin_audit WHERE action='MERGE_SERVER_TO_PLAYER'"));
    }

    @Test
    void emptySourceLeavesDestinationStockAndLayoutIntact() throws Exception {
        UUID target = UUID.randomUUID();
        storage.setAmount(TrackingMode.PLAYER, GROUP, target, "DIRT", 12);
        storage.setUpgradedSlotsExact(GROUP, target, 5);
        tracking.setSlotMaterial(GROUP, target, 4, Material.DIRT);
        assertEquals(AdminStatus.EMPTY_SOURCE, storage.mergeAdminLedger(tracking, preview(target), ACTOR).status());
        assertEquals(12, storage.getAmount(TrackingMode.PLAYER, GROUP, target, "DIRT"));
        assertEquals(5, storage.getUpgradedSlots(GROUP, target));
        assertEquals(Material.DIRT, tracking.getSlotMaterial(GROUP, target, 4, Material.AIR));
        assertEquals(0, value("SELECT COUNT(*) FROM nexus_admin_audit"));
    }

    @Test
    void rejectsMergeWhenOnlyTheServerSourceIsLinked() throws Exception {
        UUID target = UUID.randomUUID();
        UUID other = UUID.randomUUID();
        var source = new NetworkedBins.Bin(GROUP, TrackingMode.SERVER, "STONE");
        storage.setAmount(TrackingMode.SERVER, GROUP, target, "STONE", 19);
        var bins = storage.networkedBins();
        assertTrue(bins.invite(target, other, source));
        assertEquals(NetworkedBins.Status.COMMITTED, StorageTestFixture.accept(bins, other, source).status());
        assertEquals(AdminStatus.LINKED, storage.mergeAdminLedger(tracking, preview(target), ACTOR).status());
        assertEquals(0, storage.getAmount(TrackingMode.PLAYER, GROUP, target, "STONE"));
    }

    @Test
    void auditFailureRollsBackStockLayoutSlotsAndEarlierAuditRows() throws Exception {
        UUID target = UUID.randomUUID();
        storage.setAmount(TrackingMode.SERVER, GROUP, target, "STONE", 19);
        storage.setAmount(TrackingMode.PLAYER, GROUP, target, "DIRT", 7);
        tracking.setSlotMaterial(GROUP, target, 2, Material.DIRT);
        tracking.setSlotMaterial(GROUP, target, 3, null);
        storage.setUpgradedSlotsExact(GROUP, target, 5);
        var plan = preview(target);

        execute("""
            CREATE TRIGGER fail_admin_audit BEFORE INSERT ON nexus_admin_audit
            WHEN NEW.action IN ('MERGE_SERVER_TO_PLAYER_SLOTS', 'RESET_SLOTS', 'ADD')
            BEGIN SELECT RAISE(ABORT, 'injected admin audit failure'); END
            """);
        assertEquals(AdminStatus.FAILED, storage.mergeAdminLedger(tracking, plan, ACTOR).status());
        assertEquals(AdminStatus.FAILED, storage.resetAdminLedger(tracking, PLAYER, target, 1, ACTOR).status());
        assertEquals(AdminStatus.FAILED, storage.adjustAdminAmount(PLAYER, target, "DIRT", 32, true, "ADD", ACTOR).status());
        assertEquals(plan, preview(target), "failed writes published a cache or revision change");
        assertEquals(7, value("SELECT SUM(amount) FROM nexus_storage WHERE mode='player'"));
        assertEquals(5, value("SELECT slots FROM nexus_upgrades"));
        assertEquals(2, value("SELECT COUNT(*) FROM nexus_tracked_items"));
        assertEquals(0, value("SELECT COUNT(*) FROM nexus_admin_audit"));

        execute("DROP TRIGGER fail_admin_audit");
        assertEquals(AdminStatus.APPLIED, storage.mergeAdminLedger(tracking, plan, ACTOR).status());
        assertEquals(Map.of("STONE", 19), storage.getAllNonZeroAmounts(TrackingMode.PLAYER, GROUP, target));
        assertEquals(Map.of(0, "STONE"), tracking.getAllSlotMaterials(GROUP, target));
        assertEquals(19, value("SELECT SUM(amount) FROM nexus_storage WHERE mode='player'"));
        assertEquals(1, value("SELECT slots FROM nexus_upgrades"));
        assertEquals(1, value("SELECT COUNT(*) FROM nexus_tracked_items WHERE slot=0 AND material='STONE'"));
        assertEquals(3, value("SELECT COUNT(*) FROM nexus_admin_audit WHERE world_group='builders' AND mode='player'"));
    }

    @Test
    void resetAuditsEachMaterialWhenTheAggregateExceedsAnInteger() throws Exception {
        UUID target = UUID.randomUUID();
        storage.setAmount(TrackingMode.SERVER, GROUP, target, "STONE", Integer.MAX_VALUE);
        storage.setAmount(TrackingMode.SERVER, GROUP, target, "DIRT", Integer.MAX_VALUE);
        var result = storage.resetAdminLedger(tracking, SERVER, target, 1, ACTOR);
        assertEquals(AdminStatus.APPLIED, result.status());
        assertEquals(Map.of("STONE", -Integer.MAX_VALUE, "DIRT", -Integer.MAX_VALUE), result.deltas());
        assertEquals(-2L * Integer.MAX_VALUE, value("SELECT SUM(delta) FROM nexus_admin_audit WHERE action='RESET_MATERIAL'"));
    }

    @Test
    void locksSlotsOnlyWhenStockedAndLinkedBindingsCanMoveTogether() throws Exception {
        UUID target = UUID.randomUUID();
        UUID other = UUID.randomUUID();
        storage.setUpgradedSlotsExact(GROUP, target, 4);
        storage.setAmount(TrackingMode.PLAYER, GROUP, target, "DIRT", 12);
        storage.setAmount(TrackingMode.SERVER, GROUP, target, "DIRT", 30);
        tracking.setSlotMaterial(GROUP, target, 2, Material.DIRT);
        tracking.setSlotMaterial(GROUP, target, 3, Material.STONE);
        var bins = storage.networkedBins();
        link(bins, other, target);
        UUID membership = bins.networkId(target, STONE);
        var snapshot = tracking.bindingSnapshot(GROUP, target);
        var protectedMaterials = tracking.protectedMaterials(storage, PLAYER, target);
        assertTrue(tracking.validateBinding(storage, PLAYER, target, 2, null, false)
            .problem().contains("Withdraw"));
        assertTrue(tracking.validateBinding(storage, PLAYER, target, 3, null, true)
            .problem().contains("Disconnect"));
        assertFalse(tracking.validateBinding(storage, SERVER, target, 3, null, true).allowed());

        var tooSmall = NexusTrackingManager.planLayout(snapshot.bindings(), protectedMaterials, 4, 1, this::storable);
        assertEquals(Set.of("STONE"), tooSmall.wouldHide());
        assertEquals(AdminStatus.STALE, storage.commitNodeLayout(tracking, PLAYER, target, snapshot, 1,
            tooSmall, "GUI_SLOTS_SET", ACTOR));
        assertEquals(snapshot, tracking.bindingSnapshot(GROUP, target));

        var fits = NexusTrackingManager.planLayout(snapshot.bindings(), protectedMaterials, 4, 2, this::storable);
        execute("""
            CREATE TRIGGER fail_slot_audit BEFORE INSERT ON nexus_admin_audit
            WHEN NEW.action='GUI_SLOTS_SET'
            BEGIN SELECT RAISE(ABORT, 'injected slot audit failure'); END
            """);
        assertEquals(AdminStatus.FAILED, storage.commitNodeLayout(tracking, PLAYER, target, snapshot, 2,
            fits, "GUI_SLOTS_SET", ACTOR));
        assertEquals(snapshot, tracking.bindingSnapshot(GROUP, target));
        assertEquals(4, value("SELECT slots FROM nexus_upgrades"));

        execute("DROP TRIGGER fail_slot_audit");
        assertEquals(AdminStatus.APPLIED, storage.commitNodeLayout(tracking, PLAYER, target, snapshot, 2,
            fits, "GUI_SLOTS_SET", ACTOR));
        assertEquals(Map.of(0, "DIRT", 1, "STONE"), tracking.getAllSlotMaterials(GROUP, target));
        assertEquals(2, value("SELECT slots FROM nexus_upgrades"));
        assertEquals(2, value("SELECT COUNT(*) FROM nexus_tracked_items WHERE slot < 2"));
        assertEquals(12, storage.getAmount(TrackingMode.PLAYER, GROUP, target, "DIRT"));
        assertEquals(30, storage.getAmount(TrackingMode.SERVER, GROUP, target, "DIRT"));
        assertEquals(membership, bins.networkId(target, STONE));
        assertEquals(2, value("SELECT COUNT(*) FROM nexus_network_members WHERE active=1"));
    }

    @Test
    void repairKeepsCanonicalBindingAndReportsOrphansWithoutDeletingTheirLedgerEntries() {
        var legacy = Map.of(0, "STONE", 1, "minecraft:stone", 5, "DIRT", 6, "UNKNOWN_REMOVED_BLOCK");
        var protectedMaterials = Set.of("STONE", "DIRT", "GRANITE", "DIAMOND");
        var plan = NexusTrackingManager.planLayout(legacy, protectedMaterials, 3, 3, this::storable);
        assertEquals(Map.of(0, "STONE", 1, "DIRT", 2, "GRANITE", 6, "UNKNOWN_REMOVED_BLOCK"), plan.bindings());
        assertTrue(plan.wouldHide().isEmpty());
        assertEquals(Set.of("DIAMOND"), plan.orphaned());
        assertEquals(plan, NexusTrackingManager.planLayout(plan.bindings(), protectedMaterials, 3, 3, this::storable));
    }

    private boolean storable(Material material) {
        return material == Material.STONE || material == Material.DIRT || material == Material.GRANITE;
    }

    private StorageManager.MergePlan preview(UUID target) {
        return storage.previewAdminMerge(tracking, GROUP, target, 1, name -> true, name -> true);
    }

    private void transfer(UUID target, NetworkedBins.Bin bin, int delta) throws Exception {
        try (var bukkit = mockStatic(Bukkit.class)) {
            bukkit.when(Bukkit::isPrimaryThread).thenReturn(true);
            var result = storage.transfer(target, bin, delta, -1, "admin ledger test", amount -> amount);
            assertEquals(Math.abs(delta), result.accepted());
            result.committed().toCompletableFuture().get(5, TimeUnit.SECONDS);
        }
    }

    private long value(String query) throws Exception {
        try (var connection = database.openConnection()) {
            return scalar(connection, query);
        }
    }

    private void execute(String query) throws Exception {
        try (var connection = database.openConnection(); var sql = connection.createStatement()) {
            sql.execute(query);
        }
    }
}
