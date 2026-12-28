package com.example.blocknexus;

import org.bukkit.NamespacedKey;
import org.bukkit.World;
import org.bukkit.Location;
import org.bukkit.entity.Item;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.inventory.CraftingInventory;
import org.bukkit.inventory.ItemStack;
import org.bukkit.persistence.PersistentDataType;
import org.bukkit.plugin.java.JavaPlugin;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Set;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.zip.GZIPInputStream;

/** Main-thread save boundaries. No Bukkit object is passed to the SQL worker. */
final class MinecraftSaves implements Listener {
    record Position(int x, int z) {
        static Position at(Location location) {
            return new Position(location.getBlockX() >> 4, location.getBlockZ() >> 4);
        }
    }

    interface Checkpoint {
        void persist(World world, Set<Position> chunks);
    }

    private final Checkpoint checkpoint;
    private final JavaPlugin plugin;
    private final NamespacedKey marker;
    private final NamespacedKey transientItems;
    private final Map<World, WorldBatch> pending = new HashMap<>();
    private final Map<UUID, Long> lastSave = new HashMap<>();

    private final Map<UUID, Long> lastWarning = new HashMap<>();

    enum Cause { PICKUP, PLACEMENT, DROP, CRAFT_DROP }

    static final class WorldBatch extends CompletableFuture<Void> {
        final Map<Cause, Integer> requests = new java.util.EnumMap<>(Cause.class);
        final Set<Position> chunks = new HashSet<>();
        final Set<Item> items = new HashSet<>();
        boolean nextTick;
    }

    MinecraftSaves(JavaPlugin plugin) {
        this(plugin, new PaperChunkCheckpoint());
    }

    MinecraftSaves(JavaPlugin plugin, Checkpoint checkpoint) {
        this.checkpoint = checkpoint;
        this.plugin = plugin;
        marker = new NamespacedKey(plugin, "transfer_save");
        transientItems = new NamespacedKey(plugin, "transfer_transient_items");
        plugin.getServer().getPluginManager().registerEvents(this, plugin);
        for (World world : plugin.getServer().getWorlds()) {
            for (Item item : world.getEntitiesByClass(Item.class)) {
                active.put(item, track(item));
            }
        }
    }

    Player player(UUID id) {
        Player player = plugin.getServer().getPlayer(id);
        if (player == null) throw new IllegalStateException("Missing transfer participant " + id);
        return player;
    }

    // saveData() has no result and the server can log and swallow a write error.
    // A fresh nonce must be readable from this player's compressed save, never the backup.
    void inventory(UUID id) {
        Player player = player(id);
        String nonce = UUID.randomUUID().toString();
        var data = player.getPersistentDataContainer();
        if (data.has(transientItems)) throw new IllegalStateException("Unarchived item evidence for " + id);
        data.set(marker, PersistentDataType.STRING, nonce);
        try {
            // A cursor or crafting matrix is not an inventory slot in player.dat. Preserve the
            // exact items in this save only. Normal subsequent saves supersede this snapshot.
            var snapshot = capture(null, "cursor", player.getItemOnCursor());
            if (player.getOpenInventory().getTopInventory() instanceof CraftingInventory grid) {
                ItemStack[] matrix = grid.getMatrix();
                for (int i = 0; i < matrix.length; i++) snapshot = capture(snapshot, "matrix." + i, matrix[i]);
            }
            if (snapshot != null) {
                snapshot.set("player", id.toString());
                snapshot.set("world", player.getWorld().getUID().toString());
                snapshot.set("checkpoint", nonce);
                data.set(transientItems, PersistentDataType.BYTE_ARRAY, snapshot.saveToString().getBytes(StandardCharsets.UTF_8));
            }
            player.saveData();
            Path root = plugin.getServer().getWorlds().getFirst().getWorldFolder().toPath();
            if (root.endsWith("dimensions/minecraft/overworld")) root = root.resolve("../../..").normalize();
            for (String folder : new String[]{"players/data", "playerdata"}) {
                Path file = root.resolve(folder).resolve(id + ".dat");
                if (Files.isRegularFile(file) && contains(file, nonce)) return;
            }
            throw new IOException("No matching Minecraft player save for " + id);
        } catch (IOException failure) {
            throw new UncheckedIOException(failure);
        } finally {
            data.remove(transientItems);
            data.remove(marker);
        }
    }

    private static YamlConfiguration capture(YamlConfiguration snapshot, String key, ItemStack item) {
        if (item != null && !item.getType().isAir() && !NexusPlacementListener.isPlacementPreview(item)) {
            if (snapshot == null) snapshot = new YamlConfiguration();
            snapshot.set(key, item);
        }
        return snapshot;
    }

    @EventHandler(priority = EventPriority.LOWEST)
    public void recoverTransientItems(PlayerJoinEvent event) {
        Player player = event.getPlayer();
        var data = player.getPersistentDataContainer();
        byte[] evidence = data.get(transientItems, PersistentDataType.BYTE_ARRAY);
        if (evidence != null) {
            try {
                UUID checkpoint = UUID.fromString(data.get(marker, PersistentDataType.STRING));
                Path file = TransferOutbox.directory(plugin.getDataFolder().toPath())
                    .resolve(player.getUniqueId() + "-" + checkpoint + ".review");
                TransferOutbox.writeAtomically(file, evidence);
                data.remove(transientItems);
                plugin.getLogger().warning("Review interrupted cursor or crafting items before restoring anything: " + file);
                player.sendMessage("A Nexus save contains items for administrator review.");
            } catch (IOException | RuntimeException failure) {
                plugin.getLogger().severe("Could not archive item evidence for " + player.getUniqueId() + ": " + failure);
                return;
            }
        }
        data.remove(marker);
    }

    static boolean contains(Path file, String nonce) throws IOException {
        byte[] marker = nonce.getBytes(StandardCharsets.US_ASCII);
        if (marker.length == 0) throw new IllegalArgumentException("Empty save marker");
        byte[] buffer = new byte[8192 + marker.length - 1];
        // A malformed header can throw before the gzip stream itself is constructed.
        try (var raw = Files.newInputStream(file);
             var input = new GZIPInputStream(raw, 8192)) {
            int total = 0;
            int overlap = 0;
            boolean found = false;
            int count;
            // Continue through the gzip trailer even after a match, to catch truncation and CRC errors.
            while ((count = input.readNBytes(buffer, overlap, 8192)) != 0) {
                total += count;
                if (total > 16 * 1024 * 1024) throw new IOException("Player save exceeds verification limit");
                if (found) continue;
                int end = overlap + count;
                for (int i = 0; i <= end - marker.length; i++) {
                    if (buffer[i] == marker[0]
                        && java.util.Arrays.equals(buffer, i, i + marker.length, marker, 0, marker.length)) {
                        found = true;
                        break;
                    }
                }
                // A marker may start at the end of this chunk and finish in the next.
                overlap = Math.min(end, marker.length - 1);
                System.arraycopy(buffer, end - overlap, buffer, 0, overlap);
            }
            return found;
        }
    }

    // Paper can autosave a moving item in a different chunk from the eventual pickup.
    // Keep weak keys so a removed item still has its history during next-tick pickup
    // reconciliation, without retaining despawned Bukkit entities or their worlds.
    private final Map<Item, Trail> trails = new java.util.WeakHashMap<>();
    private final Map<Item, Trail> active = new java.util.IdentityHashMap<>();
    private final Location scratch = new Location(null, 0, 0, 0);

    private static final class Trail {
        final UUID world;
        final Set<Position> previous = new HashSet<>();
        Position last;
        boolean crossedWorld;

        Trail(Location location) {
            world = location.getWorld().getUID();
            last = Position.at(location);
        }

        void visit(Location location) {
            if (!world.equals(location.getWorld().getUID())) crossedWorld = true;
            if (last.x() != (location.getBlockX() >> 4) || last.z() != (location.getBlockZ() >> 4)) {
                previous.add(last);
                last = Position.at(location);
            }
        }
    }

    @EventHandler
    public void added(com.destroystokyo.paper.event.entity.EntityAddToWorldEvent event) {
        if (event.getEntity() instanceof Item item) {
            active.put(item, track(item));
        }
    }

    @EventHandler
    public void removed(com.destroystokyo.paper.event.entity.EntityRemoveFromWorldEvent event) {
        if (event.getEntity() instanceof Item item) active.remove(item);
    }

    private Trail track(Item item) {
        var location = item.getLocation(scratch);
        var trail = trails.get(item);
        if (trail == null) {
            trail = new Trail(location);
            trails.put(item, trail);
        } else trail.visit(location);
        return trail;
    }

    @EventHandler
    public void sample(com.destroystokyo.paper.event.server.ServerTickEndEvent event) {
        active.forEach((item, trail) -> trail.visit(item.getLocation(scratch)));
    }

    // An external save can fall between two moves in the same tick. Observe locations
    // only. This event precedes IO and cannot authorize transfer settlement.
    @EventHandler(priority = EventPriority.MONITOR)
    public void beforeExternalSave(org.bukkit.event.world.WorldSaveEvent event) {
        active.forEach((item, trail) -> {
            if (item.getWorld() == event.getWorld()) trail.visit(item.getLocation(scratch));
        });
    }

    @EventHandler(ignoreCancelled = true, priority = EventPriority.MONITOR)
    public void merge(org.bukkit.event.entity.ItemMergeEvent event) {
        var source = track(event.getEntity());
        var target = track(event.getTarget());
        target.previous.addAll(source.previous);
        target.previous.add(source.last);
        target.crossedWorld |= source.crossedWorld || !source.world.equals(target.world);
        var batch = pending.get(event.getEntity().getWorld());
        if (batch != null && batch.items.contains(event.getEntity())) batch.items.add(event.getTarget());
    }

    // Wait for the spawn event to finish before asking Paper to snapshot the chunk.
    CompletableFuture<Void> item(Item item, Cause cause) {
        World world = item.getWorld();
        var batch = batch(world, cause);
        batch.items.add(item);
        batch.chunks.add(track(item).last);
        return batch;
    }

    CompletableFuture<Void> blocks(java.util.List<Location> locations) {
        World world = locations.getFirst().getWorld();
        var batch = batch(world, Cause.PLACEMENT);
        for (var location : locations) {
            if (location.getWorld() != world) throw new IllegalStateException("Cross-world placement");
            batch.chunks.add(Position.at(location));
        }
        return batch;
    }

    WorldBatch batch(World world, Cause cause) {
        boolean urgent = cause == Cause.CRAFT_DROP;
        var current = pending.get(world);
        if (current != null) {
            current.requests.merge(cause, 1, Integer::sum);
            if (urgent && !current.nextTick) {
                plugin.getServer().getScheduler().runTask(plugin, () -> flush(world, current));
                current.nextTick = true;
            }
            return current;
        }
        var batch = new WorldBatch();
        batch.requests.put(cause, 1);
        Long previous = lastSave.get(world.getUID());
        int interval = plugin instanceof NexusPlugin nexus ? nexus.worldSaveIntervalTicks() : 20;
        long delay = urgent || previous == null ? 1L
            : Math.max(1L, interval - (System.nanoTime() - previous) / 50_000_000L);
        plugin.getServer().getScheduler().runTaskLater(plugin, () -> flush(world, batch), delay);
        batch.nextTick = delay == 1;
        pending.put(world, batch);
        return batch;
    }

    private void flush(World world, WorldBatch batch) {
        // A promoted batch's original timer must never consume a newer batch.
        if (!pending.remove(world, batch)) return;
        long start;
        try {
            if (plugin.getServer().getWorld(world.getUID()) != world) {
                throw new IllegalStateException("World unloaded before transfer save: " + world.getName());
            }
            start = System.nanoTime();
            for (Item item : batch.items) {
                if (item.getWorld() != world) throw new IllegalStateException("Transfer item changed worlds");
                var trail = track(item);
                if (trail.crossedWorld) throw new IllegalStateException("Cross-world item history");
                batch.chunks.addAll(trail.previous);
                batch.chunks.add(trail.last);
            }
            if (batch.chunks.isEmpty()) throw new IllegalStateException("Missing transfer chunk");
            checkpoint.persist(world, Set.copyOf(batch.chunks));
        } catch (RuntimeException failure) {
            batch.completeExceptionally(failure);
            return;
        }
        long flushed = System.nanoTime();
        lastSave.put(world.getUID(), flushed);
        batch.complete(null);
        reportTiming(world, batch, start, flushed, System.nanoTime());
    }

    private void reportTiming(World world, WorldBatch batch, long start, long flushed, long finished) {
        var logger = plugin.getLogger();
        if (logger == null) return;
        boolean slow = finished - start >= 50_000_000L;
        Long previous = lastWarning.get(world.getUID());
        boolean warn = slow && (previous == null || finished - previous >= 30_000_000_000L);
        if (!warn && !logger.isLoggable(java.util.logging.Level.FINE)) return;
        if (warn) lastWarning.put(world.getUID(), finished);
        logger.log(warn ? java.util.logging.Level.WARNING : java.util.logging.Level.FINE,
            "Chunk checkpoint world=" + world.getName() + " chunks=" + batch.chunks.size() + " requests=" + batch.requests
            + " chunkMs=" + (flushed - start) / 1_000_000.0
            + " completionMs=" + (finished - flushed) / 1_000_000.0);
    }

    void close() {
        Map.copyOf(pending).forEach(this::flush);
        active.clear();
        trails.clear();
    }
}
