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
import java.util.UUID;

public final class NexusItem {
    public static final Material MATERIAL = Material.RECOVERY_COMPASS;
    static final Material LEGACY_MATERIAL = Material.KNOWLEDGE_BOOK;
    public static final Material ARCHIVE_MATERIAL = Material.BOOK;
    private static final NamespacedKey NEXUS_MODEL = NamespacedKey.fromString("blocknexus:nexus");
    // Current display strings (player-facing)
    public static final String DISPLAY_NAME = "\u00A7r\u00A75Block Nexus";
    public static final String ARCHIVE_DISPLAY_NAME = "\u00A7r\u00A75Block Nexus \u00A77[Archive]";
    public static final String ARCHIVE_LORE = "\u00A7dArchived";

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
        return create(false);
    }

    public static ItemStack create(boolean archiveMode) {
        ItemStack item = new ItemStack(getDisplayMaterial(archiveMode));
        ItemMeta meta = item.getItemMeta();
        if (meta != null) {
            applyCurrentAppearance(meta, archiveMode);

            // Mark the item with an unforgeable PDC tag so players can't spoof it via anvil renames.
            tryTagNexus(meta);

            // Mark as a "new" nexus generation.
            tryTagGeneration(meta, GEN_NORMAL);

            // Set initial slot count.
            NexusPlugin plugin = NexusPlugin.getInstance();
            tryTagSlots(meta, plugin == null ? 1 : plugin.nodeCapacity().base());

            // Bundles add extra vanilla tooltip lines (e.g., "Can hold a mixed stack of items", "Empty").
            // This flag hides those extra item-specific lines while keeping our custom name/lore.
            applyHideAdditionalTooltip(meta);

            item.setItemMeta(meta);
        }
        return item;
    }

    public static Material getDisplayMaterial(boolean archiveMode) {
        return archiveMode ? ARCHIVE_MATERIAL : MATERIAL;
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
        if (item != null && item.getType() == LEGACY_MATERIAL && applyDisplayMode(item, false)) {
            inventory.setItem(hand, item);
        }
    }

    public static boolean applyDisplayMode(ItemStack item, boolean archiveMode) {
        if (item == null || item.getType() == Material.AIR) return false;
        if (!isNexusItem(item)) return false;

        boolean changed = false;
        Material desiredMaterial = getDisplayMaterial(archiveMode);
        ItemMeta meta = item.getItemMeta();

        if (item.getType() != desiredMaterial) {
            item.setType(desiredMaterial);
            if (meta != null) meta = Bukkit.getItemFactory().asMetaFor(meta, desiredMaterial);
            changed = true;
        }

        if (meta == null) {
            meta = item.getItemMeta();
        }
        if (meta == null) return changed;

        if (applyCurrentAppearance(meta, archiveMode)) {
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

    public static void refreshPlayerNexusAppearance(UUID playerUuid, boolean archiveMode) {
        if (playerUuid == null) return;
        Player player = Bukkit.getPlayer(playerUuid);
        if (player == null || !player.isOnline()) return;

        boolean changed = false;
        try {
            PlayerInventory inventory = player.getInventory();
            ItemStack main = inventory.getItemInMainHand();
            if (isNexusItem(main) && applyDisplayMode(main, archiveMode)) {
                inventory.setItemInMainHand(main);
                changed = true;
            }

            ItemStack off = inventory.getItemInOffHand();
            if (isNexusItem(off) && applyDisplayMode(off, archiveMode)) {
                inventory.setItemInOffHand(off);
                changed = true;
            }

            ItemStack[] contents = inventory.getContents();
            for (int i = 0; i < contents.length; i++) {
                ItemStack stack = contents[i];
                if (!isNexusItem(stack)) continue;
                if (applyDisplayMode(stack, archiveMode)) {
                    contents[i] = stack;
                    changed = true;
                }
            }
            if (changed) {
                inventory.setContents(contents);
            }
        } catch (Throwable ignored) {
        }

        try {
            ItemStack[] enderContents = player.getEnderChest().getContents();
            boolean changedEnder = false;
            for (int i = 0; i < enderContents.length; i++) {
                ItemStack stack = enderContents[i];
                if (!isNexusItem(stack)) continue;
                if (applyDisplayMode(stack, archiveMode)) {
                    enderContents[i] = stack;
                    changedEnder = true;
                }
            }
            if (changedEnder) {
                player.getEnderChest().setContents(enderContents);
                changed = true;
            }
        } catch (Throwable ignored) {
        }

        try {
            NexusPlugin plugin = NexusPlugin.getInstance();
            if (plugin != null) {
                plugin.refreshPlacementNexusSnapshotAppearance(playerUuid, archiveMode);
            }
        } catch (Throwable ignored) {
        }

        if (changed) {
            try {
                player.updateInventory();
            } catch (Throwable ignored) {
            }
        }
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

    public static boolean applyCurrentAppearance(ItemMeta meta, boolean archiveMode) {
        if (meta == null) return false;

        boolean changed = applyNameAndModel(meta, archiveMode);
        if (!archiveMode && (!meta.hasMaxStackSize() || meta.getMaxStackSize() != 1)) {
            meta.setMaxStackSize(1);
            changed = true;
        }

        List<String> desiredLore = new ArrayList<>(CURRENT_LORE.size() + (archiveMode ? 1 : 0));
        desiredLore.addAll(CURRENT_LORE);
        if (archiveMode) {
            desiredLore.add(ARCHIVE_LORE);
        }

        List<String> lore = meta.getLore();
        if (lore == null || lore.isEmpty() || !desiredLore.equals(lore)) {
            meta.setLore(desiredLore);
            changed = true;
        }

        return changed;
    }

    public static boolean applyPlacementAppearance(ItemMeta meta, Material material, int storedAmount, boolean archiveMode) {
        return applyPlacementAppearance(meta, material, storedAmount, archiveMode, true, false);
    }

    static boolean applyPlacementAppearance(ItemMeta meta, Material material, int storedAmount, boolean archiveMode,
                                            boolean showStoredAmount, boolean unlimited) {
        if (meta == null) return false;

        boolean changed = applyNameAndModel(meta, archiveMode);

        List<String> desiredLore = new ArrayList<>(CURRENT_LORE.size() + (archiveMode ? 1 : 0) + 2);
        desiredLore.add(CURRENT_LORE.get(0));
        desiredLore.add("\u00A77Selected block: \u00A7f" + prettyName(material));
        if (showStoredAmount) {
            desiredLore.add(unlimited ? "\u00A7bUnlimited placement (Creative)"
                : "\u00A77Blocks stored: \u00A7b" + Math.max(0, storedAmount));
        }
        desiredLore.addAll(CURRENT_LORE.subList(1, CURRENT_LORE.size()));
        if (archiveMode) {
            desiredLore.add(ARCHIVE_LORE);
        }

        List<String> lore = meta.getLore();
        if (lore == null || !desiredLore.equals(lore)) {
            meta.setLore(desiredLore);
            changed = true;
        }

        return changed;
    }

    private static boolean applyNameAndModel(ItemMeta meta, boolean archiveMode) {
        boolean changed = false;
        String displayName = archiveMode ? ARCHIVE_DISPLAY_NAME : DISPLAY_NAME;
        if (!displayName.equals(meta.getDisplayName())) {
            meta.setDisplayName(displayName);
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
        return isNormalNexus(item) && getLegacySlots(item) <= 0 && getSlots(item) != slots
            && setSlots(item, slots);
    }

    /** Returns the largest presentation count on the supplied items. */
    public static int getMaxNormalNexusSlots(Iterable<ItemStack> contents, int defaultSlots) {
        if (contents == null) return Math.max(1, defaultSlots);
        int max = 0;
        for (ItemStack stack : contents) {
            if (!isNexusItem(stack)) continue;
            int slots = getSlots(stack);
            if (slots <= 0) slots = defaultSlots;
            if (slots > max) max = slots;
        }
        return Math.max(1, max == 0 ? defaultSlots : max);
    }

    public static int getGeneration(ItemStack item) {
        if (item == null || item.getType() == Material.AIR) return 0;
        ItemMeta meta = item.getItemMeta();
        if (meta == null) return 0;
        if (NEXUS_GEN_KEY == null) return 0;
        Integer gen = meta.getPersistentDataContainer().get(NEXUS_GEN_KEY, PersistentDataType.INTEGER);
        if (gen == null) gen = meta.getPersistentDataContainer().get(PREVIOUS_GENERATION_KEY, PersistentDataType.INTEGER);
        return gen == null ? 0 : gen;
    }

    public static boolean isNormalNexus(ItemStack item) {
        return isNexusItem(item);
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

    private static String prettyName(Material material) {
        if (material == null) return "Unknown";
        String raw = material.name().toLowerCase(java.util.Locale.ROOT).replace('_', ' ');
        StringBuilder out = new StringBuilder(raw.length());
        boolean upperNext = true;
        for (int i = 0; i < raw.length(); i++) {
            char c = raw.charAt(i);
            if (c == ' ') {
                upperNext = true;
                out.append(c);
                continue;
            }
            out.append(upperNext ? Character.toUpperCase(c) : c);
            upperNext = false;
        }
        return out.toString();
    }
}
