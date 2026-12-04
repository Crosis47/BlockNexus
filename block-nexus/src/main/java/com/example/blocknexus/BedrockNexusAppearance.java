package com.example.blocknexus;

import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.player.PlayerDropItemEvent;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.PlayerInventory;
import org.bukkit.inventory.meta.ItemMeta;
import org.bukkit.inventory.meta.components.CustomModelDataComponent;
import org.bukkit.plugin.Plugin;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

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
    private static boolean installed;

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

    static void install(NexusPlugin plugin) {
        installed = false;
        Plugin geyser = plugin.getServer().getPluginManager().getPlugin("Geyser-Spigot");
        if (geyser == null || !geyser.isEnabled()) return;

        Path directory = geyser.getDataFolder().toPath();
        if (!YamlConfiguration.loadConfiguration(directory.resolve("config.yml").toFile())
            .getBoolean("gameplay.enable-custom-content", true)) return;

        try {
            Class.forName("org.geysermc.geyser.api.item.custom.v2.CustomItemDefinition", false, geyser.getClass().getClassLoader());
            installFile(directory.resolve("packs/block-nexus.mcpack"), buildPack(plugin));
            installFile(directory.resolve("custom_mappings/block-nexus.json"), readAsset(plugin, ASSETS + "mappings.json"));
            byte[] bookMappings = registerNativeVisual(plugin)
                ? "{\"format_version\":2,\"items\":{}}\n".getBytes(StandardCharsets.UTF_8)
                : readAsset(plugin, ASSETS + "book-mappings.json");
            installFile(directory.resolve("custom_mappings/block-nexus-books.json"), bookMappings);
        } catch (ClassNotFoundException | LinkageError ignored) {
            return;
        } catch (IOException e) {
            plugin.getLogger().warning("Could not install the Bedrock Nexus appearance: " + e.getMessage());
            return;
        }

        installed = true;
        plugin.getServer().getPluginManager().registerEvents(new BedrockNexusAppearance(), plugin);
        plugin.getServer().getScheduler().runTaskTimer(plugin, () -> {
            for (Player player : plugin.getServer().getOnlinePlayers()) {
                refreshHeldNexus(plugin, player);
            }
        }, 1L, 5L);
        plugin.getLogger().info("Bundled Bedrock Nexus appearance is available to Geyser.");
    }

    private static boolean registerNativeVisual(NexusPlugin plugin) {
        try {
            BedrockBlockVisual.register(plugin, ATTUNED);
            return true;
        } catch (ReflectiveOperationException | RuntimeException | LinkageError e) {
            plugin.getLogger().warning("Native Bedrock Nexus appearance is unavailable. Using the attachable: " + e);
            return false;
        }
    }

    private static byte[] buildPack(NexusPlugin plugin) throws IOException {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (ZipOutputStream archive = new ZipOutputStream(bytes)) {
            for (String file : PACK_FILES) {
                ZipEntry entry = new ZipEntry(file);
                entry.setTime(0L);
                archive.putNextEntry(entry);
                archive.write(readAsset(plugin, ASSETS + "pack/" + file));
                archive.closeEntry();
            }
        }
        return bytes.toByteArray();
    }

    private static byte[] readAsset(NexusPlugin plugin, String path) throws IOException {
        try (InputStream resource = plugin.getResource(path)) {
            if (resource == null) throw new IOException("Missing bundled resource " + path);
            return resource.readAllBytes();
        }
    }

    private static void installFile(Path file, byte[] contents) throws IOException {
        if (Files.isRegularFile(file) && Arrays.equals(contents, Files.readAllBytes(file))) return;
        Files.createDirectories(file.getParent());
        Files.write(file, contents);
    }

    private static void refreshHeldNexus(NexusPlugin plugin, Player player) {
        PlayerInventory inventory = player.getInventory();
        ItemStack main = inventory.getItemInMainHand();
        ItemStack off = inventory.getItemInOffHand();
        boolean mainNexus = NexusItem.isNexusItem(main);
        boolean offNexus = NexusItem.isNexusItem(off);
        if ((!mainNexus && !offNexus) || !BedrockPlayerDetector.isBedrockPlayer(player)) return;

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
        List<String> strings = new ArrayList<>(modelData.getStrings());
        String current = strings.isEmpty() ? null : strings.get(0);
        if (appearance.equals(current) || (onlyIfAttuned && !ATTUNED.equals(current))) return false;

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

    @EventHandler(ignoreCancelled = true, priority = EventPriority.MONITOR)
    public void onDrop(PlayerDropItemEvent event) {
        ItemStack item = event.getItemDrop().getItemStack();
        if (clearAttunement(item)) event.getItemDrop().setItemStack(item);
    }
}
