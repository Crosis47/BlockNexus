package com.example.blocknexus;

import org.bukkit.Bukkit;
import org.bukkit.Material;
import org.bukkit.NamespacedKey;
import org.bukkit.enchantments.Enchantment;
import org.bukkit.entity.Player;
import org.bukkit.inventory.EquipmentSlot;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.ItemFlag;
import org.bukkit.inventory.PlayerInventory;
import org.bukkit.inventory.meta.ItemMeta;
import org.bukkit.persistence.PersistentDataContainer;
import org.bukkit.persistence.PersistentDataType;
import org.bukkit.plugin.java.JavaPlugin;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

public final class NexusItem {
    public static final Material MATERIAL = Material.RECOVERY_COMPASS;
    static final Material LEGACY_MATERIAL = Material.KNOWLEDGE_BOOK;
    private static final NamespacedKey NEXUS_MODEL = NamespacedKey.fromString("blocknexus:nexus");
    // Current display strings (player-facing)
    public static final String DISPLAY_NAME = "\u00A7r\u00A75Block Nexus";

    private static final List<String> CURRENT_LORE = List.of(
        "\u00A78\u00A7oA mountain sleeps behind its seams.",
        "\u00A77Store building blocks in its nodes.",
        "\u00A77Withdraw them or build from storage."
    );

    private static NamespacedKey NEXUS_KEY;
    private static NamespacedKey NEXUS_GEN_KEY;
    private static NamespacedKey NEXUS_SLOTS_KEY;

    // Keys found on books already issued before the namespace was finalized.
    private static final NamespacedKey PREVIOUS_ITEM_KEY = NamespacedKey.fromString("tomeofechoes:pocket_item");
    private static final NamespacedKey PREVIOUS_GENERATION_KEY = NamespacedKey.fromString("tomeofechoes:pocket_gen");
    private static final NamespacedKey PREVIOUS_BIN_COUNT_KEY = NamespacedKey.fromString("tomeofechoes:pocket_slots");

    private static final int GEN_NORMAL = 2;

    private NexusItem() {
    }

    public static void init(JavaPlugin plugin) {
        if (plugin == null) return;
        if (NEXUS_KEY != null) return;
        NEXUS_KEY = NexusPlugin.nexusKey("nexus_item");
        NEXUS_GEN_KEY = NexusPlugin.nexusKey("nexus_gen");
        NEXUS_SLOTS_KEY = NexusPlugin.nexusKey("nexus_slots");
    }

    public static ItemStack create() {
        ItemStack item = new ItemStack(MATERIAL);
        ItemMeta meta = item.getItemMeta();
        if (meta != null) {
            applyCurrentAppearance(meta);

            // Mark the item with an unforgeable PDC tag so players can't spoof it via anvil renames.
            tryTagNexus(meta);

            // Mark as a "new" nexus generation.
            tryTagGeneration(meta, GEN_NORMAL);

            // Set initial slot count.
            NexusPlugin plugin = NexusPlugin.getInstance();
            tryTagSlots(meta, plugin == null ? 1 : plugin.nodeCapacity().base());

            applyHideAdditionalTooltip(meta);

            item.setItemMeta(meta);
        }
        return item;
    }

    static boolean isNormalCarrier(Material material) {
        return material == MATERIAL || material == LEGACY_MATERIAL;
    }

    static void migrateLegacyHeldItems(Player player) {
        PlayerInventory inventory = player.getInventory();
        migrateLegacyHand(inventory, EquipmentSlot.HAND);
        migrateLegacyHand(inventory, EquipmentSlot.OFF_HAND);
    }

    private static void migrateLegacyHand(PlayerInventory inventory, EquipmentSlot hand) {
        ItemStack item = inventory.getItem(hand);
        if (item != null && item.getType() == LEGACY_MATERIAL && applyDisplayMode(item)) {
            inventory.setItem(hand, item);
        }
    }

    public static boolean applyDisplayMode(ItemStack item) {
        if (item == null || item.getType() == Material.AIR) return false;
        if (!isNexusItem(item)) return false;

        boolean changed = false;
        ItemMeta meta = item.getItemMeta();

        if (item.getType() != MATERIAL) {
            item.setType(MATERIAL);
            if (meta != null) meta = Bukkit.getItemFactory().asMetaFor(meta, MATERIAL);
            changed = true;
        }

        if (meta == null) {
            meta = item.getItemMeta();
        }
        if (meta == null) return changed;

        if (applyCurrentAppearance(meta)) {
            changed = true;
        }

        try {
            ItemFlag flag = ItemFlag.valueOf("HIDE_ADDITIONAL_TOOLTIP");
            if (!meta.getItemFlags().contains(flag)) {
                meta.addItemFlags(flag);
                changed = true;
            }
        } catch (IllegalArgumentException ignored) {
        }

        if (changed) {
            item.setItemMeta(meta);
        }
        return changed;
    }

    public static boolean setGlint(ItemStack item, boolean enabled) {
        if (item == null || item.getType().isAir()) return false;
        ItemMeta meta = item.getItemMeta();
        if (meta == null) return false;

        boolean changed = false;
        // Older versions used a hidden Unbreaking I enchantment for the visual effect.
        if (meta.getEnchantLevel(Enchantment.UNBREAKING) == 1 && meta.hasItemFlag(ItemFlag.HIDE_ENCHANTS)) {
            meta.removeEnchant(Enchantment.UNBREAKING);
            if (meta.getEnchants().isEmpty()) meta.removeItemFlags(ItemFlag.HIDE_ENCHANTS);
            changed = true;
        }

        Boolean current = meta.hasEnchantmentGlintOverride() ? meta.getEnchantmentGlintOverride() : null;
        Boolean desired = enabled ? Boolean.TRUE : null;
        if (!Objects.equals(current, desired)) {
            meta.setEnchantmentGlintOverride(desired);
            changed = true;
        }

        return changed && item.setItemMeta(meta);
    }

    public static boolean applyCurrentAppearance(ItemMeta meta) {
        if (meta == null) return false;

        boolean changed = applyNameAndModel(meta);
        if (!meta.hasMaxStackSize() || meta.getMaxStackSize() != 1) {
            meta.setMaxStackSize(1);
            changed = true;
        }

        List<String> lore = meta.getLore();
        if (!CURRENT_LORE.equals(lore)) {
            meta.setLore(CURRENT_LORE);
            changed = true;
        }

        return changed;
    }

    static boolean applyPlacementAppearance(ItemMeta meta, Material material, int storedAmount,
                                            boolean showStoredAmount, boolean unlimited) {
        if (meta == null) return false;

        boolean changed = applyNameAndModel(meta);

        List<String> desiredLore = new ArrayList<>(CURRENT_LORE.size() + 2);
        desiredLore.add(CURRENT_LORE.get(0));
        desiredLore.add("\u00A77Selected block: \u00A7f" + NexusGUI.prettyName(material));
        if (showStoredAmount) {
            desiredLore.add(unlimited ? "\u00A7bUnlimited placement (Creative)"
                : "\u00A77Blocks stored: \u00A7b" + Math.max(0, storedAmount));
        }
        desiredLore.addAll(CURRENT_LORE.subList(1, CURRENT_LORE.size()));

        List<String> lore = meta.getLore();
        if (lore == null || !desiredLore.equals(lore)) {
            meta.setLore(desiredLore);
            changed = true;
        }

        return changed;
    }

    private static boolean applyNameAndModel(ItemMeta meta) {
        boolean changed = false;
        if (!DISPLAY_NAME.equals(meta.getDisplayName())) {
            meta.setDisplayName(DISPLAY_NAME);
            changed = true;
        }
        if (!NEXUS_MODEL.equals(meta.getItemModel())) {
            meta.setItemModel(NEXUS_MODEL);
            changed = true;
        }
        return changed;
    }

    private static void applyHideAdditionalTooltip(ItemMeta meta) {
        try {
            ItemFlag flag = ItemFlag.valueOf("HIDE_ADDITIONAL_TOOLTIP");
            meta.addItemFlags(flag);
        } catch (IllegalArgumentException ignored) {
            // Server API doesn't expose this flag (or uses a different name) — nothing we can do here.
        }
    }

    public static boolean tryTagNexus(ItemMeta meta) {
        if (meta == null) return false;
        if (NEXUS_KEY == null) {
            // Safety net: init might not have been called yet.
            NexusPlugin plugin = NexusPlugin.getInstance();
            if (plugin != null) init(plugin);
        }
        if (NEXUS_KEY == null) return false;

        PersistentDataContainer pdc = meta.getPersistentDataContainer();
        if (pdc.has(NEXUS_KEY, PersistentDataType.BYTE)) return false;
        pdc.set(NEXUS_KEY, PersistentDataType.BYTE, (byte) 1);
        pdc.remove(PREVIOUS_ITEM_KEY);
        return true;
    }

    public static boolean tryTagGeneration(ItemMeta meta, int generation) {
        if (meta == null) return false;
        if (NEXUS_GEN_KEY == null) {
            NexusPlugin plugin = NexusPlugin.getInstance();
            if (plugin != null) init(plugin);
        }
        if (NEXUS_GEN_KEY == null) return false;

        PersistentDataContainer pdc = meta.getPersistentDataContainer();
        Integer existing = pdc.get(NEXUS_GEN_KEY, PersistentDataType.INTEGER);
        if (existing != null && existing == generation) return false;
        pdc.set(NEXUS_GEN_KEY, PersistentDataType.INTEGER, generation);
        pdc.remove(PREVIOUS_GENERATION_KEY);
        return true;
    }

    public static boolean tryTagSlots(ItemMeta meta, int slots) {
        if (meta == null) return false;
        if (NEXUS_SLOTS_KEY == null) {
            NexusPlugin plugin = NexusPlugin.getInstance();
            if (plugin != null) init(plugin);
        }
        if (NEXUS_SLOTS_KEY == null) return false;

        int clamped = Math.clamp(slots, 1, NexusCapacity.TAG_LIMIT);
        PersistentDataContainer pdc = meta.getPersistentDataContainer();
        Integer existing = pdc.get(NEXUS_SLOTS_KEY, PersistentDataType.INTEGER);
        if (existing != null) return false;
        pdc.set(NEXUS_SLOTS_KEY, PersistentDataType.INTEGER, clamped);
        pdc.remove(PREVIOUS_BIN_COUNT_KEY);
        return true;
    }

    public static int getSlots(ItemStack item) {
        if (item == null || item.getType() == Material.AIR) return 0;
        ItemMeta meta = item.getItemMeta();
        if (meta == null) return 0;
        if (NEXUS_SLOTS_KEY == null) return 0;
        Integer slots = meta.getPersistentDataContainer().get(NEXUS_SLOTS_KEY, PersistentDataType.INTEGER);
        if (slots == null) slots = meta.getPersistentDataContainer().get(PREVIOUS_BIN_COUNT_KEY, PersistentDataType.INTEGER);
        return slots == null ? 0 : slots;
    }

    public static boolean setSlots(ItemStack item, int slots) {
        if (item == null || item.getType() == Material.AIR) return false;
        ItemMeta meta = item.getItemMeta();
        if (meta == null) return false;
        if (NEXUS_SLOTS_KEY == null) {
            NexusPlugin plugin = NexusPlugin.getInstance();
            if (plugin != null) init(plugin);
        }
        if (NEXUS_SLOTS_KEY == null) return false;

        int clamped = Math.clamp(slots, 1, NexusCapacity.TAG_LIMIT);
        meta.getPersistentDataContainer().set(NEXUS_SLOTS_KEY, PersistentDataType.INTEGER, clamped);
        meta.getPersistentDataContainer().remove(PREVIOUS_BIN_COUNT_KEY);
        item.setItemMeta(meta);
        return true;
    }

    static int getLegacySlots(ItemStack item) {
        if (!isNexusItem(item) || !isNormalCarrier(item.getType())) return 0;
        PersistentDataContainer tags = item.getItemMeta().getPersistentDataContainer();
        if (tags.has(NEXUS_SLOTS_KEY) || !tags.has(PREVIOUS_ITEM_KEY, PersistentDataType.BYTE)) return 0;
        return tags.getOrDefault(PREVIOUS_BIN_COUNT_KEY, PersistentDataType.INTEGER, 0);
    }

    static boolean syncSlots(ItemStack item, int slots) {
        // Leave historical tags for the join migration to examine.
        return isNexusItem(item) && getLegacySlots(item) <= 0 && getSlots(item) != slots
            && setSlots(item, slots);
    }

    public static boolean isNexusItem(ItemStack item) {
        if (item == null || item.getType() == Material.AIR) return false;
        if (!item.hasItemMeta()) return false;
        ItemMeta meta = item.getItemMeta();

        if (meta == null) return false;

        // Primary identification: PDC marker (authoritative, regardless of base item type).
        if (NEXUS_KEY != null && meta.getPersistentDataContainer().has(NEXUS_KEY, PersistentDataType.BYTE)) return true;

        return meta.getPersistentDataContainer().has(PREVIOUS_ITEM_KEY, PersistentDataType.BYTE);
    }

}
