package com.example.blocknexus;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import org.bukkit.configuration.InvalidConfigurationException;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.entity.EntityPickupItemEvent;
import org.bukkit.event.inventory.InventoryClickEvent;
import org.bukkit.event.inventory.InventoryCloseEvent;
import org.bukkit.event.inventory.InventoryDragEvent;
import org.bukkit.event.player.PlayerChangedWorldEvent;
import org.bukkit.event.player.PlayerDropItemEvent;
import org.bukkit.event.player.PlayerInteractEvent;
import org.bukkit.event.player.PlayerItemHeldEvent;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.event.player.PlayerRespawnEvent;
import org.bukkit.event.player.PlayerSwapHandItemsEvent;
import org.bukkit.event.server.PluginDisableEvent;
import org.bukkit.event.server.PluginEnableEvent;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.PlayerInventory;
import org.bukkit.inventory.meta.ItemMeta;
import org.bukkit.inventory.meta.components.CustomModelDataComponent;
import org.bukkit.plugin.Plugin;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

final class BedrockNexusAppearance implements Listener {
    private static final String IDLE = "blocknexus:nexus_idle";
    private static final String ATTUNED = "blocknexus:nexus_attuned";
    private static final String ASSETS = "bedrock/";
    private static final List<String> PACK_FILES = List.of(
        "manifest.json",
        "pack_icon.png",
        "animations/block_nexus.animation.json",
        "attachables/block_nexus.json",
        "attachables/block_nexus_attuned.json",
        "attachables/linked_block_nexus.json",
        "attachables/linked_block_nexus_attuned.json",
        "models/entity/block_nexus.geo.json",
        "textures/item_texture.json",
        "textures/terrain_texture.json",
        "textures/blocks/block_nexus_face.png",
        "textures/blocks/block_nexus_side.png",
        "textures/items/block_nexus.png",
        "textures/items/block_nexus_cube.png",
        "textures/items/unbound_bin.png",
        "textures/items/locked_bin.png",
        "textures/items/locked_ender_chest.png",
        "textures/items/placement_mode.png",
        "textures/items/withdraw_blocks.png",
        "textures/items/networked_bins.png",
        "textures/items/back_arrow.png"
    );
    static final String PACK = "packs/block-nexus.mcpack";
    static final String MAPPINGS = "custom_mappings/block-nexus.json";
    static final String BOOKS = "custom_mappings/block-nexus-books.json";
    private static final Set<String> OUTPUTS = Set.of(PACK, MAPPINGS, BOOKS);
    private static final byte[] NATIVE_BOOKS = "{\"format_version\":2,\"items\":{}}\n".getBytes(StandardCharsets.UTF_8);
    private static boolean installed;
    private final NexusPlugin plugin;
    private final Set<UUID> dirtyHands = new HashSet<>();
    private final Set<UUID> bedrockSessions = new HashSet<>();

    private BedrockNexusAppearance(NexusPlugin plugin) {
        this.plugin = plugin;
    }

    void request(Player player) {
        dirtyHands.add(player.getUniqueId());
    }

    private void refreshSessions() {
        bedrockSessions.clear();
        for (Player player : plugin.getServer().getOnlinePlayers()) request(player);
    }

    void flush(long tick) {
        // Other plugins can write held items without a Bukkit inventory event.
        if (installed && tick % 5 == 0) dirtyHands.addAll(bedrockSessions);
        if (dirtyHands.isEmpty()) return;
        var players = List.copyOf(dirtyHands);
        dirtyHands.clear();
        for (UUID id : players) {
            Player player = plugin.getServer().getPlayer(id);
            if (player == null) {
                bedrockSessions.remove(id);
                continue;
            }
            NexusItem.migrateLegacyHeldItems(player);
            if (installed && BedrockPlayerDetector.isBedrockPlayer(player)) {
                bedrockSessions.add(id);
                refreshHeldNexus(plugin, player);
            } else {
                bedrockSessions.remove(id);
            }
        }
    }

    void shutdown() {
        dirtyHands.clear();
        bedrockSessions.clear();
        installed = false;
    }

    enum MenuPane {
        UNBOUND("blocknexus:unbound_bin"),
        PLACE("blocknexus:placement_mode"),
        WITHDRAW("blocknexus:withdraw_blocks");

        private final String marker;

        MenuPane(String marker) {
            this.marker = marker;
        }

        void apply(ItemMeta meta) {
            if (!installed) return;

            CustomModelDataComponent modelData = meta.getCustomModelDataComponent();
            modelData.setStrings(List.of(marker));
            meta.setCustomModelDataComponent(modelData);
        }
    }

    static BedrockNexusAppearance install(NexusPlugin plugin) {
        var appearance = new BedrockNexusAppearance(plugin);
        plugin.getServer().getPluginManager().registerEvents(appearance, plugin);
        appearance.refreshSessions();
        installed = false;
        Plugin geyser = plugin.getServer().getPluginManager().getPlugin("Geyser-Spigot");
        if (geyser == null || !geyser.isEnabled()) {
            plugin.getLogger().info("Bedrock Nexus pack inactive. Enable Geyser-Spigot on this server for automatic export.");
            return appearance;
        }

        Path directory = geyser.getDataFolder().toPath();
        String version;
        try {
            if (PackPublication.recover(directory, OUTPUTS)) {
                plugin.getLogger().warning("Restored the previous Bedrock Nexus pack and mappings after an interrupted export.");
            }
            var config = new YamlConfiguration();
            Path configFile = directory.resolve("config.yml");
            if (Files.exists(configFile)) config.load(configFile.toFile());
            if (!config.getBoolean("gameplay.enable-custom-content", true)) {
                plugin.getLogger().info("Bedrock Nexus pack inactive. Enable gameplay.enable-custom-content in Geyser and restart.");
                return appearance;
            }
            Class.forName("org.geysermc.geyser.api.item.custom.v2.CustomItemDefinition", false, geyser.getClass().getClassLoader());
            var release = prepare(plugin, directory);
            Runnable unregister = registerNativeVisual(plugin);
            try {
                release.publish(directory, unregister != null);
            } catch (IOException | RuntimeException failure) {
                if (unregister != null) unregister.run();
                throw failure;
            }
            version = release.version();
        } catch (ClassNotFoundException | LinkageError failure) {
            plugin.getLogger().warning("Bedrock Nexus pack unavailable. Geyser " + geyser.getDescription().getVersion()
                + " does not expose the custom item v2 API. Install a compatible Geyser-Spigot build.");
            return appearance;
        } catch (IOException | InvalidConfigurationException | RuntimeException failure) {
            plugin.getLogger().warning("Bedrock Nexus pack unavailable. Check the bundled assets, Geyser config and permissions at "
                + directory + ": " + failure.getMessage());
            return appearance;
        }

        installed = true;
        plugin.getLogger().info("Bedrock Nexus pack " + version + " and its mappings are ready on disk for Geyser "
            + geyser.getDescription().getVersion() + ". Confirm the Geyser startup and pack offer from a Bedrock client.");
        return appearance;
    }

    private static Runnable registerNativeVisual(NexusPlugin plugin) {
        try {
            return BedrockBlockVisual.register(plugin, ATTUNED);
        } catch (ReflectiveOperationException | RuntimeException | LinkageError e) {
            plugin.getLogger().warning("Native Bedrock Nexus appearance is unavailable. Using the attachable: " + e);
            return null;
        }
    }

    record Release(String version, byte[] pack, byte[] mappings, byte[] books) {
        void publish(Path directory, boolean nativeVisual) throws IOException {
            Map<String, byte[]> output = new LinkedHashMap<>();
            output.put(PACK, pack);
            output.put(MAPPINGS, mappings);
            output.put(BOOKS, nativeVisual ? NATIVE_BOOKS : books);
            PackPublication.publishSet(directory, output);
        }
    }

    static Release prepare(NexusPlugin plugin, Path directory) throws IOException {
        Map<String, byte[]> assets = new LinkedHashMap<>();
        for (String asset : PACK_FILES) assets.put(asset, readAsset(plugin, ASSETS + "pack/" + asset));

        byte[] mappings = readAsset(plugin, ASSETS + "mappings.json");
        byte[] bookMappings = readAsset(plugin, ASSETS + "book-mappings.json");
        String version = validate(assets, mappings, bookMappings);
        byte[] pack = PackArchive.write(assets);
        byte[] previous = PackPublication.read(directory.resolve(PACK));
        if (previous != null) {
            try {
                var existing = PackArchive.read(directory.resolve(PACK));
                if (sameAssets(assets, existing)) pack = previous;
            } catch (IOException ignored) {
                // Replace an invalid old archive only after the complete candidate validates.
            }
        }

        return new Release(version, pack, mappings, bookMappings);
    }

    private static boolean sameAssets(Map<String, byte[]> candidate, Map<String, byte[]> existing) {
        return candidate.keySet().equals(existing.keySet()) && candidate.entrySet().stream()
            .allMatch(file -> Arrays.equals(file.getValue(), existing.get(file.getKey())));
    }

    static String validate(Map<String, byte[]> assets, byte[] mappings, byte[] books) throws IOException {
        PackArchive.validateAssets(assets);
        try {
            JsonObject manifest = assetJson(assets, "manifest.json");
            if (manifest.get("format_version").getAsInt() != 2) throw new IOException("Expected Bedrock manifest format 2");
            JsonObject header = manifest.getAsJsonObject("header");
            UUID uuid = UUID.fromString(header.get("uuid").getAsString());
            List<Integer> version = version(header, "version");
            version(header, "min_engine_version");
            var modules = manifest.getAsJsonArray("modules");
            if (modules.size() != 1) throw new IOException("Expected one Bedrock resources module");
            var module = modules.get(0).getAsJsonObject();
            if (!module.get("type").getAsString().equals("resources")
                || UUID.fromString(module.get("uuid").getAsString()).equals(uuid)
                || !version.equals(version(module, "version"))) {
                throw new IOException("Invalid Bedrock resources module or version");
            }

            var icons = validateTextures(assets, "textures/item_texture.json");
            var terrain = validateTextures(assets, "textures/terrain_texture.json");
            if (!terrain.containsAll(Set.of("block_nexus_face", "block_nexus_side")) || !icons.contains("blocknexus:nexus")) {
                throw new IOException("Missing native Bedrock Nexus textures");
            }
            var identifiers = new HashSet<String>();
            validateMappings(mappings, MAPPINGS, icons, identifiers);
            var attachableIds = new HashSet<String>();
            validateMappings(books, BOOKS, icons, attachableIds);
            if (attachableIds.stream().anyMatch(id -> !identifiers.add(id))) throw new IOException("Duplicate Bedrock mapping ID");

            var geometry = assetJson(assets, "models/entity/block_nexus.geo.json").getAsJsonArray("minecraft:geometry");
            var geometryIds = new HashSet<String>();
            for (var model : geometry) {
                geometryIds.add(model.getAsJsonObject().getAsJsonObject("description").get("identifier").getAsString());
            }
            var animations = assetJson(assets, "animations/block_nexus.animation.json").getAsJsonObject("animations").keySet();
            var found = new HashSet<String>();
            for (String path : PACK_FILES) {
                if (!path.startsWith("attachables/")) continue;
                var description = assetJson(assets, path).getAsJsonObject("minecraft:attachable").getAsJsonObject("description");
                found.add(description.get("identifier").getAsString());
                for (var texture : description.getAsJsonObject("textures").entrySet()) {
                    String texturePath = texture.getValue().getAsString();
                    if (!texturePath.equals("textures/misc/enchanted_item_glint")) PackArchive.require(assets, texturePath + ".png");
                }
                for (var link : description.getAsJsonObject("geometry").entrySet()) {
                    if (!geometryIds.contains(link.getValue().getAsString())) throw new IOException("Missing Bedrock geometry in " + path);
                }
                for (var link : description.getAsJsonObject("animations").entrySet()) {
                    if (!animations.contains(link.getValue().getAsString())) throw new IOException("Missing Bedrock animation in " + path);
                }
            }
            if (!found.equals(attachableIds)) throw new IOException("Bedrock book mappings and attachables differ");
            return String.join(".", version.stream().map(String::valueOf).toList());
        } catch (RuntimeException failure) {
            throw new IOException("Invalid Bedrock pack manifest, texture atlas or mapping", failure);
        }
    }

    private static List<Integer> version(JsonObject object, String key) throws IOException {
        var array = object.getAsJsonArray(key);
        if (array.size() != 3) throw new IOException("Invalid Bedrock " + key);
        List<Integer> result = new ArrayList<>();
        for (JsonElement n : array) {
            if (!n.isJsonPrimitive() || !n.getAsJsonPrimitive().isNumber() || !n.getAsString().matches("[0-9]+")) {
                throw new IOException("Invalid Bedrock " + key);
            }
            result.add(n.getAsInt());
        }
        return result;
    }

    private static JsonObject assetJson(Map<String, byte[]> assets, String path) throws IOException {
        return PackArchive.json(PackArchive.require(assets, path), path);
    }

    private static Set<String> validateTextures(Map<String, byte[]> assets, String path) throws IOException {
        var textures = assetJson(assets, path).getAsJsonObject("texture_data");
        for (var texture : textures.entrySet()) {
            String asset = texture.getValue().getAsJsonObject().get("textures").getAsString();
            PackArchive.require(assets, asset + ".png");
        }
        return textures.keySet();
    }

    private static void validateMappings(byte[] contents, String path, Set<String> icons, Set<String> ids) throws IOException {
        var mappings = PackArchive.json(contents, path);
        if (mappings.get("format_version").getAsInt() != 2) throw new IOException("Expected mapping format 2 in " + path);
        for (var item : mappings.getAsJsonObject("items").entrySet()) {
            for (var definition : item.getValue().getAsJsonArray()) {
                JsonObject entry = definition.getAsJsonObject();
                String id = entry.get("bedrock_identifier").getAsString();
                String icon = entry.getAsJsonObject("bedrock_options").get("icon").getAsString();
                if (!ids.add(id) || !icons.contains(icon)) throw new IOException("Invalid Bedrock mapping " + id + " in " + path);
            }
        }
    }

    private static byte[] readAsset(NexusPlugin plugin, String path) throws IOException {
        try (InputStream resource = plugin.getResource(path)) {
            if (resource == null) throw new IOException("Missing bundled resource " + path);
            byte[] bytes = resource.readNBytes(PackArchive.MAX_BYTES + 1);
            if (bytes.length == 0 || bytes.length > PackArchive.MAX_BYTES) throw new IOException("Invalid asset size " + path);
            return bytes;
        }
    }

    private static void refreshHeldNexus(NexusPlugin plugin, Player player) {
        PlayerInventory inventory = player.getInventory();
        ItemStack main = inventory.getItemInMainHand();
        ItemStack off = inventory.getItemInOffHand();
        boolean mainNexus = NexusItem.isNexusItem(main);
        boolean offNexus = NexusItem.isNexusItem(off);
        if (!mainNexus && !offNexus) return;

        String appearance = plugin.getNexusModeManager().isPlacementModeEnabled(player.getUniqueId()) ? ATTUNED : IDLE;
        if (mainNexus && setAppearance(main, appearance, false)) inventory.setItemInMainHand(main);
        if (offNexus && setAppearance(off, appearance, false)) inventory.setItemInOffHand(off);
    }

    static boolean clearAttunement(ItemStack item) {
        return setAttunement(item, false);
    }

    static boolean setAttunement(ItemStack item, boolean attuned) {
        return installed && NexusItem.isNexusItem(item) && setAppearance(item, attuned ? ATTUNED : IDLE, !attuned);
    }

    private static boolean setAppearance(ItemStack item, String appearance, boolean onlyIfAttuned) {
        ItemMeta meta = item.getItemMeta();
        if (meta == null || (onlyIfAttuned && !meta.hasCustomModelDataComponent())) return false;
        CustomModelDataComponent modelData = meta.getCustomModelDataComponent();
        List<String> existing = modelData.getStrings();
        String current = existing.isEmpty() ? null : existing.getFirst();
        if (appearance.equals(current) || (onlyIfAttuned && !ATTUNED.equals(current))) return false;

        List<String> strings = new ArrayList<>(existing);
        if (strings.isEmpty()) {
            strings.add(appearance);
        } else if (IDLE.equals(current) || ATTUNED.equals(current)) {
            strings.set(0, appearance);
        } else {
            // The first string belongs to another custom item mapping.
            return false;
        }
        modelData.setStrings(strings);
        meta.setCustomModelDataComponent(modelData);
        return item.setItemMeta(meta);
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onJoin(PlayerJoinEvent event) {
        request(event.getPlayer());
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onQuit(PlayerQuitEvent event) {
        UUID id = event.getPlayer().getUniqueId();
        dirtyHands.remove(id);
        bedrockSessions.remove(id);
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onIntegrationEnable(PluginEnableEvent event) {
        if (BedrockPlayerDetector.isIntegration(event.getPlugin())) refreshSessions();
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onIntegrationDisable(PluginDisableEvent event) {
        if (BedrockPlayerDetector.isIntegration(event.getPlugin())) refreshSessions();
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onRespawn(PlayerRespawnEvent event) {
        request(event.getPlayer());
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onWorldChange(PlayerChangedWorldEvent event) {
        request(event.getPlayer());
    }

    @EventHandler(ignoreCancelled = true, priority = EventPriority.MONITOR)
    public void onHeld(PlayerItemHeldEvent event) {
        request(event.getPlayer());
    }

    @EventHandler(ignoreCancelled = true, priority = EventPriority.MONITOR)
    public void onSwap(PlayerSwapHandItemsEvent event) {
        request(event.getPlayer());
    }

    @EventHandler(ignoreCancelled = true, priority = EventPriority.MONITOR)
    public void onClick(InventoryClickEvent event) {
        if (event.getWhoClicked() instanceof Player player) request(player);
    }

    @EventHandler(ignoreCancelled = true, priority = EventPriority.MONITOR)
    public void onDrag(InventoryDragEvent event) {
        if (event.getWhoClicked() instanceof Player player) request(player);
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onClose(InventoryCloseEvent event) {
        if (event.getPlayer() instanceof Player player) request(player);
    }

    @EventHandler(ignoreCancelled = true, priority = EventPriority.MONITOR)
    public void onPickup(EntityPickupItemEvent event) {
        if (event.getEntity() instanceof Player player) request(player);
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onUse(PlayerInteractEvent event) {
        request(event.getPlayer());
    }

    @EventHandler(ignoreCancelled = true, priority = EventPriority.MONITOR)
    public void onDrop(PlayerDropItemEvent event) {
        request(event.getPlayer());
        ItemStack item = event.getItemDrop().getItemStack();
        if (clearAttunement(item)) event.getItemDrop().setItemStack(item);
    }
}
