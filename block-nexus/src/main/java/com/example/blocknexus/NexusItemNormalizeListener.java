package com.example.blocknexus;

import org.bukkit.Bukkit;
import org.bukkit.NamespacedKey;
import org.bukkit.block.ShulkerBox;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.Listener;
import org.bukkit.event.player.PlayerChangedWorldEvent;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.inventory.Inventory;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.meta.BlockStateMeta;
import org.bukkit.inventory.meta.ItemMeta;
import org.bukkit.persistence.PersistentDataType;

public class NexusItemNormalizeListener implements Listener {
    private static final int MAX_CONTAINER_DEPTH = 4;
    private static final NamespacedKey LEGACY_CAPACITY_MIGRATED = NexusPlugin.nexusKey("legacy_capacity_migrated");

    private final NexusPlugin plugin;

    public NexusItemNormalizeListener(NexusPlugin plugin) {
        this.plugin = plugin;
    }

    @EventHandler
    public void onJoin(PlayerJoinEvent event) {
        // Wait for the player's inventories to be ready.
        Bukkit.getScheduler().runTask(plugin, () -> {
            Player player = event.getPlayer();
            if (player.isOnline()) normalizePlayerItems(player);
        });
    }

    @EventHandler
    public void onWorldChange(PlayerChangedWorldEvent event) {
        Player player = event.getPlayer();
        plugin.syncNexusItemsToStoredSlots(player, plugin.getWorldGroupName(player));
    }

    void normalizePlayerItems(Player player) {
        Inventory inventory = player.getInventory();
        Inventory ender = player.getEnderChest();
        ItemStack[] carried = inventory.getContents();
        ItemStack[] stored = ender.getContents();
        String group = plugin.getWorldGroupName(player);
        var playerTags = player.getPersistentDataContainer();

        boolean migrated = playerTags.has(LEGACY_CAPACITY_MIGRATED, PersistentDataType.BYTE);
        int legacySlots = migrated ? 0 : Math.max(findLegacySlots(carried, 0), findLegacySlots(stored, 0));
        boolean canNormalizeLegacy = true;
        if (legacySlots > 0) {
            // Historical books were portable. Import once into the current group if its ledger has no capacity entry.
            canNormalizeLegacy = plugin.getStorageManager().importLegacySlots(group, player.getUniqueId(),
                plugin.nodeCapacity().unlocked(legacySlots));
            if (canNormalizeLegacy) playerTags.set(LEGACY_CAPACITY_MIGRATED, PersistentDataType.BYTE, (byte) 1);
        }

        int slots = plugin.unlockedNodes(group, player.getUniqueId());
        if (normalizeContents(carried, 0, slots, canNormalizeLegacy)) inventory.setContents(carried);
        if (normalizeContents(stored, 0, slots, canNormalizeLegacy)) ender.setContents(stored);
    }

    private int findLegacySlots(ItemStack[] contents, int depth) {
        int max = 0;
        for (ItemStack item : contents) {
            if (item == null || item.getType().isAir()) continue;
            max = Math.max(max, NexusItem.getLegacySlots(item));
            if (depth < MAX_CONTAINER_DEPTH && shulkerMeta(item) instanceof BlockStateMeta meta) {
                if (meta.getBlockState() instanceof ShulkerBox box) {
                    max = Math.max(max, findLegacySlots(box.getInventory().getContents(), depth + 1));
                }
            }
        }
        return max;
    }

    private boolean normalizeContents(ItemStack[] contents, int depth, int slots, boolean canNormalizeLegacy) {
        boolean changed = false;
        for (ItemStack item : contents) {
            if (item == null || item.getType().isAir()) continue;

            if (NexusItem.isNexusItem(item)) {
                if (canNormalizeLegacy || NexusItem.getLegacySlots(item) <= 0) changed |= normalize(item, slots);
            } else if (depth < MAX_CONTAINER_DEPTH && shulkerMeta(item) instanceof BlockStateMeta meta
                && meta.getBlockState() instanceof ShulkerBox box) {
                Inventory inventory = box.getInventory();
                ItemStack[] inner = inventory.getContents();
                if (normalizeContents(inner, depth + 1, slots, canNormalizeLegacy)) {
                    inventory.setContents(inner);
                    meta.setBlockState(box);
                    item.setItemMeta(meta);
                    changed = true;
                }
            }
        }
        return changed;
    }

    private static ItemMeta shulkerMeta(ItemStack item) {
        return item.getType().name().endsWith("SHULKER_BOX") ? item.getItemMeta() : null;
    }

    private boolean normalize(ItemStack item, int slots) {
        ItemMeta meta = item.getItemMeta();
        boolean changed = NexusItem.tryTagNexus(meta);
        changed |= NexusItem.tryTagGeneration(meta, 2);
        changed |= NexusItem.tryTagSlots(meta, slots);
        if (changed) item.setItemMeta(meta);
        if (NexusItem.getSlots(item) != slots) changed |= NexusItem.setSlots(item, slots);

        changed |= NexusItem.applyDisplayMode(item, false);
        changed |= NexusItem.setGlint(item, false);
        changed |= BedrockNexusAppearance.clearAttunement(item);
        return changed;
    }
}
