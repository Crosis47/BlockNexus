package com.example.blocknexus;

import com.example.blocknexus.NetworkedBins.Status;
import com.example.blocknexus.NexusPlugin.AdminScope;
import com.example.blocknexus.NexusTrackingManager.TrackingMode;
import com.example.blocknexus.VoidFilterCustody.State;
import org.bukkit.Material;
import org.bukkit.Location;
import org.bukkit.entity.Item;
import org.bukkit.World;
import org.bukkit.entity.Player;
import org.bukkit.configuration.InvalidConfigurationException;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.inventory.ItemStack;
import org.bukkit.plugin.java.JavaPlugin;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executor;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.IntUnaryOperator;
import java.util.function.Predicate;
import java.util.function.Supplier;

public class StorageManager {
    static final String PLAYER_LIFETIME_TABLE = "nexus_lifetime_player_totals";
    static final String OVERDRAFT_NOTICE_TABLE = "nexus_overdraft_notices";

    private final JavaPlugin plugin;
    private static final String STORAGE_MODE_SERVER = "server";
    private static final String STORAGE_MODE_PLAYER = "player";
    private static final Comparator<Map.Entry<UUID, Long>> LEADERBOARD_ORDER =
        Comparator.<Map.Entry<UUID, Long>>comparingLong(Map.Entry::getValue).reversed()
            .thenComparing(Map.Entry::getKey);

    private final StorageDatabase database;
    private final StorageDatabase.OrderedWriter databaseExecutor;
    private final NetworkedBins networkedBins;
    private final TransferOutbox transferOutbox;
    private final DurableTransfers transfers;
    private final MinecraftSaves saves;
    private final Map<DurableTransfers.Observation, Location> placementTargets = new HashMap<>();
    private final VoidFilterCustody filterCustody;
    private final Map<UsePool, DurableTransfers.Observation> reservedUses = new HashMap<>();
    // Accessed on the server thread. Hold these through cache publication, including uncertain commits.
    private final Set<UsePool> changingNetworks = new HashSet<>();
    private final Set<NodeLayout> reservedNetworkLayouts = new HashSet<>();

    private final Map<LedgerKey, Long> stockRevisions = new ConcurrentHashMap<>();
    private final Map<NodeLayout, Long> slotRevisions = new ConcurrentHashMap<>();
    private final Map<LedgerKey, Map<String, Integer>> balances = new ConcurrentHashMap<>();

    private final Map<NodeLayout, Integer> upgradeSlotsCache = new ConcurrentHashMap<>();

    private final Map<UUID, Long> lifetimePlayerTotals = new ConcurrentHashMap<>();
    private final Map<UUID, List<OverdraftNotice>> overdraftNotices = new HashMap<>();

    // Per-player preferences: "uuid" -> enabled
    private final Map<String, Boolean> cullOverflowCache = new ConcurrentHashMap<>();
    private final Map<String, Boolean> soundEffectsCache = new ConcurrentHashMap<>();
    private final Map<UUID, PlayerFilter> trashFilterCache = new HashMap<>();

    private final Map<UUID, TrashFilterWrite> trashFilterWrites = new HashMap<>();

    private static final class PlayerFilter {
        private final Map<Integer, TrashFilterEntry> slots = new HashMap<>();
        private final Map<Material, List<TrashFilterEntry>> activeByMaterial = new HashMap<>();

        void set(int slot, TrashFilterEntry entry) {
            TrashFilterEntry previous = entry == null ? slots.remove(slot) : slots.put(slot, entry);
            if (previous != null && previous.isActive()) {
                Material material = previous.sample.getType();
                List<TrashFilterEntry> samples = activeByMaterial.get(material);
                samples.remove(previous);
                if (samples.isEmpty()) activeByMaterial.remove(material);
            }
            if (entry != null && entry.isActive()) {
                activeByMaterial.computeIfAbsent(entry.sample.getType(), ignored -> new ArrayList<>()).add(entry);
            }
        }

        boolean matches(ItemStack item) {
            // Older filters may have several returnable samples for one material.
            return activeByMaterial.containsKey(item.getType());
        }
    }

    record TrashFilterEntry(String materialName, ItemStack sample, byte[] storedSample) {
        @Override
        public ItemStack sample() {
            return sample == null ? null : sample.clone();
        }

        boolean isActive() {
            return sample != null;
        }

        boolean matches(ItemStack item) {
            return isActive() && item != null && sample.getType() == item.getType();
        }
    }
    enum TrashFilterResult { COMMITTED, CANCELLED, CONFLICT, FAILED, UNCONFIRMED }

    final class TrashFilterWrite {
        private enum Phase { PENDING, CANCELLED, COMMITTING }

        private final AtomicReference<Phase> phase = new AtomicReference<>(Phase.PENDING);
        private final CompletableFuture<TrashFilterResult> completion = new CompletableFuture<>();
        private VoidFilterCustody.Entry custody;

        CompletableFuture<TrashFilterResult> completion() {
            return completion;
        }

        UUID custodyId() {
            return custody == null ? null : custody.id();
        }

        // Cancellation and publication run on the server thread. Only the writer can claim commit.
        void cancel() {
            if (phase.compareAndSet(Phase.PENDING, Phase.CANCELLED)) {
                completion.complete(finishFilterCustody(custody, TrashFilterResult.CANCELLED));
            }
        }
    }

    record OverdraftNotice(UUID id, UUID recipient, UUID departed, String material, int amount) {}
    record LedgerKey(TrackingMode mode, String worldGroup, UUID player) {}
    private record NodeLayout(String worldGroup, UUID player) {}
    private record UsePool(UUID owner, NetworkedBins.Bin bin) {}

    StorageManager(JavaPlugin plugin, StorageDatabase database, TransferOutbox transferOutbox) {
        this(plugin, database, transferOutbox, null);
    }

    StorageManager(JavaPlugin plugin, StorageDatabase database, TransferOutbox transferOutbox, MinecraftSaves saves) {
        this.saves = saves;
        this.plugin = plugin;
        this.database = database;
        this.transferOutbox = transferOutbox;

        try (Connection conn = database.openConnection()) {
            filterCustody = transferOutbox.filterCustody();
            ensureSchema(conn, database);
            loadCache(conn);
            loadUpgradeCache(conn);
            loadLifetimePlayerTotals(conn);
            loadOverdraftNotices(conn);
            loadPreferenceCache(conn);
            loadTrashFilterCache(conn);
            networkedBins = new NetworkedBins(this, database);
        } catch (SQLException | IOException e) {
            throw new IllegalStateException("Failed to initialize " + database.name() + " personal storage: " + e.getMessage(), e);
        }

        databaseExecutor = database.newWriter();
        transfers = new DurableTransfers(transferOutbox, databaseExecutor,
            entry -> databaseExecutor.update(conn -> TransferPersistence.commit(conn, database.type(), entry)),
            plugin.getLogger());
    }

    StorageDatabase.OrderedWriter databaseWriter() {
        return databaseExecutor;
    }

    static void ensureSchema(Connection conn, StorageDatabase database) throws SQLException {
        try (Statement st = conn.createStatement()) {
            st.execute(
                "CREATE TABLE IF NOT EXISTS nexus_storage (" +
                    "uuid VARCHAR(36) NOT NULL," +
                    "mode VARCHAR(16) NOT NULL," +
                    "world_group VARCHAR(512) NOT NULL," +
                    "material VARCHAR(128) NOT NULL," +
                    "amount INTEGER NOT NULL," +
                    "PRIMARY KEY (uuid, mode, world_group, material)" +
                ")" + database.tableOptions()
            );

            st.execute(
                "CREATE TABLE IF NOT EXISTS nexus_upgrades (" +
                    "uuid VARCHAR(36) NOT NULL," +
                    "world_group VARCHAR(512) NOT NULL," +
                    "slots INTEGER NOT NULL," +
                    "PRIMARY KEY (uuid, world_group)" +
                ")" + database.tableOptions()
            );

            st.execute(
                "CREATE TABLE IF NOT EXISTS nexus_admin_audit (" +
                    (database.isRemote() ? "id BIGINT AUTO_INCREMENT PRIMARY KEY," : "id INTEGER PRIMARY KEY AUTOINCREMENT,") +
                    "ts BIGINT NOT NULL," +
                    "actor_uuid VARCHAR(36)," +
                    "actor_name VARCHAR(128)," +
                    "target_uuid VARCHAR(36) NOT NULL," +
                    "action VARCHAR(64) NOT NULL," +
                    "material VARCHAR(128)," +
                    "delta INTEGER," +
                    "world_group VARCHAR(512)," +
                    "mode VARCHAR(16)" +
                    (database.isRemote() ? ", INDEX idx_nexus_admin_audit_target_ts (target_uuid, ts)" : "") +
                ")" + database.tableOptions()
            );

            if (!hasColumn(conn, "nexus_admin_audit", "world_group")) {
                st.execute("ALTER TABLE nexus_admin_audit ADD COLUMN world_group VARCHAR(512)");
            }
            if (!hasColumn(conn, "nexus_admin_audit", "mode")) {
                st.execute("ALTER TABLE nexus_admin_audit ADD COLUMN mode VARCHAR(16)");
            }

            if (!database.isRemote()) {
                st.execute("CREATE INDEX IF NOT EXISTS idx_nexus_admin_audit_target_ts ON nexus_admin_audit(target_uuid, ts)");
            }

            st.execute(
                "CREATE TABLE IF NOT EXISTS nexus_player_settings (" +
                    "uuid VARCHAR(36) NOT NULL PRIMARY KEY," +
                    "cull_overflow INTEGER NOT NULL DEFAULT 0," +
                    "sound_enabled INTEGER NOT NULL DEFAULT 1," +
                    "trash_filter_enabled INTEGER NOT NULL DEFAULT 0" +
                ")" + database.tableOptions()
            );

            String itemStackType = database.isRemote() ? "LONGTEXT" : "TEXT";
            st.execute(
                "CREATE TABLE IF NOT EXISTS nexus_trash_filter (" +
                    "uuid VARCHAR(36) NOT NULL," +
                    "slot INTEGER NOT NULL," +
                    "material VARCHAR(128) NOT NULL," +
                    "item_stack " + itemStackType + "," +
                    "PRIMARY KEY (uuid, slot)" +
                ")" + database.tableOptions()
            );
            if (!hasColumn(conn, "nexus_trash_filter", "item_stack")) {
                st.execute("ALTER TABLE nexus_trash_filter ADD COLUMN item_stack " + itemStackType);
            }
        }
        ensureLifetimePlayerTable(conn, database);
        ensureOverdraftNoticeTable(conn, database);
        VoidFilterCustody.ensureSchema(conn, database);
        TransferPersistence.ensureSchema(conn, database.tableOptions());
    }

    static void ensureLifetimePlayerTable(Connection conn, StorageDatabase database) throws SQLException {
        try (var statement = conn.createStatement()) {
            statement.execute("CREATE TABLE IF NOT EXISTS " + PLAYER_LIFETIME_TABLE
                + " (uuid VARCHAR(36) NOT NULL PRIMARY KEY, amount BIGINT NOT NULL)" + database.tableOptions());
        }
    }

    static void ensureOverdraftNoticeTable(Connection conn, StorageDatabase database) throws SQLException {
        try (var statement = conn.createStatement()) {
            statement.execute("CREATE TABLE IF NOT EXISTS " + OVERDRAFT_NOTICE_TABLE + " ("
                + "id VARCHAR(36) NOT NULL PRIMARY KEY, player_uuid VARCHAR(36) NOT NULL, "
                + "departed_uuid VARCHAR(36) NOT NULL, material VARCHAR(128) NOT NULL, amount INTEGER NOT NULL)"
                + database.tableOptions());
        }
    }

    private void loadOverdraftNotices(Connection conn) throws SQLException {
        try (var statement = conn.createStatement();
             var rows = statement.executeQuery("SELECT id, player_uuid, departed_uuid, material, amount FROM " + OVERDRAFT_NOTICE_TABLE)) {
            while (rows.next()) {
                var notice = new OverdraftNotice(UUID.fromString(rows.getString(1)), UUID.fromString(rows.getString(2)),
                    UUID.fromString(rows.getString(3)), rows.getString(4), rows.getInt(5));
                overdraftNotices.computeIfAbsent(notice.recipient(), ignored -> new ArrayList<>()).add(notice);
            }
        }
    }

    private void loadCache(Connection conn) throws SQLException {
        balances.clear();
        try (Statement st = conn.createStatement();
             ResultSet rs = st.executeQuery("SELECT uuid, mode, world_group, material, amount FROM nexus_storage")) {
            while (rs.next()) {
                UUID uuid = storedPlayerId(rs.getString(1));
                String mode = rs.getString(2);
                String worldGroup = rs.getString(3);
                String material = rs.getString(4);
                int amount = rs.getInt(5);
                if (uuid == null || material == null) continue;
                putBalance(ledgerKey(parseStorageMode(mode), worldGroup, uuid), material, amount);
            }
        }
    }

    private void loadUpgradeCache(Connection conn) throws SQLException {
        upgradeSlotsCache.clear();
        try (Statement st = conn.createStatement();
             ResultSet rs = st.executeQuery("SELECT uuid, world_group, slots FROM nexus_upgrades")) {
            while (rs.next()) {
                UUID uuid = storedPlayerId(rs.getString(1));
                String worldGroup = rs.getString(2);
                int slots = rs.getInt(3);
                if (uuid == null) continue;
                upgradeSlotsCache.put(upgradeCacheKey(worldGroup, uuid), Math.max(0, slots));
            }
        }
    }

    private void loadPreferenceCache(Connection conn) throws SQLException {
        cullOverflowCache.clear();
        soundEffectsCache.clear();
        try (Statement st = conn.createStatement();
             ResultSet rs = st.executeQuery("SELECT uuid, cull_overflow, sound_enabled FROM nexus_player_settings")) {
            while (rs.next()) {
                String uuid = rs.getString(1);
                boolean enabled = rs.getInt(2) != 0;
                boolean soundEnabled = rs.getInt(3) != 0;
                if (uuid == null) continue;
                cullOverflowCache.put(uuid, enabled);
                soundEffectsCache.put(uuid, soundEnabled);
            }
        }
    }

    static boolean hasColumn(Connection conn, String table, String columnName) throws SQLException {
        try (Statement statement = conn.createStatement();
             ResultSet rows = statement.executeQuery("SELECT * FROM " + table + " WHERE 1=0")) {
            var metadata = rows.getMetaData();
            for (int column = 1; column <= metadata.getColumnCount(); column++) {
                if (columnName.equalsIgnoreCase(metadata.getColumnLabel(column))) return true;
            }
            return false;
        }
    }

    private void loadTrashFilterCache(Connection conn) throws SQLException {
        trashFilterCache.clear();
        try (Statement st = conn.createStatement();
             ResultSet rs = st.executeQuery("SELECT uuid, slot, material, item_stack FROM nexus_trash_filter")) {
            while (rs.next()) {
                UUID player;
                try {
                    player = UUID.fromString(rs.getString(1));
                } catch (IllegalArgumentException invalidUuid) {
                    plugin.getLogger().warning("A Void Filter row has an invalid player UUID.");
                    continue;
                }
                int slot = rs.getInt(2);
                if (slot < 0) continue;
                String materialName = rs.getString(3);
                Material material = Material.matchMaterial(materialName);
                byte[] storedSample = rs.getBytes(4);
                ItemStack sample = readTrashFilterItem(rs, material, storedSample);
                if (sample == null) {
                    plugin.getLogger().warning("Inactive Void Filter sample for " + player + " at slot " + slot);
                }
                // Keep the original database value, including unreadable data, until the player repairs or clears it.
                publishTrashFilterChange(player, slot, new TrashFilterEntry(materialName, sample, storedSample));
            }
        }
    }

    private ItemStack readTrashFilterItem(ResultSet row, Material material, byte[] raw) throws SQLException {
        if (database.isRemote()) return loadTrashFilterItem(material, row.getString(4));

        // SQLite can contain a BLOB even in a TEXT column. Reject broken UTF-8 before parsing YAML.
        if (raw == null) return null;
        try {
            String serialized = StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(raw)).toString();
            return loadTrashFilterItem(material, serialized);
        } catch (CharacterCodingException invalidEncoding) {
            return null;
        }
    }

    private ItemStack loadTrashFilterItem(Material material, String serialized) {
        if (serialized == null || material == null || !material.isItem() || material.isAir()) return null;
        try {
            // This is the stored Bukkit ItemStack format. Material-only legacy rows require a new sample.
            YamlConfiguration config = new YamlConfiguration();
            config.loadFromString(serialized);
            ItemStack item = config.getItemStack("item");
            if (config.getKeys(false).equals(Set.of("item"))
                && item != null && item.getType() == material && item.getAmount() > 0) return item;
        } catch (InvalidConfigurationException | RuntimeException invalidSample) {
            return null;
        }
        return null;
    }

    private void loadLifetimePlayerTotals(Connection conn) throws SQLException {
        try (var statement = conn.createStatement();
             var rows = statement.executeQuery("SELECT uuid, amount FROM " + PLAYER_LIFETIME_TABLE + " WHERE amount > 0")) {
            while (rows.next()) {
                try {
                    lifetimePlayerTotals.put(UUID.fromString(rows.getString(1)), rows.getLong(2));
                } catch (IllegalArgumentException invalidUuid) {
                    plugin.getLogger().warning("Skipping a lifetime deposit total with an invalid player UUID.");
                }
            }
        }
    }

    public int getAmount(UUID uuid, String material) {
        return getAmount(resolveConfiguredStorageMode(), resolvePlayerWorldGroup(uuid), uuid, material);
    }

    NetworkedBins networkedBins() {
        return networkedBins;
    }

    NetworkedBins.Bin networkBin(UUID uuid, String material) {
        return new NetworkedBins.Bin(sanitizeWorldGroupName(resolvePlayerWorldGroup(uuid)), resolveConfiguredStorageMode(), material);
    }

    int getBinAmount(UUID uuid, String material) {
        return networkedBins.available(uuid, networkBin(uuid, material));
    }

    DurableTransfers.Result transfer(UUID player, String material, int requested, int bindingSlot, String context,
                                     IntUnaryOperator effect) {
        return transfer(player, networkBin(player, material), requested, bindingSlot, context, effect);
    }

    DurableTransfers.Result transfer(UUID player, NetworkedBins.Bin bin, int requested, int bindingSlot, String context,
                                     IntUnaryOperator effect) {
        return transfer(player, bin, requested, bindingSlot, context, effect, null, null, null);
    }

    DurableTransfers.Result transfer(Player player, String material, int requested, int bindingSlot, String context,
                                     IntUnaryOperator effect) {
        return transfer(player, networkBin(player.getUniqueId(), material), requested, bindingSlot, context, effect);
    }

    DurableTransfers.Result transfer(Player player, NetworkedBins.Bin bin, int requested, int bindingSlot, String context,
                                     IntUnaryOperator effect) {
        return transfer(player.getUniqueId(), bin, requested, bindingSlot, context, effect, null, player, null);
    }

    DurableTransfers.Result pickup(Player player, String material, int requested, String context,
                                   IntUnaryOperator effect, Item ground, boolean fromInventory) {
        UUID owner = player.getUniqueId();
        return transfer(owner, networkBin(owner, material), requested, -1, context, effect, null,
            fromInventory ? player : null, ground);
    }

    DurableTransfers.Result transferAdmin(AdminScope scope, UUID target, String material, int requested, int bindingSlot,
                                          AdminActor actor, IntUnaryOperator effect) {
        if (adminEditStatus(scope, target, material) != AdminStatus.APPLIED) return DurableTransfers.Result.unavailable();
        var bin = new NetworkedBins.Bin(scope.worldGroup(), scope.mode(), material);
        var audit = new TransferOutbox.AdminAudit(actor, System.currentTimeMillis());
        String context = (requested < 0 ? "admin withdrawal by " : "admin offer by ") + actor.uuid();
        return transfer(target, bin, requested, bindingSlot, context, effect, audit,
            saves == null ? null : saves.player(actor.uuid()), null);
    }

    DurableTransfers.Result recordNodeBinding(AdminScope scope, UUID target, int slot, Material material, AdminActor actor) {
        if (!org.bukkit.Bukkit.isPrimaryThread()) throw new IllegalStateException("Nexus binding edit off server thread");
        if (!(plugin instanceof NexusPlugin nexus) || databaseExecutor.isShutdown()
            || reservedNetworkLayouts.contains(new NodeLayout(scope.worldGroup(), target))) return DurableTransfers.Result.unavailable();
        var tracking = nexus.getNexusTrackingManager();
        var check = tracking.validateBinding(this, scope, target, slot, material, actor != null);
        if (!check.allowed()) return DurableTransfers.Result.unavailable();
        if (!check.changed()) return DurableTransfers.Result.unchanged();

        boolean clearing = material == null;
        String name = clearing ? tracking.bindingSnapshot(scope.worldGroup(), target).bindings().get(slot) : material.name();
        var bin = new NetworkedBins.Bin(scope.worldGroup(), scope.mode(), name);
        var audit = actor == null ? null : new TransferOutbox.AdminAudit(actor, System.currentTimeMillis());
        String context = clearing ? TransferOutbox.CLEAR_NODE_CONTEXT : "node binding edit";
        var entry = transferOutbox.entry(target, bin, null, 0, 0, slot, context, audit);
        return transfers.record(entry, this::publishTransfer);
    }

    private DurableTransfers.Result transfer(UUID player, NetworkedBins.Bin bin, int requested, int bindingSlot,
                                             String context, IntUnaryOperator effect, TransferOutbox.AdminAudit audit,
                                             Player source, Item ground) {
        if (!org.bukkit.Bukkit.isPrimaryThread()) throw new IllegalStateException("Nexus inventory transfer off server thread");
        UsePool pool = usePool(player, bin);
        if (databaseExecutor.isShutdown() || !transfers.accepting() || reservedUses.containsKey(pool)
            || changingNetworks.contains(pool)
            || (bindingSlot >= 0 && reservedNetworkLayouts.contains(new NodeLayout(bin.worldGroup(), player)))) {
            return DurableTransfers.Result.unavailable();
        }
        if (bindingSlot >= 0 && plugin instanceof NexusPlugin nexus) {
            Material material = Material.matchMaterial(bin.material());
            if (material == null) return DurableTransfers.Result.unavailable();
            var scope = new AdminScope(bin.worldGroup(), bin.mode());
            var check = nexus.getNexusTrackingManager().validateBinding(this, scope, player, bindingSlot,
                material, false);
            if (!check.allowed()) return DurableTransfers.Result.unavailable();
            if (!check.changed()) bindingSlot = -1;
        }
        int previous = networkedBins.own(player, bin);
        int change = requested >= 0
            ? (int) Math.min(requested, (long) Integer.MAX_VALUE - previous)
            : -(int) Math.min(-(long) requested, networkedBins.available(player, bin));
        if (change == 0 && bindingSlot < 0) return DurableTransfers.Result.unchanged();
        if (source != null && change != 0) {
            int count = source.getInventory().all(Material.valueOf(bin.material())).values().stream()
                .mapToInt(ItemStack::getAmount).sum();
            var cursor = source.getItemOnCursor();
            context += " inventory-before=" + count + " cursor=" + cursor.getType() + "x" + cursor.getAmount();
        }
        var entry = transferOutbox.entry(player, bin, networkedBins.networkId(player, bin), previous + change,
            change, bindingSlot, context, audit);
        if (change == 0) return transfers.record(entry, this::publishTransfer);
        if (source == null && ground == null) return transfers.apply(entry, effect, this::publishTransfer);
        if (ground == null) return transfers.applyInventory(entry, effect, this::publishTransfer,
            () -> saves.inventory(source.getUniqueId()));
        return transfers.apply(entry, effect, this::publishTransfer, () -> {
            if (source != null) saves.inventory(source.getUniqueId());
            return saves.item(ground, MinecraftSaves.Cause.PICKUP);
        });
    }

    DurableTransfers.Observation reserveCraftUpgrade(String group, UUID player, int slots, String token) {
        if (databaseExecutor.isShutdown()) return null;
        return transfers.observe(transferOutbox.craftUpgrade(player, sanitizeWorldGroupName(group), slots, token));
    }

    DurableTransfers.Result settleCraftUpgrade(DurableTransfers.Observation attempt, boolean delivered) {
        return settleCraftUpgrade(attempt, delivered, null);
    }

    DurableTransfers.Result settleCraftUpgrade(DurableTransfers.Observation attempt, boolean delivered, Item droppedItem) {
        return transfers.finish(attempt, delivered ? 1 : 0, entry -> {
            if (entry.change() == 0) return;
            NodeLayout key = upgradeCacheKey(entry.bin().worldGroup(), entry.player());
            upgradeSlotsCache.put(key, entry.balance());
            slotRevisions.merge(key, 1L, Long::sum);
        }, saves == null ? null : () -> {
            saves.inventory(attempt.plan().player());
            return droppedItem == null ? CompletableFuture.completedFuture(null) : saves.item(droppedItem, MinecraftSaves.Cause.CRAFT_DROP);
        });
    }

    void leaveCraftUpgradeUnconfirmed(DurableTransfers.Observation attempt) {
        transfers.leaveUnconfirmed(attempt);
    }

    record PlacementLedger(NetworkedBins.Bin bin, UUID network) {}

    PlacementLedger placementLedger(UUID player, String group, TrackingMode mode, Material material) {
        var bin = new NetworkedBins.Bin(sanitizeWorldGroupName(group), mode, material.name());
        return new PlacementLedger(bin, networkedBins.networkId(player, bin));
    }

    int placementAmount(UUID player, PlacementLedger ledger) {
        return matchesPlacementLedger(player, ledger) ? networkedBins.available(player, ledger.bin()) : 0;
    }

    private boolean matchesPlacementLedger(UUID player, PlacementLedger ledger) {
        return java.util.Objects.equals(ledger.network(), networkedBins.networkId(player, ledger.bin()));
    }

    DurableTransfers.Observation reservePlacementUse(UUID player, PlacementLedger ledger, String context) {
        return reservePlacementUse(player, ledger, context, null);
    }

    DurableTransfers.Observation reservePlacementUse(UUID player, PlacementLedger ledger, String context, Location target) {
        var bin = ledger.bin();
        UsePool pool = new UsePool(ledger.network() == null ? player : ledger.network(), bin);
        if (databaseExecutor.isShutdown() || reservedUses.containsKey(pool) || changingNetworks.contains(pool)
            || placementAmount(player, ledger) < 1) return null;
        int remaining = networkedBins.own(player, bin) - 1;
        if (saves != null && target == null) target = saves.player(player).getLocation();
        World world = target == null ? null : target.getWorld();
        if (world != null) context += " world=" + world.getUID();
        var entry = transferOutbox.entry(player, bin, ledger.network(), remaining, -1, -1, context);
        var reservation = transfers.observe(entry);
        if (reservation != null && world != null) placementTargets.put(reservation, target);
        if (reservation != null) reservedUses.put(pool, reservation);
        return reservation;
    }

    DurableTransfers.Result settlePlacementUse(DurableTransfers.Observation reservation, boolean used) {
        return settlePlacementUse(reservation, used, null, List.of());
    }

    DurableTransfers.Result settlePlacementUse(DurableTransfers.Observation reservation, boolean used,
                                                Item drop, List<Location> blocks) {
        var plan = reservation.plan();
        UsePool pool = new UsePool(plan.network() == null ? plan.player() : plan.network(), plan.bin());
        if (!reservedUses.remove(pool, reservation)) throw new IllegalStateException("Missing Nexus placement reservation");
        Location target = placementTargets.remove(reservation);
        return transfers.finish(reservation, used ? 1 : 0, this::publishTransfer,
            saves == null ? null : () -> drop != null ? saves.item(drop, MinecraftSaves.Cause.DROP)
                : saves.blocks(blocks.isEmpty() ? List.of(target) : blocks));
    }

    private UsePool usePool(UUID player, NetworkedBins.Bin bin) {
        UUID network = networkedBins.networkId(player, bin);
        return new UsePool(network == null ? player : network, bin);
    }

    private void publishTransfer(TransferOutbox.Entry entry) {
        var bin = entry.bin();
        UUID player = entry.player();
        if (entry.change() != 0) {
            putBalance(ledgerKey(bin.mode(), bin.worldGroup(), player), bin.material(), entry.balance());
            markStockChanged(bin.mode(), bin.worldGroup(), player);
        }
        if (entry.change() > 0 && entry.adminAudit() == null) lifetimePlayerTotals.merge(player, (long) entry.change(), Long::sum);
        if (entry.bindingSlot() >= 0 && plugin instanceof NexusPlugin nexus) {
            nexus.getNexusTrackingManager().publishTransferBinding(bin.worldGroup(), player, entry.bindingSlot(), entry.bindingMaterial());
        }
        if (entry.network() != null && entry.change() != 0) {
            networkedBins.publishTransfer(player, bin, entry.change());
        } else if (entry.change() != 0 || entry.bindingSlot() >= 0) {
            networkDisplaysChanged(List.of(player), bin.material());
        }
        if ((entry.change() > 0 || entry.adminAudit() != null && entry.change() < 0) && isLiveStorageMode(bin.mode())) {
            notifyStorageChanged(player, bin.worldGroup(), bin.material(), entry.change());
        }
    }

    void networkDisplaysChanged(Collection<UUID> players, String material) {
        if (plugin instanceof NexusPlugin nexusPlugin) nexusPlugin.updateNetworkedBinDisplays(players, material);
    }

    private void stockDisplayChanged(UUID owner, NetworkedBins.Bin bin) {
        var members = networkedBins.members(owner, bin);
        networkDisplaysChanged(members.isEmpty() ? List.of(owner) : members, bin.material());
    }

    void networkMembershipChanged(List<UUID> players, NetworkedBins.Bin bin) {
        networkDisplaysChanged(players, bin.material());
        if (plugin instanceof NexusPlugin nexusPlugin) {
            for (UUID id : players) {
                var player = plugin.getServer().getPlayer(id);
                if (player != null) nexusPlugin.getNetworkedBinsGUI().refreshOpenMembership(player);
            }
        }
    }

    public int getAmount(NexusTrackingManager.TrackingMode mode, String worldGroup, UUID uuid, String material) {
        if (uuid == null || material == null) return 0;
        return balances.getOrDefault(ledgerKey(mode, worldGroup, uuid), Map.of()).getOrDefault(material, 0);
    }

    public void setAmount(NexusTrackingManager.TrackingMode mode, String worldGroup, UUID uuid, String material, int amount) {
        setAmount(mode, worldGroup, uuid, material, amount, false);
    }

    private void setAmount(NexusTrackingManager.TrackingMode mode, String worldGroup, UUID uuid, String material, int amount,
                           boolean countDeposit) {
        if (uuid == null || material == null) return;
        writeAmount(mode, worldGroup, uuid, material, Math.max(0, amount), countDeposit);
    }

    private void writeAmount(NexusTrackingManager.TrackingMode mode, String worldGroup, UUID uuid, String material, int newAmount,
                             boolean countDeposit) {
        String worldGroupKey = sanitizeWorldGroupName(worldGroup);

        LedgerKey key = ledgerKey(mode, worldGroupKey, uuid);
        int prev = balances.getOrDefault(key, Map.of()).getOrDefault(material, 0);
        if (prev == newAmount) return;

        putBalance(key, material, newAmount);
        stockRevisions.merge(key, 1L, Long::sum);
        int delta = (int) Math.clamp((long) newAmount - prev, Integer.MIN_VALUE, Integer.MAX_VALUE);
        int deposited = countDeposit ? Math.max(0, delta) : 0;
        if (deposited > 0) lifetimePlayerTotals.merge(uuid, (long) deposited, Long::sum);
        enqueueSqlUpsert(mode, worldGroupKey, uuid, material, newAmount, deposited);
        if (isLiveStorageMode(mode) && plugin instanceof NexusPlugin) {
            stockDisplayChanged(uuid, new NetworkedBins.Bin(worldGroupKey, mode, material));
        }

        // Notify plugin (best-effort) so UI (action bar) can refresh.
        try {
            if (plugin instanceof NexusPlugin && isLiveStorageMode(mode)) {
                ((NexusPlugin) plugin).onStorageAmountChanged(uuid, worldGroupKey, material, delta);
            }
        } catch (Throwable ignored) {
        }
    }

    public void addAmount(NexusTrackingManager.TrackingMode mode, String worldGroup, UUID uuid, String material, int amount) {
        if (uuid == null || material == null) return;
        int previous = getAmount(mode, worldGroup, uuid, material);
        int updated = (int) Math.clamp((long) previous + amount, Math.min(0, previous), Integer.MAX_VALUE);
        writeAmount(mode, worldGroup, uuid, material, updated, false);
    }

    /**
     * Admin/utility method: returns all stored materials for the player with amount > 0.
     */
    public Map<String, Integer> getAllNonZeroAmounts(NexusTrackingManager.TrackingMode mode, String worldGroup, UUID uuid) {
        if (uuid == null) return Map.of();
        Map<String, Integer> amounts = scopedBalances(mode, worldGroup, uuid);
        amounts.values().removeIf(amount -> amount < 0);
        return amounts;
    }

    Map<String, Integer> scopedBalances(TrackingMode mode, String worldGroup, UUID target) {
        return new HashMap<>(balances.getOrDefault(ledgerKey(mode, worldGroup, target), Map.of()));
    }

    private void putBalance(LedgerKey key, String material, int amount) {
        if (amount == 0) {
            balances.computeIfPresent(key, (scope, entries) -> {
                entries.remove(material);
                return entries.isEmpty() ? null : entries;
            });
        } else {
            balances.compute(key, (scope, current) -> {
                var entries = current == null ? new ConcurrentHashMap<String, Integer>() : current;
                entries.put(material, amount);
                return entries;
            });
        }
    }

    private void markStockChanged(TrackingMode mode, String worldGroup, UUID target) {
        stockRevisions.merge(ledgerKey(mode, worldGroup, target), 1L, Long::sum);
    }

    public int getUpgradedSlots(UUID uuid) {
        return getUpgradedSlots(resolvePlayerWorldGroup(uuid), uuid);
    }

    public int getUpgradedSlots(String worldGroup, UUID uuid) {
        if (uuid == null) return 0;
        return upgradeSlotsCache.getOrDefault(upgradeCacheKey(worldGroup, uuid), 0);
    }

    boolean importLegacySlots(String worldGroup, UUID uuid, int slots) {
        String group = sanitizeWorldGroupName(worldGroup);
        String id = uuid.toString();
        NodeLayout key = upgradeCacheKey(group, uuid);
        if (upgradeSlotsCache.containsKey(key)) return true;
        // The writer can wait for server-thread validation during a network or transfer operation.
        if (transfers.hasPending() || !changingNetworks.isEmpty()) return false;
        try {
            CompletableFuture.runAsync(() -> inAdminTransaction(conn -> writeUpgrade(conn, group, id, slots, false)),
                databaseExecutor).join();
        } catch (CompletionException | RejectedExecutionException e) {
            plugin.getLogger().warning("Could not import legacy Nexus capacity for " + id + ": " + e.getMessage());
            return false;
        }
        upgradeSlotsCache.put(key, slots);
        slotRevisions.merge(key, 1L, Long::sum);
        return true;
    }

    /**
     * Persist upgrades monotonically (never decreases).
     */
    public void setUpgradedSlotsMax(UUID uuid, int slots) {
        setUpgradedSlotsMax(resolvePlayerWorldGroup(uuid), uuid, slots);
    }

    public void setUpgradedSlotsMax(String worldGroup, UUID uuid, int slots) {
        if (uuid == null) return;
        int clamped = Math.max(0, slots);

        String uuidStr = uuid.toString();
        String worldGroupKey = sanitizeWorldGroupName(worldGroup);
        NodeLayout key = upgradeCacheKey(worldGroupKey, uuid);
        int current = upgradeSlotsCache.getOrDefault(key, 0);
        if (clamped <= current) return;

        upgradeSlotsCache.put(key, clamped);
        slotRevisions.merge(key, 1L, Long::sum);
        enqueueSqlUpsertUpgrade(worldGroupKey, uuidStr, clamped);
    }

    /**
     * Admin/utility method: persist unlocked slots exactly (can decrease).
     */
    public void setUpgradedSlotsExact(UUID uuid, int slots) {
        setUpgradedSlotsExact(resolvePlayerWorldGroup(uuid), uuid, slots);
    }

    public void setUpgradedSlotsExact(String worldGroup, UUID uuid, int slots) {
        if (uuid == null) return;
        int clamped = Math.max(0, slots);
        String uuidStr = uuid.toString();
        String worldGroupKey = sanitizeWorldGroupName(worldGroup);
        NodeLayout key = upgradeCacheKey(worldGroupKey, uuid);
        int current = upgradeSlotsCache.getOrDefault(key, 0);
        if (current == clamped) return;

        upgradeSlotsCache.put(key, clamped);
        slotRevisions.merge(key, 1L, Long::sum);
        enqueueSqlUpsertUpgrade(worldGroupKey, uuidStr, clamped);
    }

    public boolean isCullOverflowEnabled(UUID uuid) {
        if (uuid == null) return false;
        return cullOverflowCache.getOrDefault(uuid.toString(), false);
    }

    public void setCullOverflowEnabled(UUID uuid, boolean enabled) {
        if (uuid == null) return;
        String uuidStr = uuid.toString();
        Boolean current = cullOverflowCache.get(uuidStr);
        if (current != null && current == enabled) return;

        cullOverflowCache.put(uuidStr, enabled);
        enqueueSqlUpsertCullOverflow(uuidStr, enabled);
    }

    public boolean isSoundEffectsEnabled(UUID uuid) {
        if (uuid == null) return true;
        return soundEffectsCache.getOrDefault(uuid.toString(), true);
    }

    public void setSoundEffectsEnabled(UUID uuid, boolean enabled) {
        if (uuid == null) return;
        String uuidStr = uuid.toString();
        Boolean current = soundEffectsCache.get(uuidStr);
        if (current != null && current == enabled) return;

        soundEffectsCache.put(uuidStr, enabled);
        enqueueSqlUpsertSoundEffects(uuidStr, enabled);
    }

    TrashFilterEntry getTrashFilterEntry(UUID player, int slot) {
        PlayerFilter filter = trashFilterCache.get(player);
        return filter == null ? null : filter.slots.get(slot);
    }

    int lastTrashFilterSlot(UUID player) {
        PlayerFilter filter = trashFilterCache.get(player);
        return filter == null ? -1 : java.util.Collections.max(filter.slots.keySet());
    }

    boolean matchesTrashFilter(UUID player, ItemStack item) {
        PlayerFilter filter = trashFilterCache.get(player);
        return filter != null && item != null && filter.matches(item);
    }

    boolean isTrashFilterWritePending(UUID player) {
        return trashFilterWrites.containsKey(player) || filterCustody.blocksEdit(player);
    }

    boolean isTrashFilterRecoveryPending(UUID player) {
        return !trashFilterWrites.containsKey(player) && filterCustody.blocksEdit(player);
    }

    List<VoidFilterCustody.Entry> trashFilterReturns(UUID player) {
        return filterCustody.returns(player);
    }

    VoidFilterCustody.Entry trashFilterReturn(UUID id) {
        var entry = id == null ? null : filterCustody.entry(id);
        return entry != null && entry.state() == State.RETURN ? entry : null;
    }

    ItemStack trashFilterReturnItem(VoidFilterCustody.Entry entry) {
        var item = loadTrashFilterItem(Material.matchMaterial(entry.material()), entry.serialized());
        if (item != null) item.setAmount(entry.amount());
        return item;
    }

    int deliverTrashFilterReturn(VoidFilterCustody.Entry entry, IntUnaryOperator deliver) {
        if (trashFilterReturn(entry.id()) != entry) return 0;
        try {
            filterCustody.save(entry.withState(State.DELIVERING));
            int moved = deliver.applyAsInt(entry.amount());
            if (moved > 0 && saves != null) saves.inventory(entry.player());
            filterCustody.finishDelivery(entry, moved);
            return moved;
        } catch (IOException | RuntimeException failure) {
            warnFilterCustody(entry, failure);
            return 0;
        }
    }

    TrashFilterWrite changeTrashFilter(UUID player, int slot, TrashFilterEntry expected, ItemStack sample,
                                       Runnable takeOffer, Executor main) {
        var write = new TrashFilterWrite();
        if (isTrashFilterWritePending(player) || getTrashFilterEntry(player, slot) != expected
            || (sample == null && expected == null)
            || (sample != null && (expected != null && expected.isActive() || matchesTrashFilter(player, sample)))) {
            write.completion.complete(TrashFilterResult.CONFLICT);
            return write;
        }

        String serialized = null;
        TrashFilterEntry replacement = null;
        if (sample != null) {
            try {
                // Bukkit serialization and exact sample validation belong on the server thread.
                YamlConfiguration config = new YamlConfiguration();
                config.set("item", sample);
                serialized = config.saveToString();
                ItemStack saved = loadTrashFilterItem(sample.getType(), serialized);
                if (saved != null && saved.getAmount() == sample.getAmount() && saved.isSimilar(sample)) {
                    replacement = new TrashFilterEntry(saved.getType().name(), saved, serialized.getBytes(StandardCharsets.UTF_8));
                }
            } catch (RuntimeException e) {
                plugin.getLogger().warning("Could not serialize Void Filter sample: " + e.getMessage());
            }
            if (replacement == null) {
                write.completion.complete(TrashFilterResult.FAILED);
                return write;
            }
        }

        var committedEntry = replacement;
        String storedSample = serialized;
        ItemStack returning = sample == null ? expected.sample() : sample;
        String custodySample = returning == null ? "" : sample != null ? serialized
            : new String(expected.storedSample(), StandardCharsets.UTF_8);
        write.custody = new VoidFilterCustody.Entry(UUID.randomUUID(), player, sample != null,
            returning == null ? expected.materialName() : returning.getType().name(), custodySample,
            returning == null ? 0 : returning.getAmount(), State.RESERVED);
        try {
            if (sample != null) {
                filterCustody.save(write.custody.withState(State.TAKING_OFFER));
                takeOffer.run();
                if (saves != null) saves.inventory(player);
            }
            filterCustody.save(write.custody);
        } catch (IOException | RuntimeException failure) {
            warnFilterCustody(write.custody, failure);
            write.completion.complete(filterCustody.entry(write.custody.id()) == null
                ? TrashFilterResult.FAILED : TrashFilterResult.UNCONFIRMED);
            return write;
        }
        trashFilterWrites.put(player, write);
        write.completion.thenRun(() -> trashFilterWrites.remove(player, write));
        try {
            databaseExecutor.execute(() -> {
                TrashFilterResult saved = persistTrashFilterChange(player, slot, expected, committedEntry, storedSample, write);
                // Cancellation owns custody if it won before the writer could commit or report a failure.
                write.phase.compareAndSet(TrashFilterWrite.Phase.PENDING, TrashFilterWrite.Phase.COMMITTING);
                if (write.phase.get() == TrashFilterWrite.Phase.CANCELLED) return;
                TrashFilterResult result = finishFilterCustody(write.custody, saved);
                if (!write.completion.isDone()) {
                    try {
                        main.execute(() -> {
                            if (result == TrashFilterResult.COMMITTED) publishTrashFilterChange(player, slot, committedEntry);
                            write.completion.complete(result);
                        });
                    } catch (RuntimeException schedulerStopped) {
                        if (plugin.isEnabled()) {
                            plugin.getLogger().warning("Could not publish Void Filter write: " + schedulerStopped.getMessage());
                        }
                    }
                }
            });
        } catch (RejectedExecutionException shutdown) {
            write.completion.complete(finishFilterCustody(write.custody, TrashFilterResult.FAILED));
        }
        return write;
    }

    private TrashFilterResult finishFilterCustody(VoidFilterCustody.Entry entry, TrashFilterResult result) {
        if (result == TrashFilterResult.UNCONFIRMED) return result;
        try {
            filterCustody.finishEdit(entry, result == TrashFilterResult.COMMITTED);
        } catch (IOException failure) {
            warnFilterCustody(entry, failure);
            // The SQL result is known. Keep the journal and block the next edit until recovery.
        }
        return result;
    }

    private void warnFilterCustody(VoidFilterCustody.Entry entry, Exception failure) {
        var saved = filterCustody.entry(entry.id());
        plugin.getLogger().warning("Void Filter custody could not advance for " + VoidFilterCustody.describe(saved == null ? entry : saved)
            + ". " + (saved != null && VoidFilterCustody.unconfirmed(saved) ? "Reconcile with TransferRecovery. " : "")
            + failure.getMessage());
    }

    private TrashFilterResult persistTrashFilterChange(UUID player, int slot, TrashFilterEntry expected,
                                                       TrashFilterEntry replacement, String serialized, TrashFilterWrite write) {
        if (write.phase.get() == TrashFilterWrite.Phase.CANCELLED) return TrashFilterResult.CANCELLED;
        // Compare the stored sample byte for byte, including inactive rows and NULL samples.
        String condition = expected == null ? "" : " AND material=? AND " + (expected.storedSample() == null
            ? "item_stack IS NULL" : database.isRemote() ? "CAST(item_stack AS BINARY)=?" : "CAST(item_stack AS BLOB)=?");
        String sql;
        if (replacement == null) {
            sql = "DELETE FROM nexus_trash_filter WHERE uuid=? AND slot=?" + condition;
        } else if (expected == null) {
            sql = "INSERT INTO nexus_trash_filter(material, item_stack, uuid, slot) VALUES(?,?,?,?)";
        } else {
            sql = "UPDATE nexus_trash_filter SET material=?, item_stack=? WHERE uuid=? AND slot=?" + condition;
        }

        var committing = write.custody.withState(State.COMMITTING);
        try {
            return databaseExecutor.query(conn -> {
                if (!database.isRemote()) TransferPersistence.configureSqliteTransaction(conn);
                conn.setAutoCommit(false);
                try (PreparedStatement statement = conn.prepareStatement(sql)) {
                    int parameter = 1;
                    if (replacement != null) {
                        statement.setString(parameter++, replacement.materialName());
                        statement.setString(parameter++, serialized);
                    }
                    statement.setString(parameter++, player.toString());
                    statement.setInt(parameter++, slot);
                    if (expected != null) {
                        statement.setString(parameter++, expected.materialName());
                        if (expected.storedSample() != null) statement.setBytes(parameter, expected.storedSample());
                    }
                    if (statement.executeUpdate() != 1) {
                        conn.rollback();
                        return TrashFilterResult.CONFLICT;
                    }
                }
                if (!write.phase.compareAndSet(TrashFilterWrite.Phase.PENDING, TrashFilterWrite.Phase.COMMITTING)) {
                    conn.rollback();
                    return TrashFilterResult.CANCELLED;
                }
                filterCustody.save(committing);
                VoidFilterCustody.recordCommit(conn, database, committing);
                conn.commit();
                return TrashFilterResult.COMMITTED;
            });
        } catch (Exception failure) {
            plugin.getLogger().warning("Database Void Filter write failed: " + failure.getMessage());
            if (filterCustody.entry(committing.id()) != committing) return TrashFilterResult.FAILED;
            try {
                return databaseExecutor.query(conn -> VoidFilterCustody.wasCommitted(conn, database, committing))
                    ? TrashFilterResult.COMMITTED : TrashFilterResult.FAILED;
            } catch (SQLException | RuntimeException reconnection) {
                warnFilterCustody(committing, reconnection);
                return TrashFilterResult.UNCONFIRMED;
            }
        }
    }

    private void publishTrashFilterChange(UUID player, int slot, TrashFilterEntry entry) {
        if (entry != null) {
            trashFilterCache.computeIfAbsent(player, id -> new PlayerFilter()).set(slot, entry);
            return;
        }
        PlayerFilter filter = trashFilterCache.get(player);
        if (filter == null) return;
        filter.set(slot, null);
        if (filter.slots.isEmpty()) trashFilterCache.remove(player);
    }

    enum AdminStatus {
        APPLIED(""),
        LINKED("Have the affected player leave their linked Nodes through Node Networking and let the network settle before retrying."),
        UNSETTLED("This ledger has an unsettled negative balance. Resolve that debt before retrying."),
        BUSY("A Nexus transfer is still pending. Try again once it has finished."),
        STALE("The ledger changed. Review a fresh preview."),
        EMPTY_SOURCE("The server ledger has no eligible blocks to merge."),
        FAILED("The ledger edit could not be committed. Check the server log.");

        final String message;

        AdminStatus(String message) {
            this.message = message;
        }
    }

    record AdminActor(UUID uuid, String name) {}

    record AdminResult(AdminStatus status, Map<String, Integer> deltas) {
        static AdminResult rejected(AdminStatus status) {
            return new AdminResult(status, Map.of());
        }
    }

    record AdminStock(AdminScope scope, long revision, Map<String, Integer> amounts) {}

    record AdminLayout(long slotRevision, int slots, NexusTrackingManager.BindingSnapshot bindings) {}

    record MergeSnapshot(UUID target, AdminStock source, AdminStock destination, AdminLayout layout) {}

    record MergePlan(MergeSnapshot snapshot, Map<String, Integer> copied, Map<String, Integer> destination,
                     Map<Integer, String> bindings, int slots) {}

    private record LayoutEdit(NexusTrackingManager tracking, AdminLayout before, int slots,
                              Map<Integer, String> bindings) {}

    private record AdminEdit(UUID target, AdminStock before, String material, Map<String, Integer> amounts,
                             AdminStock source, LayoutEdit layout, String action, AdminActor actor) {}

    private AdminStock adminStock(AdminScope scope, UUID target, String material) {
        Map<String, Integer> amounts;
        if (material == null) {
            amounts = scopedBalances(scope.mode(), scope.worldGroup(), target);
        } else {
            int amount = getAmount(scope.mode(), scope.worldGroup(), target, material);
            amounts = amount == 0 ? Map.of() : Map.of(material, amount);
        }
        long revision = stockRevisions.getOrDefault(ledgerKey(scope.mode(), scope.worldGroup(), target), 0L);
        return new AdminStock(scope, revision, Map.copyOf(amounts));
    }

    private AdminLayout adminLayout(NexusTrackingManager tracking, String group, UUID target) {
        long revision = slotRevisions.getOrDefault(upgradeCacheKey(group, target), 0L);
        return new AdminLayout(revision, getUpgradedSlots(group, target), tracking.bindingSnapshot(group, target));
    }

    AdminStatus commitNodeLayout(NexusTrackingManager tracking, AdminScope scope, UUID target,
                                 NexusTrackingManager.BindingSnapshot expected, int storedSlots,
                                 NexusTrackingManager.LayoutPlan plan, String action, AdminActor actor) {
        if (scope.mode() != TrackingMode.PLAYER || !plan.wouldHide().isEmpty()) return AdminStatus.STALE;
        var bindings = plan.bindings();
        AdminLayout before = adminLayout(tracking, scope.worldGroup(), target);
        if (!expected.equals(before.bindings())) return AdminStatus.STALE;
        // Do not join the writer while a network transaction may be waiting for server-thread validation.
        if (transfers.hasPending() || !changingNetworks.isEmpty()) return AdminStatus.BUSY;
        if (before.slots() == storedSlots && expected.bindings().equals(bindings)) return AdminStatus.APPLIED;
        var layout = new LayoutEdit(tracking, before, storedSlots, bindings);
        try {
            CompletableFuture.runAsync(() -> inAdminTransaction(conn -> {
                saveAdminLayout(conn, layout, target, scope.worldGroup());
                insertAdminAudit(conn, scope, target, action, null, storedSlots - before.slots(),
                    actor, System.currentTimeMillis());
            }), databaseExecutor).join();
        } catch (CompletionException | RejectedExecutionException e) {
            plugin.getLogger().warning("Could not commit Nexus node layout: " + e.getMessage());
            return AdminStatus.FAILED;
        }
        publishLayout(scope.worldGroup(), target, layout);
        return AdminStatus.APPLIED;
    }

    private void publishLayout(String group, UUID target, LayoutEdit layout) {
        NodeLayout key = upgradeCacheKey(group, target);
        upgradeSlotsCache.put(key, layout.slots());
        slotRevisions.merge(key, 1L, Long::sum);
        layout.tracking().publishAdminBindings(group, target, layout.bindings());
    }

    MergeSnapshot snapshotAdminMerge(NexusTrackingManager tracking, String group, UUID target) {
        return new MergeSnapshot(target, adminStock(new AdminScope(group, TrackingMode.SERVER), target, null),
            adminStock(new AdminScope(group, TrackingMode.PLAYER), target, null), adminLayout(tracking, group, target));
    }

    AdminStatus adminEditStatus(AdminScope scope, UUID target, String material) {
        if (!networkedBins.allowsAdminEdit(target, scope, material)) return AdminStatus.LINKED;
        if (material != null && getAmount(scope.mode(), scope.worldGroup(), target, material) < 0) {
            return AdminStatus.UNSETTLED;
        }
        return AdminStatus.APPLIED;
    }

    MergePlan previewAdminMerge(NexusTrackingManager tracking, String group, UUID target, int baseSlots,
                                Predicate<String> copyable, Predicate<String> bindable) {
        MergeSnapshot snapshot = snapshotAdminMerge(tracking, group, target);
        Map<String, Integer> copied = new TreeMap<>();
        snapshot.source().amounts().forEach((material, amount) -> {
            if (amount > 0 && copyable.test(material)) copied.put(material, amount);
        });
        Map<String, Integer> destination = new HashMap<>(snapshot.destination().amounts());
        destination.keySet().removeIf(copyable);
        destination.putAll(copied);
        Map<Integer, String> bindings = new HashMap<>();
        copied.keySet().stream().filter(bindable).forEachOrdered(material -> bindings.put(bindings.size(), material));
        return new MergePlan(snapshot, Map.copyOf(copied), Map.copyOf(destination), Map.copyOf(bindings),
            Math.max(baseSlots, bindings.size()));
    }

    AdminStatus adminMergeStatus(MergePlan plan) {
        MergeSnapshot snapshot = plan.snapshot();
        if (!networkedBins.allowsAdminEdit(snapshot.target(), snapshot.source().scope(), null)
            || !networkedBins.allowsAdminEdit(snapshot.target(), snapshot.destination().scope(), null)) {
            return AdminStatus.LINKED;
        }
        if (hasDebt(snapshot.source()) || hasDebt(snapshot.destination())) return AdminStatus.UNSETTLED;
        return plan.copied().isEmpty() ? AdminStatus.EMPTY_SOURCE : AdminStatus.APPLIED;
    }

    private boolean hasDebt(AdminStock stock) {
        return stock.amounts().values().stream().anyMatch(amount -> amount < 0);
    }

    AdminResult adjustAdminAmount(AdminScope scope, UUID target, String material, int value, boolean relative,
                                  String action, AdminActor actor) {
        AdminStock before = adminStock(scope, target, material);
        int previous = before.amounts().getOrDefault(material, 0);
        int next = (int) Math.clamp(relative ? (long) previous + value : value, 0, Integer.MAX_VALUE);
        return commitAdminEdit(new AdminEdit(target, before, material, Map.of(material, next),
            null, null, action, actor));
    }

    AdminResult resetAdminLedger(NexusTrackingManager tracking, AdminScope scope, UUID target, int baseSlots,
                                 AdminActor actor) {
        LayoutEdit layout = scope.mode() == TrackingMode.PLAYER
            ? new LayoutEdit(tracking, adminLayout(tracking, scope.worldGroup(), target), baseSlots, Map.of()) : null;
        return commitAdminEdit(new AdminEdit(target, adminStock(scope, target, null), null, Map.of(),
            null, layout, "RESET", actor));
    }

    AdminResult mergeAdminLedger(NexusTrackingManager tracking, MergePlan plan, AdminActor actor) {
        MergeSnapshot expected = plan.snapshot();
        UUID target = expected.target();
        String group = expected.destination().scope().worldGroup();
        if (!expected.equals(snapshotAdminMerge(tracking, group, target))) return AdminResult.rejected(AdminStatus.STALE);
        AdminStatus status = adminMergeStatus(plan);
        if (status != AdminStatus.APPLIED) return AdminResult.rejected(status);
        LayoutEdit layout = new LayoutEdit(tracking, expected.layout(), plan.slots(), plan.bindings());
        return commitAdminEdit(new AdminEdit(target, expected.destination(), null, plan.destination(), expected.source(),
            layout, "MERGE_SERVER_TO_PLAYER", actor));
    }

    static Map<String, Integer> adminDeltas(Map<String, Integer> before, Map<String, Integer> after) {
        Map<String, Integer> deltas = new TreeMap<>();
        before.forEach((material, amount) -> deltas.put(material, -amount));
        after.forEach((material, amount) -> deltas.merge(material, amount, Integer::sum));
        deltas.values().removeIf(delta -> delta == 0);
        return deltas;
    }

    // Admin commands run on the server thread. The shared writer orders their transaction after earlier ledger writes.
    private AdminResult commitAdminEdit(AdminEdit edit) {
        UUID target = edit.target();
        AdminScope scope = edit.before().scope();
        AdminStatus status = adminEditStatus(scope, target, edit.material());
        if (status == AdminStatus.APPLIED && edit.source() != null) {
            status = adminEditStatus(edit.source().scope(), target, null);
        }
        if (status != AdminStatus.APPLIED) return AdminResult.rejected(status);
        if (hasDebt(edit.before()) || (edit.source() != null && hasDebt(edit.source()))) {
            return AdminResult.rejected(AdminStatus.UNSETTLED);
        }
        if (transfers.hasPending() || !changingNetworks.isEmpty()) return AdminResult.rejected(AdminStatus.BUSY);

        Map<String, Integer> deltas = adminDeltas(edit.before().amounts(), edit.amounts());
        try {
            CompletableFuture.runAsync(() -> saveAdminEdit(edit, deltas), databaseExecutor).join();
        } catch (CompletionException | RejectedExecutionException e) {
            plugin.getLogger().warning("Could not commit Nexus admin edit: " + e.getMessage());
            return AdminResult.rejected(AdminStatus.FAILED);
        }

        String group = scope.worldGroup();
        LedgerKey key = ledgerKey(scope.mode(), group, target);
        deltas.forEach((material, delta) -> putBalance(key, material, edit.amounts().getOrDefault(material, 0)));
        if (!deltas.isEmpty()) markStockChanged(scope.mode(), group, target);
        if (edit.layout() != null) publishLayout(group, target, edit.layout());
        if (isLiveStorageMode(scope.mode())) {
            deltas.forEach((material, delta) -> {
                stockDisplayChanged(target, new NetworkedBins.Bin(group, scope.mode(), material));
                notifyStorageChanged(target, group, material, delta);
            });
        }
        return new AdminResult(AdminStatus.APPLIED, deltas);
    }

    private void saveAdminEdit(AdminEdit edit, Map<String, Integer> deltas) {
        inAdminTransaction(conn -> {
            verifyAdminStock(conn, edit.target(), edit.before(), edit.material());
            if (edit.source() != null) verifyAdminStock(conn, edit.target(), edit.source(), null);
            if (edit.layout() != null) saveAdminLayout(conn, edit.layout(), edit.target(), edit.before().scope().worldGroup());
            saveAdminBalances(conn, edit, deltas);
            saveAdminAudit(conn, edit, deltas);
        });
    }

    @FunctionalInterface
    private interface AdminTransaction {
        void write(Connection conn) throws SQLException;
    }

    private void inAdminTransaction(AdminTransaction operation) {
        try {
            databaseExecutor.update(conn -> {
                configureAdminTransaction(conn);
                conn.setAutoCommit(false);
                try {
                    operation.write(conn);
                    conn.commit();
                } catch (SQLException | RuntimeException failure) {
                    try {
                        conn.rollback();
                    } catch (SQLException rollback) {
                        failure.addSuppressed(rollback);
                    }
                    throw failure;
                }
            });
        } catch (SQLException failure) {
            throw new CompletionException(failure);
        }
    }

    private void configureAdminTransaction(Connection conn) throws SQLException {
        try (Statement sql = conn.createStatement()) {
            if (database.isRemote()) {
                try (ResultSet rows = sql.executeQuery("""
                    SELECT COUNT(*) FROM information_schema.tables
                    WHERE table_schema=DATABASE() AND engine='InnoDB'
                      AND table_name IN ('nexus_storage','nexus_tracked_items','nexus_network_members',
                                         'nexus_upgrades','nexus_admin_audit')
                    """)) {
                    if (!rows.next() || rows.getInt(1) != 5) throw new SQLException("Admin ledger tables must use InnoDB.");
                }
            } else {
                sql.execute("PRAGMA busy_timeout=5000");
                sql.execute("PRAGMA synchronous=FULL");
            }
        }
    }

    private String adminReadLock() {
        return database.isRemote() ? " FOR UPDATE" : "";
    }

    private void bindAdminScope(PreparedStatement sql, UUID target, AdminScope scope) throws SQLException {
        sql.setString(1, target.toString());
        sql.setString(2, storageModeKey(scope.mode()));
        sql.setString(3, scope.worldGroup());
    }

    private void verifyAdminStock(Connection conn, UUID target, AdminStock expected, String material)
        throws SQLException {
        AdminScope scope = expected.scope();
        String materialFilter = material == null ? "" : " AND material=?";
        try (PreparedStatement sql = conn.prepareStatement("SELECT 1 FROM nexus_network_members "
            + "WHERE player_uuid=? AND mode=? AND world_group=? AND active=1" + materialFilter + adminReadLock())) {
            bindAdminScope(sql, target, scope);
            // Network rows use the enum name while stock rows use the lower-case mode key.
            sql.setString(2, scope.mode().name());
            if (material != null) sql.setString(4, material);
            try (ResultSet rows = sql.executeQuery()) {
                if (rows.next()) throw new SQLException("The persisted ledger is linked to a Node Network.");
            }
        }
        Map<String, Integer> amounts = new HashMap<>();
        try (PreparedStatement sql = conn.prepareStatement("SELECT material, amount FROM nexus_storage "
            + "WHERE uuid=? AND mode=? AND world_group=?" + materialFilter + adminReadLock())) {
            bindAdminScope(sql, target, scope);
            if (material != null) sql.setString(4, material);
            try (ResultSet rows = sql.executeQuery()) {
                while (rows.next()) {
                    if (rows.getInt(2) != 0) amounts.put(rows.getString(1), rows.getInt(2));
                }
            }
        }
        if (!expected.amounts().equals(amounts)) throw new SQLException("Persisted balances differ from the scoped ledger.");
    }

    private void saveAdminBalances(Connection conn, AdminEdit edit, Map<String, Integer> deltas) throws SQLException {
        UUID target = edit.target();
        AdminScope scope = edit.before().scope();
        try (PreparedStatement upsert = prepareStockUpsert(conn);
             PreparedStatement delete = conn.prepareStatement("DELETE FROM nexus_storage "
                 + "WHERE uuid=? AND mode=? AND world_group=? AND material=?")) {
            for (String material : deltas.keySet()) {
                int amount = edit.amounts().getOrDefault(material, 0);
                if (amount == 0) {
                    bindAdminScope(delete, target, scope);
                    delete.setString(4, material);
                    delete.addBatch();
                } else {
                    bindStock(upsert, new NetworkedBins.Bin(scope.worldGroup(), scope.mode(), material), target, amount);
                    upsert.addBatch();
                }
            }
            delete.executeBatch();
            upsert.executeBatch();
        }
    }

    private void saveAdminLayout(Connection conn, LayoutEdit layout, UUID player, String group) throws SQLException {
        String target = player.toString();
        String key = " WHERE uuid=? AND world_group=?";
        try (PreparedStatement sql = conn.prepareStatement("SELECT slots FROM nexus_upgrades" + key + adminReadLock())) {
            sql.setString(1, target);
            sql.setString(2, group);
            try (ResultSet rows = sql.executeQuery()) {
                int slots = rows.next() ? Math.max(0, rows.getInt(1)) : 0;
                if (slots != layout.before().slots()) throw new SQLException("Persisted unlocked slots differ from the scoped ledger.");
            }
        }
        Map<Integer, String> bindings = new HashMap<>();
        try (PreparedStatement sql = conn.prepareStatement("SELECT slot, material FROM nexus_tracked_items" + key + adminReadLock())) {
            sql.setString(1, target);
            sql.setString(2, group);
            try (ResultSet rows = sql.executeQuery()) {
                while (rows.next()) bindings.put(rows.getInt(1), rows.getString(2));
            }
        }
        if (!bindings.equals(layout.before().bindings().bindings())) {
            throw new SQLException("Persisted node bindings differ from the scoped ledger.");
        }
        try (PreparedStatement sql = conn.prepareStatement("DELETE FROM nexus_tracked_items" + key)) {
            sql.setString(1, target);
            sql.setString(2, group);
            sql.executeUpdate();
        }
        try (PreparedStatement sql = conn.prepareStatement(
            "INSERT INTO nexus_tracked_items(uuid, world_group, slot, material) VALUES(?,?,?,?)")) {
            for (var entry : layout.bindings().entrySet()) {
                sql.setString(1, target);
                sql.setString(2, group);
                sql.setInt(3, entry.getKey());
                sql.setString(4, entry.getValue());
                sql.addBatch();
            }
            sql.executeBatch();
        }
        writeUpgrade(conn, group, target, layout.slots(), true);
    }

    private void saveAdminAudit(Connection conn, AdminEdit edit, Map<String, Integer> deltas) throws SQLException {
        AdminScope scope = edit.before().scope();
        UUID target = edit.target();
        AdminActor actor = edit.actor();
        long timestamp = System.currentTimeMillis();
        if (edit.material() != null) {
            insertAdminAudit(conn, scope, target, edit.action(), edit.material(),
                deltas.getOrDefault(edit.material(), 0), actor, timestamp);
            return;
        }

        boolean reset = "RESET".equals(edit.action());
        for (var entry : deltas.entrySet()) {
            insertAdminAudit(conn, scope, target, reset ? "RESET_MATERIAL" : edit.action(),
                entry.getKey(), entry.getValue(), actor, timestamp);
        }
        if (reset) {
            long total = deltas.values().stream().mapToLong(Integer::longValue).sum();
            insertAdminAudit(conn, scope, target, edit.action(), null,
                total < Integer.MIN_VALUE ? null : (int) total, actor, timestamp);
        }
        if (edit.layout() != null) {
            insertAdminAudit(conn, scope, target, edit.action() + "_SLOTS", null,
                edit.layout().slots() - edit.layout().before().slots(), actor, timestamp);
        }
    }

    static void insertAdminAudit(Connection conn, AdminScope scope, UUID target, String action, String material,
                                 Integer delta, AdminActor actor, long timestamp) throws SQLException {
        try (PreparedStatement sql = conn.prepareStatement(
            "INSERT INTO nexus_admin_audit(ts, actor_uuid, actor_name, target_uuid, action, material, delta, world_group, mode) "
            + "VALUES(?,?,?,?,?,?,?,?,?)")) {
            sql.setLong(1, timestamp);
            sql.setString(2, actor.uuid() == null ? null : actor.uuid().toString());
            sql.setString(3, actor.name());
            sql.setString(4, target.toString());
            sql.setString(5, action);
            sql.setString(6, material);
            if (delta == null) sql.setNull(7, java.sql.Types.INTEGER);
            else sql.setInt(7, delta);
            sql.setString(8, scope.worldGroup());
            sql.setString(9, storageModeKey(scope.mode()));
            sql.executeUpdate();
        }
    }

    public CompletableFuture<List<Map.Entry<UUID, Long>>> getTopTotals(int limit) {
        return getTopTotals(resolveConfiguredStorageMode(), limit);
    }

    public CompletableFuture<List<Map.Entry<UUID, Long>>> getTopTotals(TrackingMode mode, int limit) {
        // Read after queued writes without blocking the server thread.
        try {
            return CompletableFuture.supplyAsync(() -> readTopTotals(mode, limit), databaseExecutor);
        } catch (RejectedExecutionException e) {
            return CompletableFuture.failedFuture(e);
        }
    }

    private List<Map.Entry<UUID, Long>> readTopTotals(TrackingMode mode, int limit) {
        // Sum signed shares across all world groups before deciding who has a balance to rank.
        List<Map.Entry<UUID, Long>> totals = new ArrayList<>();
        try {
            databaseExecutor.update(connection -> {
                try (var query = connection.prepareStatement("""
                     SELECT uuid, SUM(amount) AS total
                     FROM nexus_storage
                     WHERE CASE WHEN LOWER(mode) = 'player' THEN 'player' ELSE 'server' END = ?
                     GROUP BY uuid
                     HAVING SUM(amount) > 0
                      """)) {
                    query.setString(1, storageModeKey(mode));
                    try (var rows = query.executeQuery()) {
                        while (rows.next()) {
                            try {
                                totals.add(Map.entry(UUID.fromString(rows.getString(1)), rows.getLong(2)));
                            } catch (IllegalArgumentException ignored) {
                                // Ignore invalid player UUIDs as in the balance cache.
                            }
                        }
                    }
                }
            });
        } catch (SQLException e) {
            throw new CompletionException(e);
        }
        return totals.stream()
            .sorted(LEADERBOARD_ORDER)
            .limit(limit > 0 ? limit : Long.MAX_VALUE)
            .toList();
    }

    public List<Map.Entry<UUID, Long>> getTopLifetimeDeposits(int limit) {
        return lifetimePlayerTotals.entrySet().stream()
            .map(entry -> Map.entry(entry.getKey(), entry.getValue()))
            .sorted(LEADERBOARD_ORDER)
            .limit(limit > 0 ? limit : Long.MAX_VALUE)
            .toList();
    }

    private void enqueueSqlUpsert(NexusTrackingManager.TrackingMode mode, String worldGroup, UUID uuid, String material,
                                  int amount, int deposited) {
        String uuidStr = uuid.toString();
        String modeKey = storageModeKey(mode);
        String worldGroupKey = sanitizeWorldGroupName(worldGroup);

        databaseExecutor.execute(() -> {
            try {
                databaseExecutor.update(conn -> {
                    if (deposited > 0) conn.setAutoCommit(false);
                    try (PreparedStatement ps = conn.prepareStatement(
                        "INSERT INTO nexus_storage(uuid, mode, world_group, material, amount) VALUES(?,?,?,?,?) " +
                            database.upsert("uuid, mode, world_group, material", "amount")
                    )) {
                        ps.setString(1, uuidStr);
                        ps.setString(2, modeKey);
                        ps.setString(3, worldGroupKey);
                        ps.setString(4, material);
                        ps.setInt(5, amount);
                        ps.executeUpdate();
                        if (deposited > 0) {
                            writeLifetimeDeposit(conn, uuidStr, deposited);
                            conn.commit();
                        }
                    } catch (SQLException e) {
                        if (deposited > 0) conn.rollback();
                        throw e;
                    }
                });
            } catch (SQLException e) {
                plugin.getLogger().warning("Database upsert failed: " + e.getMessage());
            }
        });
    }

    CompletableFuture<NetworkedBins.Result> saveNetworkChange(NetworkedBins.Change change, UUID actor,
                                                               NexusTrackingManager.NetworkBinding binding,
                                                               List<UUID> layoutPlayers, Executor main,
                                                               Supplier<Status> validate, Supplier<NetworkedBins.Result> publish) {
        var bin = change.bin();
        Set<UsePool> pools = new HashSet<>();
        for (UUID player : change.affected()) pools.add(usePool(player, bin));
        List<NodeLayout> layouts = bin.mode() == TrackingMode.PLAYER
            ? layoutPlayers.stream().map(player -> new NodeLayout(bin.worldGroup(), player)).toList() : List.of();
        if (databaseExecutor.isShutdown()) return NetworkedBins.rejected(Status.UNAVAILABLE);
        if (!transfers.accepting() || pools.stream().anyMatch(pool -> changingNetworks.contains(pool) || reservedUses.containsKey(pool))
            || layouts.stream().anyMatch(reservedNetworkLayouts::contains)) return NetworkedBins.rejected(Status.BUSY);
        changingNetworks.addAll(pools);
        reservedNetworkLayouts.addAll(layouts);

        // Use the same sequence and writer as P0-01. This operation needs no local outbox intent because
        // it has no inventory effect ahead of SQL. Reuse the token until an ambiguous commit is resolved.
        var token = transferOutbox.entry(actor, bin, change.network(), 0, 0, -1, "node network change");
        var completion = new CompletableFuture<NetworkedBins.Result>();
        try {
            databaseExecutor.execute(() -> {
                Status outcome = transfers.requiresReplay() ? Status.UNAVAILABLE
                    : persistNetworkChange(change, token, binding, main, validate);
                try {
                    main.execute(() -> {
                        changingNetworks.removeAll(pools);
                        reservedNetworkLayouts.removeAll(layouts);
                        if (outcome != Status.COMMITTED) {
                            completion.complete(NetworkedBins.Result.rejected(outcome));
                            return;
                        }
                        publishNetworkChange(change, actor, binding);
                        completion.complete(publish.get());
                        networkMembershipChanged(change.affected(), change.bin());
                    });
                } catch (RuntimeException schedulerStopped) {
                    // A committed change will be loaded from SQL on the next enable.
                    completion.completeExceptionally(schedulerStopped);
                }
            });
        } catch (RejectedExecutionException shutdown) {
            changingNetworks.removeAll(pools);
            reservedNetworkLayouts.removeAll(layouts);
            completion.complete(NetworkedBins.Result.rejected(Status.UNAVAILABLE));
        }
        return completion;
    }

    private static final class NetworkAttempt {
        private boolean claimed;
        private boolean committing;
    }

    private Status persistNetworkChange(NetworkedBins.Change change, TransferOutbox.Entry token,
                                        NexusTrackingManager.NetworkBinding binding, Executor main, Supplier<Status> validate) {
        boolean uncertain = false;
        while (!Thread.currentThread().isInterrupted()) {
            var attempt = new NetworkAttempt();
            try {
                return databaseExecutor.query(conn -> {
                    configureNetworkTransaction(conn);
                    conn.setAutoCommit(false);
                    if (!TransferPersistence.claim(conn, database.type(), token)) {
                        // The previous commit succeeded and the entire membership change is durable.
                        conn.rollback();
                        return Status.COMMITTED;
                    }
                    attempt.claimed = true;
                    if (!networkMembershipsMatch(conn, change)
                        || (binding != null && !binding.save(conn, database, change.bin(), token.player()))) {
                        conn.rollback();
                        return Status.CHANGED;
                    }
                    writeNetworkChange(conn, change);
                    Status authorized = verifyNetworkChange(main, validate);
                    if (authorized != Status.COMMITTED) {
                        conn.rollback();
                        return authorized;
                    }
                    attempt.committing = true;
                    conn.commit();
                    return Status.COMMITTED;
                });
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                return Status.UNAVAILABLE;
            } catch (SQLException | RuntimeException failure) {
                if (attempt.claimed) uncertain = false;
                if (!uncertain) {
                    plugin.getLogger().warning("Could not confirm Nexus Node Network membership: " + failure.getMessage());
                }
                uncertain |= attempt.committing;
                if (!uncertain) return Status.UNAVAILABLE;
                try {
                    Thread.sleep(1_000);
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    return Status.UNAVAILABLE;
                }
            }
        }
        return Status.UNAVAILABLE;
    }

    private static Status verifyNetworkChange(Executor main, Supplier<Status> validate)
        throws InterruptedException, SQLException {
        try {
            return CompletableFuture.supplyAsync(validate, main).get();
        } catch (ExecutionException failure) {
            throw new SQLException("Nexus Node Network validation failed", failure);
        }
    }

    private void configureNetworkTransaction(Connection conn) throws SQLException {
        if (database.isRemote()) {
            try (var statement = conn.createStatement();
                 var rows = statement.executeQuery("""
                     SELECT COUNT(*) FROM information_schema.tables
                     WHERE table_schema=DATABASE() AND engine='InnoDB'
                       AND table_name IN ('nexus_storage','nexus_tracked_items','nexus_network_members',
                                          'nexus_transfer_cursors','nexus_overdraft_notices')
                     """)) {
                if (!rows.next() || rows.getInt(1) != 5) throw new SQLException("Nexus network tables must use InnoDB.");
            }
        } else {
            TransferPersistence.configureSqliteTransaction(conn);
        }
    }

    private boolean networkMembershipsMatch(Connection conn, NetworkedBins.Change change) throws SQLException {
        var bin = change.bin();
        String playerColumn = database.isRemote() ? "active_player_uuid" : "player_uuid";
        try (var select = conn.prepareStatement("SELECT network_id FROM nexus_network_members WHERE " + playerColumn
            + "=? AND world_group=? AND mode=? AND material=? AND active=1" + adminReadLock())) {
            select.setString(2, bin.worldGroup());
            select.setString(3, bin.mode().name());
            select.setString(4, bin.material());
            for (UUID player : change.affected()) {
                select.setString(1, player.toString());
                try (var rows = select.executeQuery()) {
                    String actual = rows.next() ? rows.getString(1) : null;
                    if (!Objects.equals(actual, Objects.toString(change.expectedMemberships().get(player), null))) return false;
                }
            }
        }
        Map<UUID, Set<String>> expectedNetworks = new HashMap<>();
        change.expectedMemberships().forEach((player, network) ->
            expectedNetworks.computeIfAbsent(network, ignored -> new HashSet<>()).add(player.toString()));
        try (var select = conn.prepareStatement("SELECT player_uuid FROM nexus_network_members"
            + " WHERE network_id=? AND active=1" + adminReadLock())) {
            for (var entry : expectedNetworks.entrySet()) {
                select.setString(1, entry.getKey().toString());
                Set<String> actual = new HashSet<>();
                try (var rows = select.executeQuery()) {
                    while (rows.next()) actual.add(rows.getString(1));
                }
                if (!entry.getValue().equals(actual)) return false;
            }
        }
        return true;
    }

    private void writeNetworkChange(Connection conn, NetworkedBins.Change change) throws SQLException {
        var bin = change.bin();
        if (change.absorbed() != null) {
            try (var retire = conn.prepareStatement("UPDATE nexus_network_members SET active=0 WHERE network_id=? AND active=1")) {
                retire.setString(1, change.absorbed().toString());
                retire.executeUpdate();
            }
        }
        try (var update = conn.prepareStatement("""
                 UPDATE nexus_network_members SET active=? WHERE network_id=? AND player_uuid=?
                 """);
             var insert = conn.prepareStatement("""
                 INSERT INTO nexus_network_members (network_id, player_uuid, world_group, mode, material, active, deposited, withdrawn)
                 VALUES (?,?,?,?,?,1,0,0)
                 """)) {
            update.setInt(1, change.active() ? 1 : 0);
            update.setString(2, change.network().toString());
            insert.setString(1, change.network().toString());
            insert.setString(3, bin.worldGroup());
            insert.setString(4, bin.mode().name());
            insert.setString(5, bin.material());
            for (UUID player : change.players()) {
                update.setString(3, player.toString());
                if (update.executeUpdate() == 0) {
                    if (!change.active()) throw new SQLException("Missing Nexus membership during disconnect");
                    insert.setString(2, player.toString());
                    insert.executeUpdate();
                }
            }
        }
        if (change.absorbed() != null) combineNetworkActivity(conn, change);
        if (!change.balances().isEmpty()) {
            try (var stock = prepareStockUpsert(conn)) {
                for (var entry : change.balances().entrySet()) {
                    bindStock(stock, bin, entry.getKey(), entry.getValue());
                    stock.addBatch();
                }
                stock.executeBatch();
            }
        }
        if (!change.notices().isEmpty()) insertOverdraftNotices(conn, change.notices());
    }

    private void combineNetworkActivity(Connection conn, NetworkedBins.Change change) throws SQLException {
        var bin = change.bin();
        // Former members can rejoin the combined network. Carry their history without activating them.
        try (var select = conn.prepareStatement("""
                 SELECT player_uuid, deposited, withdrawn FROM nexus_network_members
                 WHERE network_id=? AND (deposited<>0 OR withdrawn<>0)
                 """ + adminReadLock());
             var update = conn.prepareStatement("""
                 UPDATE nexus_network_members SET deposited=deposited+?, withdrawn=withdrawn+?
                 WHERE network_id=? AND player_uuid=?
                 """);
             var insert = conn.prepareStatement("""
                 INSERT INTO nexus_network_members (network_id, player_uuid, world_group, mode, material, active, deposited, withdrawn)
                 VALUES (?,?,?,?,?,0,?,?)
                 """)) {
            select.setString(1, change.absorbed().toString());
            update.setString(3, change.network().toString());
            insert.setString(1, change.network().toString());
            insert.setString(3, bin.worldGroup());
            insert.setString(4, bin.mode().name());
            insert.setString(5, bin.material());
            try (var rows = select.executeQuery()) {
                while (rows.next()) {
                    update.setLong(1, rows.getLong(2));
                    update.setLong(2, rows.getLong(3));
                    update.setString(4, rows.getString(1));
                    if (update.executeUpdate() != 0) continue;
                    insert.setString(2, rows.getString(1));
                    insert.setLong(6, rows.getLong(2));
                    insert.setLong(7, rows.getLong(3));
                    insert.executeUpdate();
                }
            }
        }
    }

    private void publishNetworkChange(NetworkedBins.Change change, UUID actor, NexusTrackingManager.NetworkBinding binding) {
        var bin = change.bin();
        change.affected().forEach(player -> markStockChanged(bin.mode(), bin.worldGroup(), player));
        change.balances().forEach((player, balance) ->
            putBalance(ledgerKey(bin.mode(), bin.worldGroup(), player), bin.material(), balance));
        if (binding != null && binding.slot() >= 0 && plugin instanceof NexusPlugin nexus) {
            nexus.getNexusTrackingManager().publishTransferBinding(bin.worldGroup(), actor, binding.slot(), bin.material());
        }
        synchronized (overdraftNotices) {
            for (var notice : change.notices()) {
                overdraftNotices.computeIfAbsent(notice.recipient(), ignored -> new ArrayList<>()).add(notice);
            }
        }
    }

    private void insertOverdraftNotices(Connection conn, List<OverdraftNotice> notices) throws SQLException {
        try (var statement = conn.prepareStatement("INSERT INTO " + OVERDRAFT_NOTICE_TABLE
            + " (id, player_uuid, departed_uuid, material, amount) VALUES (?,?,?,?,?)")) {
            for (var notice : notices) {
                statement.setString(1, notice.id().toString());
                statement.setString(2, notice.recipient().toString());
                statement.setString(3, notice.departed().toString());
                statement.setString(4, notice.material());
                statement.setInt(5, notice.amount());
                statement.addBatch();
            }
            statement.executeBatch();
        }
    }

    List<OverdraftNotice> takeOverdraftNotices(UUID player) {
        List<OverdraftNotice> notices;
        synchronized (overdraftNotices) {
            notices = overdraftNotices.remove(player);
        }
        return notices == null ? List.of() : notices;
    }

    void acknowledgeOverdraftNotices(List<OverdraftNotice> notices) {
        if (notices.isEmpty()) return;
        databaseExecutor.execute(() -> {
            try {
                databaseExecutor.update(conn -> {
                    try (var statement = conn.prepareStatement("DELETE FROM " + OVERDRAFT_NOTICE_TABLE + " WHERE id=?")) {
                        for (var notice : notices) {
                            statement.setString(1, notice.id().toString());
                            statement.addBatch();
                        }
                        statement.executeBatch();
                    }
                });
            } catch (SQLException e) {
                plugin.getLogger().warning("Could not acknowledge node overdraft notices: " + e.getMessage());
            }
        });
    }

    private PreparedStatement prepareStockUpsert(Connection conn) throws SQLException {
        return conn.prepareStatement("INSERT INTO nexus_storage(uuid, mode, world_group, material, amount) VALUES(?,?,?,?,?) "
            + database.upsert("uuid, mode, world_group, material", "amount"));
    }

    private void bindStock(PreparedStatement stock, NetworkedBins.Bin bin, UUID player, int balance) throws SQLException {
        stock.setString(1, player.toString());
        stock.setString(2, storageModeKey(bin.mode()));
        stock.setString(3, bin.worldGroup());
        stock.setString(4, bin.material());
        stock.setInt(5, balance);
    }

    private void notifyStorageChanged(UUID uuid, String worldGroup, String material, int delta) {
        try {
            if (plugin instanceof NexusPlugin) {
                ((NexusPlugin) plugin).onStorageAmountChanged(uuid, worldGroup, material, delta);
            }
        } catch (Throwable ignored) {
        }
    }

    private NexusTrackingManager.TrackingMode resolveConfiguredStorageMode() {
        return NexusTrackingManager.resolveTrackingMode(plugin);
    }

    private boolean isLiveStorageMode(NexusTrackingManager.TrackingMode mode) {
        return resolveConfiguredStorageMode() == (mode == null ? NexusTrackingManager.TrackingMode.SERVER : mode);
    }

    private LedgerKey ledgerKey(TrackingMode mode, String worldGroup, UUID player) {
        return new LedgerKey(mode == TrackingMode.PLAYER ? TrackingMode.PLAYER : TrackingMode.SERVER,
            sanitizeWorldGroupName(worldGroup), player);
    }

    private NodeLayout upgradeCacheKey(String worldGroup, UUID player) {
        return new NodeLayout(sanitizeWorldGroupName(worldGroup), player);
    }

    static UUID storedPlayerId(String value) {
        if (value == null) return null;
        try {
            UUID player = UUID.fromString(value);
            // A ledger lookup and all SQL writers use the canonical text key.
            return player.toString().equals(value) ? player : null;
        } catch (IllegalArgumentException invalid) {
            return null;
        }
    }

    private static String storageModeKey(TrackingMode mode) {
        return mode == TrackingMode.PLAYER ? STORAGE_MODE_PLAYER : STORAGE_MODE_SERVER;
    }

    private NexusTrackingManager.TrackingMode parseStorageMode(String value) {
        return STORAGE_MODE_PLAYER.equalsIgnoreCase(value)
            ? NexusTrackingManager.TrackingMode.PLAYER
            : NexusTrackingManager.TrackingMode.SERVER;
    }

    private String resolvePlayerWorldGroup(UUID uuid) {
        try {
            if (plugin instanceof NexusPlugin nexusPlugin) {
                return nexusPlugin.getWorldGroupName(uuid);
            }
        } catch (Throwable ignored) {
        }
        return defaultWorldGroup();
    }

    private String defaultWorldGroup() {
        return "default";
    }

    private String sanitizeWorldGroupName(String worldGroup) {
        if (worldGroup == null) return defaultWorldGroup();
        String sanitized = worldGroup.trim().replace('|', '_');
        return sanitized.isEmpty() ? defaultWorldGroup() : sanitized;
    }

    private void enqueueSqlUpsertUpgrade(String worldGroup, String uuidStr, int slots) {
        if (uuidStr == null) return;
        String worldGroupKey = sanitizeWorldGroupName(worldGroup);
        int clamped = Math.max(0, slots);

        databaseExecutor.execute(() -> {
            try {
                databaseExecutor.update(conn -> {
                    writeUpgrade(conn, worldGroupKey, uuidStr, clamped, true);
                });
            } catch (SQLException e) {
                plugin.getLogger().warning("Database upgrades upsert failed: " + e.getMessage());
            }
        });
    }

    private void writeUpgrade(Connection conn, String group, String uuid, int slots, boolean replace) throws SQLException {
        String statement = "INSERT INTO nexus_upgrades(uuid, world_group, slots) VALUES(?,?,?)";
        if (replace) statement += " " + database.upsert("uuid, world_group", "slots");
        try (PreparedStatement ps = conn.prepareStatement(statement)) {
            ps.setString(1, uuid);
            ps.setString(2, group);
            ps.setInt(3, slots);
            ps.executeUpdate();
        }
    }

    private void writeLifetimeDeposit(Connection conn, String uuid, int amount) throws SQLException {
        try (var statement = conn.prepareStatement("INSERT INTO " + PLAYER_LIFETIME_TABLE + "(uuid, amount) VALUES(?,?) "
            + database.incrementOnConflict(PLAYER_LIFETIME_TABLE, "uuid"))) {
            statement.setString(1, uuid);
            statement.setInt(2, amount);
            statement.executeUpdate();
        }
    }

    private void enqueueSqlUpsertCullOverflow(String uuidStr, boolean enabled) {
        if (uuidStr == null) return;
        int value = enabled ? 1 : 0;

        databaseExecutor.execute(() -> {
            try {
                databaseExecutor.update(conn -> {
                    try (PreparedStatement ps = conn.prepareStatement(
                        "INSERT INTO nexus_player_settings(uuid, cull_overflow) VALUES(?,?) " +
                            database.upsert("uuid", "cull_overflow")
                    )) {
                        ps.setString(1, uuidStr);
                        ps.setInt(2, value);
                        ps.executeUpdate();
                    }
                });
            } catch (SQLException e) {
                plugin.getLogger().warning("Database player settings upsert failed: " + e.getMessage());
            }
        });
    }

    private void enqueueSqlUpsertSoundEffects(String uuidStr, boolean enabled) {
        if (uuidStr == null) return;
        int value = enabled ? 1 : 0;

        databaseExecutor.execute(() -> {
            try {
                databaseExecutor.update(conn -> {
                    try (PreparedStatement ps = conn.prepareStatement(
                        "INSERT INTO nexus_player_settings(uuid, sound_enabled) VALUES(?,?) " +
                            database.upsert("uuid", "sound_enabled")
                    )) {
                        ps.setString(1, uuidStr);
                        ps.setInt(2, value);
                        ps.executeUpdate();
                    }
                });
            } catch (SQLException e) {
                plugin.getLogger().warning("Database sound settings upsert failed: " + e.getMessage());
            }
        });
    }

    public void close() {
        if (saves != null) saves.close();
        databaseExecutor.shutdown();
        List.copyOf(trashFilterWrites.values()).forEach(TrashFilterWrite::cancel);
        var cleanup = new Thread(this::finishClose, "BlockNexus-Transfer-Shutdown");
        cleanup.setDaemon(true);
        cleanup.start();
    }

    private void finishClose() {
        try {
            if (!databaseExecutor.awaitTermination(2, TimeUnit.SECONDS)) {
                databaseExecutor.shutdownNow();
                plugin.getLogger().warning("The Nexus writer did not drain before shutdown. Pending transfers will replay from the outbox.");
                while (!databaseExecutor.awaitTermination(5, TimeUnit.SECONDS)) {
                    // Keep the outbox leased until an in-flight database commit can no longer race replay.
                }
            }
            transferOutbox.close();
        } catch (InterruptedException interrupted) {
            databaseExecutor.shutdownNow();
            Thread.currentThread().interrupt();
        } catch (IOException e) {
            plugin.getLogger().warning("Could not close the Nexus transfer outbox: " + e.getMessage());
        }
    }
}
