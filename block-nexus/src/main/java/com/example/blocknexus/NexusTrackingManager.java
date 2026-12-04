package com.example.blocknexus;

import org.bukkit.Material;
import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.plugin.java.JavaPlugin;

import com.example.blocknexus.NexusPlugin.AdminScope;

import java.io.IOException;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.function.Predicate;

/**
 * Persists which materials a player is tracking in each GUI slot.
 *
 * Behavior:
 * - No entry for a slot => use the caller-provided default.
 * - Entry material == "__EMPTY__" => slot is intentionally empty (player removed it).
 */
public class NexusTrackingManager {
    static final String EMPTY_MARKER = "__EMPTY__";
    static final int PERSONAL_NODE_LIMIT = 45;

    public enum TrackingMode {
        SERVER,
        PLAYER
    }

    private final JavaPlugin plugin;

    private final StorageDatabase database;
    private final ExecutorService databaseExecutor;
    // "world_group|uuid|slot" -> material or EMPTY_MARKER
    record BindingSnapshot(long revision, Map<Integer, String> bindings) {}

    private final Map<String, Long> bindingRevisions = new HashMap<>();
    private final Map<String, String> cache = new ConcurrentHashMap<>();

    NexusTrackingManager(JavaPlugin plugin, StorageDatabase database, ExecutorService writer) {
        this.plugin = plugin;
        this.database = database;
        this.databaseExecutor = writer;

        try (Connection conn = database.openConnection()) {
            database.configureSqliteConnection(conn);
            ensureSchema(conn, database);
            TransferPersistence.requireTransactionalTables(conn, database.type());
            loadCache(conn);
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to initialize " + database.name() + " tracked nodes: " + e.getMessage(), e);
        }

    }

    public TrackingMode getTrackingMode() {
        return resolveTrackingMode(plugin);
    }

    static TrackingMode resolveTrackingMode(JavaPlugin plugin) {
        return plugin instanceof NexusPlugin nexus ? nexus.configuredTrackingMode() : parseTrackingMode(plugin.getConfig());
    }

    static boolean migrateTrackingMode(ConfigurationSection config) {
        Object mode = config.get("tracking.mode");
        if (mode != null && !(mode instanceof String text && text.isBlank())) return false;
        if (config.contains("tracking.player-select.enabled")) {
            config.set("tracking.mode", parseTrackingMode(config) == TrackingMode.PLAYER ? "player" : "server");
            return true;
        }
        if (mode == null) return false;
        config.set("tracking.mode", null);
        return true;
    }

    static TrackingMode parseTrackingMode(ConfigurationSection config) {
        Object mode = config.get("tracking.mode");
        if (mode instanceof String text && !text.isBlank()) {
            return switch (text.trim().toLowerCase(java.util.Locale.ROOT)) {
                case "server", "legacy" -> TrackingMode.SERVER;
                case "player", "player-select", "player_select" -> TrackingMode.PLAYER;
                default -> throw new IllegalArgumentException("tracking.mode must be player or server");
            };
        }
        if (mode != null && !(mode instanceof String)) {
            throw new IllegalArgumentException("tracking.mode must be player or server");
        }
        Object enabled = config.get("tracking.player-select.enabled");
        if (enabled == null) return TrackingMode.SERVER;
        if (enabled instanceof Boolean legacy) return legacy ? TrackingMode.PLAYER : TrackingMode.SERVER;
        throw new IllegalArgumentException("tracking.player-select.enabled must be a boolean");
    }

    public boolean isPlayerSelectableTrackingEnabled() {
        return getTrackingMode() == TrackingMode.PLAYER;
    }

    record BindingCheck(String problem, boolean changed) {
        boolean allowed() {
            return problem == null;
        }
    }

    record NetworkBinding(int slot, Map<Integer, String> before) {
        static final NetworkBinding BOUND = new NetworkBinding(-1, Map.of());

        boolean save(Connection conn, StorageDatabase database, NetworkedBins.Bin bin, UUID player) throws SQLException {
            if (slot < 0) return true;
            Map<Integer, String> persisted = new HashMap<>();
            try (var read = conn.prepareStatement("""
                SELECT slot, material FROM nexus_tracked_items WHERE uuid=? AND world_group=?
                """ + (database.isRemote() ? " FOR UPDATE" : ""))) {
                read.setString(1, player.toString());
                read.setString(2, bin.worldGroup());
                try (var rows = read.executeQuery()) {
                    while (rows.next()) persisted.put(rows.getInt(1), rows.getString(2));
                }
            }
            if (!before.equals(persisted)) return false;
            try (var write = conn.prepareStatement("""
                INSERT INTO nexus_tracked_items (uuid, world_group, slot, material) VALUES (?,?,?,?)
                """ + database.upsert("uuid, world_group, slot", "material"))) {
                write.setString(1, player.toString());
                write.setString(2, bin.worldGroup());
                write.setInt(3, slot);
                write.setString(4, bin.material());
                write.executeUpdate();
            }
            return true;
        }
    }

    NetworkBinding networkBinding(StorageManager storage, AdminScope scope, UUID player, Material material) {
        if (hasVisibleBinding(scope, player, storage, material)) return NetworkBinding.BOUND;
        if (scope.mode() != TrackingMode.PLAYER) return null;
        int slots = configuredPlayerSlots(storage.getUpgradedSlots(scope.worldGroup(), player));
        Integer slot = findOfferSlot(scope.worldGroup(), player, material, slots);
        if (slot == null || !validateBinding(storage, scope, player, slot, material, false).allowed()) return null;
        return new NetworkBinding(slot, bindingSnapshot(scope.worldGroup(), player).bindings());
    }

    record LayoutPlan(Map<Integer, String> bindings, Set<String> wouldHide, Set<String> orphaned) {}

    int configuredPlayerSlots(int stored) {
        return NexusCapacity.from(plugin.getConfig()).unlocked(stored);
    }

    BindingCheck validateBinding(StorageManager storage, AdminScope scope, UUID target,
                                 int slot, Material material, boolean replace) {
        if (scope.mode() != TrackingMode.PLAYER) {
            return new BindingCheck("Server nodes are set in tracking.server-bins.materials.", false);
        }
        int slots = configuredPlayerSlots(storage.getUpgradedSlots(scope.worldGroup(), target));
        if (slot < 0 || slot >= slots) {
            return new BindingCheck("Unlock node " + (slot + 1) + " before editing it.", false);
        }
        if (material != null && !((NexusPlugin) plugin).isNexusStorableMaterial(material)) {
            return new BindingCheck("Choose a plain block eligible for Nexus storage.", false);
        }
        Map<Integer, String> bindings = bindingSnapshot(scope.worldGroup(), target).bindings();
        String previous = bindings.get(slot);
        Material previousMaterial = boundMaterial(previous);
        if (previousMaterial == material && (material != null || !hasBinding(previous))) {
            return new BindingCheck(null, false);
        }
        if (material != null) {
            Integer other = bindings.entrySet().stream()
                .filter(entry -> entry.getKey() != slot && boundMaterial(entry.getValue()) == material)
                .map(Map.Entry::getKey).min(Integer::compareTo).orElse(null);
            if (other != null) {
                String location = other >= 0 && other < slots
                    ? "node " + (other + 1) : "a hidden node. Ask an admin to use Repair Nodes";
                return new BindingCheck(NexusGUI.prettyName(material) + " is already bound to " + location + ".", false);
            }
        }
        if (!hasBinding(previous)) return new BindingCheck(null, true);

        String name = previousMaterial == null ? previous : NexusGUI.prettyName(previousMaterial);
        String key = previousMaterial == null ? previous : previousMaterial.name();
        int stock = storage.getAmount(scope.mode(), scope.worldGroup(), target, key);
        boolean linked = storage.networkedBins().linked(target, new NetworkedBins.Bin(scope.worldGroup(), scope.mode(), key));
        boolean remaining = bindings.entrySet().stream().anyMatch(entry -> entry.getKey() != slot
            && entry.getKey() >= 0 && entry.getKey() < slots && sameBinding(previous, entry.getValue()));
        String problem = removalProblem(name, stock, linked, remaining);
        if (problem != null) return new BindingCheck(problem, false);
        if (!replace && material != null) {
            return new BindingCheck("Unbind " + name + " before binding a different block here.", false);
        }
        return new BindingCheck(null, true);
    }

    private static String removalProblem(String name, int stock, boolean linked, boolean remaining) {
        if (remaining) return null;
        if (linked) return "Disconnect " + name + " in Node Networking before unbinding its last accessible node.";
        if (stock < 0) return "Settle the " + name + " balance before unbinding its last accessible node.";
        if (stock > 0) return "Withdraw the stored " + name + " before unbinding its last accessible node.";
        return null;
    }

    Set<String> protectedMaterials(StorageManager storage, AdminScope scope, UUID target) {
        Set<String> materials = new TreeSet<>(storage.scopedBalances(scope.mode(), scope.worldGroup(), target).keySet());
        materials.addAll(storage.networkedBins().materials(target,
            new NetworkedBins.Bin(scope.worldGroup(), scope.mode(), null)));
        return materials;
    }

    boolean hasVisibleBinding(AdminScope scope, UUID target, StorageManager storage, Material material) {
        if (scope.mode() == TrackingMode.SERVER) {
            return ((NexusPlugin) plugin).isPersonalServerBinMaterial(material);
        }
        return hasPlayerBinding(scope.worldGroup(), target, material,
            configuredPlayerSlots(storage.getUpgradedSlots(scope.worldGroup(), target)));
    }

    boolean hasPlayerBinding(String group, UUID target, Material material, int slots) {
        for (int slot = 0; slot < slots; slot++) {
            if (getSlotMaterial(group, target, slot, null) == material) return true;
        }
        return false;
    }

    Integer findOfferSlot(String group, UUID target, Material material, int slots) {
        String prefix = cachePrefix(group, target.toString());
        Integer empty = null;
        for (int slot = 0; slot < slots; slot++) {
            String raw = cache.get(prefix + slot);
            if (boundMaterial(raw) == material) return slot;
            if (empty == null && !hasBinding(raw)) empty = slot;
        }
        return empty;
    }

    LayoutPlan planLayout(Map<Integer, String> bindings, Set<String> protectedMaterials, int beforeSlots, int afterSlots) {
        NexusPlugin nexus = (NexusPlugin) plugin;
        return planLayout(bindings, protectedMaterials, beforeSlots, afterSlots, nexus::isNexusStorableMaterial);
    }

    static LayoutPlan planLayout(Map<Integer, String> bindings, Set<String> protectedMaterials, int beforeSlots,
                                 int afterSlots, Predicate<Material> eligible) {
        Map<Integer, String> ordered = new TreeMap<>(bindings);
        Map<Integer, String> result = new TreeMap<>();
        Set<String> visible = new TreeSet<>();
        Set<String> formerlyVisible = new TreeSet<>();
        Map<String, Integer> displaced = new LinkedHashMap<>();
        ordered.forEach((slot, raw) -> {
            Material material = boundMaterial(raw);
            if (material == null) {
                // Retain unknown rows in case their material becomes available again.
                if (hasBinding(raw) || slot >= 0 && slot < afterSlots) result.put(slot, raw);
                return;
            }
            String name = material.name();
            if (slot >= 0 && slot < beforeSlots) formerlyVisible.add(name);
            if (slot >= 0 && slot < afterSlots) {
                if (visible.add(name)) result.put(slot, raw);
            } else {
                displaced.putIfAbsent(name, slot);
            }
        });

        // Relocate nodes that would lose access first. Use spare nodes for older orphaned stock and links.
        Set<String> wouldHide = new TreeSet<>();
        Set<String> orphaned = new TreeSet<>();
        var priority = new LinkedHashSet<String>();
        formerlyVisible.stream().filter(protectedMaterials::contains).forEach(priority::add);
        priority.addAll(new TreeSet<>(protectedMaterials));
        int free = 0;
        for (String name : priority) {
            if (visible.contains(name)) continue;
            Material material = boundMaterial(name);
            Integer oldSlot = displaced.get(name);
            while (free < afterSlots && hasBinding(result.get(free))) free++;
            if (free < afterSlots && (oldSlot != null || eligible.test(material))) {
                result.put(free++, oldSlot == null ? name : ordered.get(oldSlot));
                visible.add(name);
            } else {
                if (formerlyVisible.contains(name)) wouldHide.add(name);
                orphaned.add(name);
                if (oldSlot != null) result.put(oldSlot, ordered.get(oldSlot));
            }
        }
        for (var entry : displaced.entrySet()) {
            if (protectedMaterials.contains(entry.getKey()) || visible.contains(entry.getKey())) continue;
            int oldSlot = entry.getValue();
            while (free < afterSlots && hasBinding(result.get(free))) free++;
            result.put(free < afterSlots ? free++ : oldSlot, ordered.get(oldSlot));
        }
        return new LayoutPlan(Map.copyOf(result), Set.copyOf(wouldHide), Set.copyOf(orphaned));
    }

    private static boolean hasBinding(String raw) {
        return raw != null && !EMPTY_MARKER.equalsIgnoreCase(raw);
    }

    private static Material boundMaterial(String raw) {
        if (!hasBinding(raw)) return null;
        Material material = Material.matchMaterial(raw);
        return material == null || material.isLegacy() || material == Material.AIR
            || material == Material.CAVE_AIR || material == Material.VOID_AIR ? null : material;
    }

    private static boolean sameBinding(String first, String second) {
        Material material = boundMaterial(first);
        return material == null ? first.equals(second) : material == boundMaterial(second);
    }

    public Material getSlotMaterial(UUID uuid, int slot, Material defaultMaterial) {
        return getSlotMaterial(resolvePlayerWorldGroup(uuid), uuid, slot, defaultMaterial);
    }

    public Material getSlotMaterial(String worldGroup, UUID uuid, int slot, Material defaultMaterial) {
        if (uuid == null) return defaultMaterial;

        String key = cacheKey(worldGroup, uuid.toString(), slot);
        String val = cache.get(key);

        if (val == null) return defaultMaterial;
        if (EMPTY_MARKER.equalsIgnoreCase(val)) return null;

        Material mat = boundMaterial(val);
        return mat == null ? defaultMaterial : mat;
    }

    public void setSlotMaterial(UUID uuid, int slot, Material material) {
        setSlotMaterial(resolvePlayerWorldGroup(uuid), uuid, slot, material);
    }

    public void setSlotMaterial(String worldGroup, UUID uuid, int slot, Material material) {
        if (uuid == null) return;
        if (slot < 0) return;

        String uuidStr = uuid.toString();
        String matName = (material == null) ? EMPTY_MARKER : material.name();

        publishTransferBinding(worldGroup, uuid, slot, matName);
        enqueueSqlUpsert(worldGroup, uuidStr, slot, matName);
    }

    void publishTransferBinding(String worldGroup, UUID uuid, int slot, String material) {
        String previous = cache.put(cacheKey(worldGroup, uuid.toString(), slot), material);
        if (!material.equals(previous)) markBindingsChanged(worldGroup, uuid);
    }

    public void clearSlotToDefault(UUID uuid, int slot) {
        clearSlotToDefault(resolvePlayerWorldGroup(uuid), uuid, slot);
    }

    public void clearSlotToDefault(String worldGroup, UUID uuid, int slot) {
        if (uuid == null) return;
        if (slot < 0) return;
        String uuidStr = uuid.toString();

        if (cache.remove(cacheKey(worldGroup, uuidStr, slot)) != null) markBindingsChanged(worldGroup, uuid);
        enqueueSqlDelete(worldGroup, uuidStr, slot);
    }

    /**
     * Admin/utility method: clears all tracked slots for a player.
     */
    public void clearAllSlots(UUID uuid) {
        clearAllSlots(resolvePlayerWorldGroup(uuid), uuid);
    }

    public void clearAllSlots(String worldGroup, UUID uuid) {
        if (uuid == null) return;
        String uuidStr = uuid.toString();
        publishAdminBindings(worldGroup, uuid, Map.of());
        enqueueSqlDeleteAll(worldGroup, uuidStr);
    }

    /**
     * Admin/utility method: returns a snapshot of all explicitly tracked slot materials.
     * EMPTY slots are returned as null.
     */
    public Map<Integer, String> getAllSlotMaterials(UUID uuid) {
        return getAllSlotMaterials(resolvePlayerWorldGroup(uuid), uuid);
    }

    public Map<Integer, String> getAllSlotMaterials(String worldGroup, UUID uuid) {
        if (uuid == null) return Map.of();

        Map<Integer, String> out = new HashMap<>();
        bindingSnapshot(worldGroup, uuid).bindings().forEach((slot, material) ->
            out.put(slot, EMPTY_MARKER.equalsIgnoreCase(material) ? null : material));
        return out;
    }

    BindingSnapshot bindingSnapshot(String worldGroup, UUID uuid) {
        String prefix = cachePrefix(worldGroup, uuid.toString());
        Map<Integer, String> bindings = new HashMap<>();
        cache.forEach((key, material) -> {
            if (key.startsWith(prefix)) bindings.put(Integer.parseInt(key.substring(prefix.length())), material);
        });
        return new BindingSnapshot(bindingRevisions.getOrDefault(prefix, 0L), Map.copyOf(bindings));
    }

    void publishAdminBindings(String worldGroup, UUID uuid, Map<Integer, String> bindings) {
        String player = uuid.toString();
        String prefix = cachePrefix(worldGroup, player);
        cache.keySet().removeIf(key -> key.startsWith(prefix));
        bindings.forEach((slot, material) -> cache.put(cacheKey(worldGroup, player, slot), material));
        markBindingsChanged(worldGroup, uuid);
    }

    private void markBindingsChanged(String worldGroup, UUID uuid) {
        bindingRevisions.merge(cachePrefix(worldGroup, uuid.toString()), 1L, Long::sum);
    }

    public Map<String, Integer> getTrackedMaterialFrequencySnapshot() {
        Map<String, Integer> counts = new LinkedHashMap<>();
        for (String material : cache.values()) {
            if (material == null || EMPTY_MARKER.equalsIgnoreCase(material)) continue;
            counts.merge(material, 1, Integer::sum);
        }
        return counts;
    }

    public boolean isTracked(UUID uuid, Material material, Map<Integer, Material> defaultSlotMaterialMap) {
        if (uuid == null || material == null) return false;
        if (defaultSlotMaterialMap == null || defaultSlotMaterialMap.isEmpty()) return false;

        for (Map.Entry<Integer, Material> entry : defaultSlotMaterialMap.entrySet()) {
            Integer slot = entry.getKey();
            Material def = entry.getValue();
            Material effective = getSlotMaterial(uuid, slot == null ? -1 : slot, def);
            if (effective == material) return true;
        }
        return false;
    }

    public boolean isTracked(UUID uuid, Material material, int slotCount) {
        if (uuid == null || material == null) return false;
        int max = Math.max(0, slotCount);
        for (int slot = 0; slot < max; slot++) {
            Material effective = getSlotMaterial(uuid, slot, null);
            if (effective == material) return true;
        }
        return false;
    }

    static void ensureSchema(Connection conn, StorageDatabase database) throws SQLException {
        try (Statement st = conn.createStatement()) {
            st.execute(
                "CREATE TABLE IF NOT EXISTS nexus_tracked_items (" +
                    "uuid VARCHAR(36) NOT NULL," +
                    "world_group VARCHAR(512) NOT NULL," +
                    "slot INTEGER NOT NULL," +
                    "material VARCHAR(128) NOT NULL," +
                    "PRIMARY KEY (uuid, world_group, slot)" +
                ")" + database.tableOptions()
            );
        }
    }

    private void loadCache(Connection conn) throws SQLException {
        cache.clear();
        try (Statement st = conn.createStatement();
             ResultSet rs = st.executeQuery("SELECT uuid, world_group, slot, material FROM nexus_tracked_items")) {
            while (rs.next()) {
                String uuid = rs.getString(1);
                String worldGroup = rs.getString(2);
                int slot = rs.getInt(3);
                String material = rs.getString(4);
                if (uuid == null || material == null) continue;
                cache.put(cacheKey(worldGroup, uuid, slot), material);
            }
        }
    }

    private void enqueueSqlUpsert(String worldGroup, String uuid, int slot, String material) {
        String worldGroupKey = sanitizeWorldGroupName(worldGroup);

        databaseExecutor.execute(() -> {
            try (Connection conn = database.openConnection()) {
                database.configureSqliteConnection(conn);
                try (PreparedStatement ps = conn.prepareStatement(
                    "INSERT INTO nexus_tracked_items(uuid, world_group, slot, material) VALUES(?,?,?,?) " +
                        database.upsert("uuid, world_group, slot", "material")
                )) {
                    ps.setString(1, uuid);
                    ps.setString(2, worldGroupKey);
                    ps.setInt(3, slot);
                    ps.setString(4, material);
                    ps.executeUpdate();
                }
            } catch (SQLException e) {
                plugin.getLogger().warning("Database tracking upsert failed: " + e.getMessage());
            }
        });
    }

    private void enqueueSqlDelete(String worldGroup, String uuid, int slot) {
        String worldGroupKey = sanitizeWorldGroupName(worldGroup);

        databaseExecutor.execute(() -> {
            try (Connection conn = database.openConnection()) {
                database.configureSqliteConnection(conn);
                try (PreparedStatement ps = conn.prepareStatement(
                    "DELETE FROM nexus_tracked_items WHERE uuid=? AND world_group=? AND slot=?"
                )) {
                    ps.setString(1, uuid);
                    ps.setString(2, worldGroupKey);
                    ps.setInt(3, slot);
                    ps.executeUpdate();
                }
            } catch (SQLException e) {
                plugin.getLogger().warning("Database tracking delete failed: " + e.getMessage());
            }
        });
    }

    private void enqueueSqlDeleteAll(String worldGroup, String uuid) {
        if (uuid == null) return;
        String worldGroupKey = sanitizeWorldGroupName(worldGroup);

        databaseExecutor.execute(() -> {
            try (Connection conn = database.openConnection()) {
                database.configureSqliteConnection(conn);
                try (PreparedStatement ps = conn.prepareStatement(
                    "DELETE FROM nexus_tracked_items WHERE uuid=? AND world_group=?"
                )) {
                    ps.setString(1, uuid);
                    ps.setString(2, worldGroupKey);
                    ps.executeUpdate();
                }
            } catch (SQLException e) {
                plugin.getLogger().warning("Database tracking delete-all failed: " + e.getMessage());
            }
        });
    }

    private String cacheKey(String worldGroup, String uuid, int slot) {
        return sanitizeWorldGroupName(worldGroup) + "|" + uuid + "|" + slot;
    }

    private String cachePrefix(String worldGroup, String uuid) {
        return sanitizeWorldGroupName(worldGroup) + "|" + uuid + "|";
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

}
