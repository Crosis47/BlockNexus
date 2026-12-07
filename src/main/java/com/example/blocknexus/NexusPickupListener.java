package com.example.blocknexus;

import org.bukkit.GameMode;
import org.bukkit.Material;
import org.bukkit.entity.Item;
import org.bukkit.entity.Player;
import org.bukkit.event.Cancellable;
import org.bukkit.event.EventException;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.HandlerList;
import org.bukkit.event.Listener;
import org.bukkit.event.entity.EntityPickupItemEvent;
import org.bukkit.event.player.PlayerEvent;
import org.bukkit.event.player.PlayerPickupItemEvent;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.PlayerInventory;

import java.util.ArrayDeque;
import java.util.Arrays;
import java.util.Deque;
import java.util.UUID;
import java.util.function.IntConsumer;

public class NexusPickupListener implements Listener {
    private final NexusPlugin plugin;
    private HandlerList attemptHandlers;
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

    void register() {
        var manager = plugin.getServer().getPluginManager();
        manager.registerEvents(this, plugin);
        try {
            var type = Class.forName("org.bukkit.event.player.PlayerAttemptPickupItemEvent").asSubclass(PlayerEvent.class);
            var getItem = type.getMethod("getItem");
            var getRemaining = type.getMethod("getRemaining");
            var handlers = (HandlerList) type.getMethod("getHandlerList").invoke(null);
            manager.registerEvent(type, this, EventPriority.HIGHEST, (listener, event) -> {
                var attempt = (Cancellable) event;
                if (!nexusFirstAvailable()) return;
                try {
                    onAttempt(((PlayerEvent) event).getPlayer(), attempt, (Item) getItem.invoke(event),
                        (int) getRemaining.invoke(event));
                } catch (ReflectiveOperationException failure) {
                    throw new EventException(failure);
                }
            }, plugin, true);
            attemptHandlers = handlers;
        } catch (ClassNotFoundException unsupported) {
            // Spigot only provides the later pickup events.
        } catch (ReflectiveOperationException | LinkageError incompatible) {
            plugin.getLogger().warning("Nexus-first pickup is unavailable on this server. Using the existing pickup flow.");
        }
    }

    @SuppressWarnings("deprecation")
    private boolean nexusFirstAvailable() {
        if (attemptHandlers == null || PlayerPickupItemEvent.getHandlerList().getRegisteredListeners().length != 0) return false;
        for (var handler : EntityPickupItemEvent.getHandlerList().getRegisteredListeners()) {
            Listener listener = handler.getListener();
            // The appearance hook only schedules a cosmetic refresh.
            if (listener != this && !(listener instanceof BedrockNexusAppearance)) return false;
        }
        for (var handler : attemptHandlers.getRegisteredListeners()) {
            if (handler.getListener() != this && handler.getPriority().ordinal() >= EventPriority.HIGHEST.ordinal()) return false;
        }
        return true;
    }

    private void onAttempt(Player player, Cancellable event, Item item, int remaining) {
        if (!player.isOnline() || player.isDead() || !player.getCanPickupItems()
            || !player.getWorld().equals(item.getWorld()) || !canCollect(player, item)) return;

        ItemStack stack = item.getItemStack();
        int amount = stack.getAmount();
        if (amount <= 0 || stack.getType().isAir() || remaining < 0 || remaining > amount) return;
        Action action = actionFor(player, stack);
        if (action == Action.VANILLA) return;

        boolean vanillaCouldPickUp = remaining < amount;
        IntConsumer takeGround = handled -> {
            // Paper still holds the original stack for this attempt. Stop it before replacing that stack.
            // Any remainder is eligible for vanilla's next collision.
            event.setCancelled(true);
            if (handled == amount) item.remove();
            else item.setItemStack(withAmount(stack, amount - handled));
        };
        if (action == Action.VOID) {
            if (vanillaCouldPickUp) takeGround.accept(amount);
        } else {
            deposit(player, item, stack.getType(), amount, vanillaCouldPickUp, takeGround);
        }
    }

    @EventHandler(ignoreCancelled = true, priority = EventPriority.MONITOR)
    public void onPickup(EntityPickupItemEvent event) {
        // Keep native pickup and its reconciliation on platforms and plugin setups that need the later events.
        if (!(event.getEntity() instanceof Player player) || !player.getCanPickupItems() || nexusFirstAvailable()) return;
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

        deposit(player, item, pickup.stack().getType(), pickup.amount(), true,
            handled -> consume(pickup, after, handled, ground));
    }

    private void deposit(Player player, Item item, Material material, int amount, boolean vanillaCouldPickUp,
                         IntConsumer consume) {
        UUID uuid = player.getUniqueId();
        int requested = plugin.getNexusAcceptedDepositAmount(uuid, material, amount);
        boolean cullOverflow = vanillaCouldPickUp && shouldCullOverflow(player, uuid);
        int culled;
        if (requested == 0) {
            if (!cullOverflow) return;
            consume.accept(amount);
            culled = amount;
        } else {
            var transfer = plugin.getStorageManager().transfer(uuid, material.name(), requested, -1,
                "pickup " + item.getUniqueId() + " in " + item.getWorld().getName(), accepted -> {
                    consume.accept(cullOverflow ? amount : accepted);
                    return accepted;
                });
            culled = cullOverflow && transfer.accepted() > 0 ? amount - transfer.accepted() : 0;
        }
        if (culled > 0) plugin.showCullActionBar(player, material, culled);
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
