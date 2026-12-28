package com.example.blocknexus;

import org.bukkit.Keyed;
import org.bukkit.NamespacedKey;
import org.bukkit.entity.Item;
import org.bukkit.entity.Player;
import org.bukkit.entity.HumanEntity;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.block.CrafterCraftEvent;
import org.bukkit.event.inventory.CraftItemEvent;
import org.bukkit.event.inventory.InventoryClickEvent;
import org.bukkit.event.inventory.InventoryCloseEvent;
import org.bukkit.event.inventory.InventoryDragEvent;
import org.bukkit.event.inventory.PrepareItemCraftEvent;
import org.bukkit.event.player.PlayerDropItemEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.inventory.CraftingInventory;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.Recipe;
import org.bukkit.persistence.PersistentDataType;

import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

public final class NexusUpgradeListener implements Listener {
    private static final NamespacedKey CRAFT_ATTEMPT = NexusPlugin.nexusKey("upgrade_craft_attempt");
    private final NexusPlugin plugin;
    private final Map<UUID, PendingUpgrade> pending = new HashMap<>();

    private static final class PendingUpgrade {
        final Player player;
        final CraftItemEvent click;
        final ItemStack[] ingredients;
        final ItemStack result;
        final DurableTransfers.Observation reservation;
        Item drop;

        PendingUpgrade(Player player, CraftItemEvent click, ItemStack[] ingredients, ItemStack result,
                       DurableTransfers.Observation reservation) {
            this.player = player;
            this.click = click;
            this.ingredients = ingredients;
            this.result = result;
            this.reservation = reservation;
        }
    }

    private static final String PERM_USE = "blocknexus.use";
    private static final String PERM_UPGRADE = "blocknexus.upgrade";
    private static final String PERM_UPGRADE_DIAMOND = "blocknexus.upgrade.diamond";

    public NexusUpgradeListener(NexusPlugin plugin) {
        this.plugin = plugin;
    }

    @EventHandler(priority = EventPriority.HIGHEST)
    public void onPrepareBaseNexusCraft(PrepareItemCraftEvent event) {
        if (plugin == null || !isBaseNexusRecipe(event.getRecipe())) return;

        CraftingInventory inv = event.getInventory();
        if (inv == null) return;

        Player player = null;
        try {
            for (HumanEntity viewer : inv.getViewers()) {
                if (viewer instanceof Player) {
                    player = (Player) viewer;
                    break;
                }
            }
        } catch (Throwable ignored) {
        }
        if (player == null) return;

        // Permission gate: if they can't use the nexus, they also can't craft it.
        try {
            if (!player.hasPermission(PERM_USE)) {
                inv.setResult(null);
                return;
            }
        } catch (Throwable ignored) {
            inv.setResult(null);
            return;
        }

        ItemStack result = inv.getResult();
        if (!NexusItem.isNexusItem(result)) return;

        int desiredSlots = plugin.unlockedNodes(plugin.getWorldGroupName(player), player.getUniqueId());

        int currentSlots = NexusItem.getSlots(result);
        if (currentSlots == desiredSlots) return;

        ItemStack upgraded = result.clone();
        upgraded.setAmount(1);
        NexusItem.setSlots(upgraded, desiredSlots);
        inv.setResult(upgraded);
    }

    @EventHandler(ignoreCancelled = true, priority = EventPriority.HIGHEST)
    public void onCraftBaseNexusPermissionGate(CraftItemEvent event) {
        if (plugin == null || !isBaseNexusRecipe(event.getRecipe())) return;
        if (!(event.getWhoClicked() instanceof Player)) return;

        Player player = (Player) event.getWhoClicked();
        try {
            if (player.hasPermission(PERM_USE)) return;
        } catch (Throwable ignored) {
            // If permission checks fail, default to blocking.
        }

        CraftingInventory inv = event.getInventory();
        if (inv == null) return;

        ItemStack current = event.getCurrentItem();
        if (!NexusItem.isNexusItem(current)) return;

        inv.setResult(null);
        event.setCancelled(true);
        player.sendMessage("\u00A75You cannot open the Nexus.");
    }

    @EventHandler(priority = EventPriority.HIGHEST)
    public void onPrepareUpgradeCraft(PrepareItemCraftEvent event) {
        if (!isUpgradeRecipe(event.getRecipe())) return;

        Player player = event.getView().getPlayer() instanceof Player viewer ? viewer : null;
        // Suppress vanilla's extra iterations of a shift-click or control-drop while this upgrade is pending.
        ItemStack result = player == null || pending.containsKey(player.getUniqueId())
            ? null : getUpgradeResult(player, event.getInventory().getMatrix());
        event.getInventory().setResult(result);
    }

    @EventHandler(ignoreCancelled = true, priority = EventPriority.HIGHEST)
    public void onTakeUpgrade(CraftItemEvent event) {
        if (!isUpgradeRecipe(event.getRecipe()) || !(event.getWhoClicked() instanceof Player player)) return;
        UUID owner = player.getUniqueId();
        if (pending.containsKey(owner)) {
            event.setCancelled(true);
            return;
        }
        CraftingInventory inventory = event.getInventory();
        String group = plugin.getWorldGroupName(player);
        int slots = nextUpgradeSlots(player, group);
        ItemStack[] ingredients = snapshot(inventory);
        ItemStack result = getUpgradeResult(player, ingredients, slots);
        if (result == null || !result.equals(event.getCurrentItem())) {
            event.setCancelled(true);
            inventory.setResult(result);
            return;
        }

        switch (event.getAction()) {
            case PICKUP_ALL, PICKUP_HALF, PICKUP_ONE, PICKUP_SOME, MOVE_TO_OTHER_INVENTORY,
                 HOTBAR_SWAP, HOTBAR_MOVE_AND_READD, DROP_ONE_SLOT, DROP_ALL_SLOT -> { }
            case NOTHING -> { return; }
            default -> {
                event.setCancelled(true);
                return;
            }
        }

        String token = UUID.randomUUID().toString();
        var reservation = plugin.getStorageManager().reserveCraftUpgrade(group, owner, slots, token);
        if (reservation == null) {
            event.setCancelled(true);
            player.sendMessage("\u00A75The Nexus could not record this upgrade. Try again later.");
            return;
        }

        var meta = result.getItemMeta();
        meta.getPersistentDataContainer().set(CRAFT_ATTEMPT, PersistentDataType.STRING, token);
        result.setItemMeta(meta);
        var craft = new PendingUpgrade(player, event, ingredients, result, reservation);
        pending.put(owner, craft);
        // Tag this result only. An identical Nexus already in the player's inventory is not evidence.
        event.setCurrentItem(result.clone());
        plugin.getServer().getScheduler().runTask(plugin, () -> finish(craft));
    }

    @EventHandler(priority = EventPriority.LOWEST)
    public void beforeNextClick(InventoryClickEvent event) {
        finish(event.getWhoClicked());
    }

    @EventHandler(priority = EventPriority.LOWEST)
    public void beforeDrag(InventoryDragEvent event) {
        finish(event.getWhoClicked());
    }

    @EventHandler(priority = EventPriority.LOWEST)
    public void beforeClose(InventoryCloseEvent event) {
        finish(event.getPlayer());
    }

    @EventHandler(priority = EventPriority.LOWEST)
    public void beforeQuit(PlayerQuitEvent event) {
        finish(event.getPlayer());
    }

    @EventHandler(ignoreCancelled = true, priority = EventPriority.MONITOR)
    public void watchUpgradeDrop(PlayerDropItemEvent event) {
        PendingUpgrade craft = pending.get(event.getPlayer().getUniqueId());
        if (craft != null && craft.result.equals(event.getItemDrop().getItemStack())) craft.drop = event.getItemDrop();
    }

    void finishPendingUpgrades() {
        List.copyOf(pending.values()).forEach(this::finish);
    }

    private void finish(HumanEntity viewer) {
        PendingUpgrade craft = pending.get(viewer.getUniqueId());
        if (craft != null) finish(craft);
    }

    private void finish(PendingUpgrade craft) {
        Player player = craft.player;
        UUID owner = player.getUniqueId();
        if (!pending.remove(owner, craft)) return;

        CraftingInventory inventory = craft.click.getInventory();
        ItemStack[] after = snapshot(inventory);
        boolean consumed = consumedOneSet(craft.ingredients, after);
        Runnable clearDeliveredToken = findDelivery(craft);
        var storage = plugin.getStorageManager();
        if (!craft.click.isCancelled() && consumed && clearDeliveredToken != null) {
            clearDeliveredToken.run();
            var transfer = storage.settleCraftUpgrade(craft.reservation, true,
                craft.drop);
            String group = craft.reservation.plan().bin().worldGroup();
            plugin.syncNexusItemsToStoredSlots(owner, group);
            transfer.committed().thenRun(() -> {
                if (!plugin.isEnabled()) return;
                plugin.getServer().getScheduler().runTask(plugin, () -> {
                    if (!player.isOnline()) return;
                    NexusSounds.playUpgrade(player);
                    player.sendMessage("\u00A7dThe Nexus widens; the Nexus remembers more.");
                });
            });
        } else if (clearDeliveredToken == null && Arrays.equals(craft.ingredients, after)) {
            storage.settleCraftUpgrade(craft.reservation, false);
        } else {
            storage.leaveCraftUpgradeUnconfirmed(craft.reservation);
            player.sendMessage("\u00A75The Nexus could not confirm this upgrade. Contact a server administrator.");
        }

        if (player.getOpenInventory() == craft.click.getView() && isUpgradeRecipe(inventory.getRecipe())
            && (empty(inventory.getResult()) || craft.result.equals(inventory.getResult()))) {
            inventory.setResult(getUpgradeResult(player, after));
        }
    }

    private Runnable findDelivery(PendingUpgrade craft) {
        Player player = craft.player;
        ItemStack cursor = player.getItemOnCursor();
        if (craft.result.equals(cursor)) {
            return () -> player.setItemOnCursor(withoutCraftToken(cursor));
        }
        var inventory = player.getInventory();
        ItemStack[] items = inventory.getContents();
        for (int slot = 0; slot < items.length; slot++) {
            if (!craft.result.equals(items[slot])) continue;
            int index = slot;
            return () -> inventory.setItem(index, withoutCraftToken(items[index]));
        }
        Item drop = craft.drop;
        if (drop != null && drop.isValid() && craft.result.equals(drop.getItemStack())) {
            return () -> drop.setItemStack(withoutCraftToken(drop.getItemStack()));
        }
        return null;
    }

    private static ItemStack withoutCraftToken(ItemStack item) {
        ItemStack clean = item.clone();
        var meta = clean.getItemMeta();
        meta.getPersistentDataContainer().remove(CRAFT_ATTEMPT);
        clean.setItemMeta(meta);
        return clean;
    }

    private static ItemStack[] snapshot(CraftingInventory inventory) {
        ItemStack[] matrix = inventory.getMatrix();
        for (int slot = 0; slot < matrix.length; slot++) {
            matrix[slot] = empty(matrix[slot]) ? null : matrix[slot].clone();
        }
        return matrix;
    }

    static boolean consumedOneSet(ItemStack[] before, ItemStack[] after) {
        if (before.length != after.length) return false;
        for (int slot = 0; slot < before.length; slot++) {
            ItemStack ingredient = before[slot];
            ItemStack remainder = after[slot];
            if (empty(ingredient)) {
                if (!empty(remainder)) return false;
            } else if (ingredient.getAmount() > 1) {
                if (empty(remainder) || !ingredient.isSimilar(remainder)
                    || remainder.getAmount() != ingredient.getAmount() - 1) return false;
            } else {
                var container = ingredient.getType().getCraftingRemainingItem();
                if (container == null || container.isAir()) {
                    if (!empty(remainder)) return false;
                } else if (empty(remainder) || remainder.getType() != container || remainder.getAmount() != 1) {
                    return false;
                }
            }
        }
        return true;
    }

    private static boolean empty(ItemStack item) {
        return item == null || item.getType().isAir() || item.getAmount() <= 0;
    }

    @EventHandler(ignoreCancelled = true, priority = EventPriority.HIGHEST)
    public void onAutomatedUpgrade(CrafterCraftEvent event) {
        // Upgrades are recorded against the player who crafts them.
        if (isUpgradeRecipe(event.getRecipe())) {
            event.setCancelled(true);
        }
    }

    private ItemStack getUpgradeResult(Player player, ItemStack[] matrix) {
        return getUpgradeResult(player, matrix, nextUpgradeSlots(player, plugin.getWorldGroupName(player)));
    }

    private ItemStack getUpgradeResult(Player player, ItemStack[] matrix, int slots) {
        if (slots == 0 || !plugin.isWorldGroupDiamondUpgradeAllowed(player)
            || !player.hasPermission(PERM_UPGRADE) || !player.hasPermission(PERM_UPGRADE_DIAMOND)) return null;

        // The recipe reserves the current and legacy carriers for its single NEXUS ingredient.
        for (ItemStack input : matrix) {
            if (empty(input) || !NexusItem.isNormalCarrier(input.getType()) || !NexusItem.isNexusItem(input)) continue;

            ItemStack upgraded = withoutCraftToken(input);
            upgraded.setAmount(1);
            NexusItem.applyDisplayMode(upgraded);
            NexusItem.setSlots(upgraded, slots);
            return upgraded;
        }
        return null;
    }

    @EventHandler(ignoreCancelled = true, priority = EventPriority.MONITOR)
    public void onCraftBaseNexus(CraftItemEvent event) {
        if (plugin == null || !isBaseNexusRecipe(event.getRecipe()) || !(event.getWhoClicked() instanceof Player player)
            || !NexusItem.isNexusItem(event.getCurrentItem())) return;
        plugin.syncNexusItemsToStoredSlots(player, plugin.getWorldGroupName(player));
        plugin.getServer().getScheduler().runTask(plugin, () -> {
            player.sendMessage("\u00A7dA thin Nexus opens between the nodes.");
            player.sendMessage("\u00A77The Nexus is ready to store blocks.");
            player.sendMessage("\u00A78\u00A7oShift-left-click to open.");
        });
    }

    private int nextUpgradeSlots(Player player, String group) {
        int added = plugin.getConfig().getInt(NexusPlugin.CRAFT_UPGRADE_SETTINGS + ".add-bins", 1);
        if (added <= 0) return 0;

        NexusCapacity capacity = plugin.nodeCapacity();
        int stored = plugin.getStorageManager().getUpgradedSlots(group, player.getUniqueId());
        int upgraded = capacity.upgraded(stored, added);
        return upgraded > capacity.unlocked(stored) ? upgraded : 0;
    }

    private static boolean isUpgradeRecipe(Recipe recipe) {
        return recipe instanceof Keyed keyed && NexusPlugin.UPGRADE_CRAFT_RECIPE_KEY.equals(keyed.getKey());
    }

    private static boolean isBaseNexusRecipe(Recipe recipe) {
        return recipe instanceof Keyed keyed && NexusPlugin.BASE_CRAFT_RECIPE_KEY.equals(keyed.getKey());
    }
}
