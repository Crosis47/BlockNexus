package com.example.blocknexus;

import org.bukkit.GameMode;
import org.bukkit.Material;
import org.bukkit.entity.Item;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.entity.EntityPickupItemEvent;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.PlayerInventory;

import java.util.ArrayDeque;
import java.util.Arrays;
import java.util.Deque;
import java.util.UUID;

public class NexusPickupListener implements Listener {
    private final NexusPlugin plugin;
    private Deque<Pickup> pending = new ArrayDeque<>();

    private enum Action { DEPOSIT, VOID, VANILLA }

    private record Pickup(EntityPickupItemEvent event, Player player, Item item, ItemStack stack,
                          int remaining, int[] before, Action action) {
        int amount() {
            return stack.getAmount() + remaining;
        }
    }

    public NexusPickupListener(NexusPlugin plugin) {
        this.plugin = plugin;
    }

    @EventHandler(ignoreCancelled = true, priority = EventPriority.MONITOR)
    public void onPickup(EntityPickupItemEvent event) {
        if (!(event.getEntity() instanceof Player player) || !player.getCanPickupItems()) return;
        Item item = event.getItem();
        if (!canCollect(player, item)) return;

        // CraftBukkit presents the portion that fits and reports the rest separately.
        // At zero fit there is no Bukkit pickup event, so the items stay on the ground.
        ItemStack stack = item.getItemStack().clone();
        int remaining = event.getRemaining();
        if (stack.getAmount() <= 0 || stack.getType().isAir() || remaining < 0) return;
        Action action = actionFor(player, stack);
        if (action == Action.VANILLA) return;
        if (action == Action.DEPOSIT && !shouldCullOverflow(player, player.getUniqueId())
            && plugin.getNexusAcceptedDepositAmount(player.getUniqueId(), stack.getType(), stack.getAmount()) == 0) {
            return;
        }

        if (pending.isEmpty()) plugin.getServer().getScheduler().runTask(plugin, this::finishPickups);
        pending.addLast(new Pickup(event, player, item, stack, remaining,
            matchingAmounts(player.getInventory(), stack), action));
    }

    private void finishPickups() {
        // Newer snapshots include gains from earlier pickups in the same tick.
        // Reconcile the newest first so those earlier gains are still present.
        Deque<Pickup> pickups = pending;
        pending = new ArrayDeque<>();
        while (!pickups.isEmpty()) {
            finishPickup(pickups.removeLast());
        }
    }

    private void finishPickup(Pickup pickup) {
        Player player = pickup.player();
        Item item = pickup.item();
        if (pickup.event().isCancelled() || !player.isOnline() || player.isDead()
            || !player.getCanPickupItems() || !player.getWorld().equals(item.getWorld())
            || actionFor(player, pickup.stack()) != pickup.action()) return;

        // Confirm both sides of vanilla's pickup before taking custody of either.
        int ground = expectedGroundAmount(pickup);
        if (ground < 0) return;
        int[] after = matchingAmounts(player.getInventory(), pickup.stack());
        int gained = Arrays.stream(after).sum() - Arrays.stream(pickup.before()).sum();
        if (gained < pickup.stack().getAmount()) return;

        if (pickup.action() == Action.VOID) {
            consume(pickup, after, pickup.stack().getAmount() + ground, ground);
            return;
        }

        UUID uuid = player.getUniqueId();
        Material material = pickup.stack().getType();
        int amount = pickup.amount();
        int requested = plugin.getNexusAcceptedDepositAmount(uuid, material, amount);
        boolean cullOverflow = shouldCullOverflow(player, uuid);
        if (requested == 0) {
            if (cullOverflow) {
                consume(pickup, after, amount, ground);
                plugin.showCullActionBar(player, material, amount);
            }
            return;
        }
        var transfer = plugin.getStorageManager().transfer(uuid, material.name(), requested, -1,
            "pickup " + item.getUniqueId() + " in " + item.getWorld().getName(), accepted -> {
                consume(pickup, after, cullOverflow ? amount : accepted, ground);
                return accepted;
            });
        if (cullOverflow && transfer.accepted() > 0 && transfer.accepted() < amount) {
            plugin.showCullActionBar(player, material, amount - transfer.accepted());
        }
    }

    private static boolean canCollect(Player player, Item item) {
        UUID owner = item.getOwner();
        return item.isValid() && item.getPickupDelay() <= 0
            && (owner == null || owner.equals(player.getUniqueId()));
    }

    private static int expectedGroundAmount(Pickup pickup) {
        Item item = pickup.item();
        if (item.isDead()) {
            // Vanilla Creative pickup can discard anything beyond the portion that fits.
            return pickup.remaining() == 0 || pickup.player().getGameMode() == GameMode.CREATIVE ? 0 : -1;
        }
        if (!canCollect(pickup.player(), item) || pickup.remaining() == 0) return -1;
        ItemStack remainder = item.getItemStack();
        return pickup.stack().isSimilar(remainder) && remainder.getAmount() == pickup.remaining()
            ? remainder.getAmount() : -1;
    }

    private static int[] matchingAmounts(PlayerInventory inventory, ItemStack stack) {
        ItemStack[] contents = inventory.getStorageContents();
        int[] amounts = new int[contents.length + 1];
        for (int slot = 0; slot < contents.length; slot++) {
            if (stack.isSimilar(contents[slot])) amounts[slot] = contents[slot].getAmount();
        }
        ItemStack offhand = inventory.getItemInOffHand();
        if (stack.isSimilar(offhand)) amounts[contents.length] = offhand.getAmount();
        return amounts;
    }

    private static void consume(Pickup pickup, int[] after, int amount, int ground) {
        PlayerInventory inventory = pickup.player().getInventory();
        int fromInventory = Math.min(amount, pickup.stack().getAmount());
        int remaining = fromInventory;
        for (int slot = 0; slot < after.length && remaining > 0; slot++) {
            int take = Math.min(remaining, after[slot] - pickup.before()[slot]);
            if (take <= 0) continue;
            int left = after[slot] - take;
            ItemStack replacement = left == 0 ? null : withAmount(pickup.stack(), left);
            if (slot == after.length - 1) inventory.setItemInOffHand(replacement);
            else inventory.setItem(slot, replacement);
            remaining -= take;
        }

        int fromGround = amount - fromInventory;
        if (fromGround == 0) return;
        if (fromGround == ground) pickup.item().remove();
        else pickup.item().setItemStack(withAmount(pickup.stack(), ground - fromGround));
    }

    private static ItemStack withAmount(ItemStack stack, int amount) {
        ItemStack copy = stack.clone();
        copy.setAmount(amount);
        return copy;
    }

    private Action actionFor(Player player, ItemStack stack) {
        UUID uuid = player.getUniqueId();
        Material material = stack.getType();
        if (plugin.canUseVoidFilter(player) && NexusPlugin.isVoidFilterMaterial(material)
            && !NexusItem.isNexusItem(stack) && !NexusPlacementListener.isPlacementPreview(stack)
            && plugin.getStorageManager().matchesTrashFilter(uuid, stack)) {
            return Action.VOID;
        }
        if (!plugin.isWorldGroupAutodepositAllowed(player) || !plugin.isNexusStorableItem(stack)) return Action.VANILLA;
        if (!player.hasPermission("blocknexus.autodeposit")) return Action.VANILLA;

        var tracking = plugin.getNexusTrackingManager();
        if (tracking != null && tracking.isPlayerSelectableTrackingEnabled()) {
            String group = plugin.getWorldGroupName(player);
            if (!tracking.hasPlayerBinding(group, uuid, material, plugin.unlockedNodes(group, uuid))) return Action.VANILLA;
        } else if (!plugin.isPersonalServerBinMaterial(material)) {
            return Action.VANILLA;
        }

        if (!hasAnyNormalNexus(player, uuid)) return Action.VANILLA;
        return player.getGameMode() == GameMode.CREATIVE ? Action.VOID : Action.DEPOSIT;
    }

    private boolean shouldCullOverflow(Player player, UUID uuid) {
        return plugin.getNexusItemMax() > 0 && plugin.isWorldGroupCullAllowed(player)
            && player.hasPermission("blocknexus.cull") && plugin.getStorageManager().isCullOverflowEnabled(uuid);
    }

    private boolean hasAnyNormalNexus(Player player, UUID uuid) {
        for (ItemStack item : player.getInventory().getContents()) {
            if (NexusItem.isNexusItem(item)) return true;
        }
        return NexusItem.isNexusItem(plugin.getPlacementNexusSnapshot(uuid));
    }
}
