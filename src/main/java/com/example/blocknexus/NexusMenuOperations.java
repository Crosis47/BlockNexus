package com.example.blocknexus;

import com.example.blocknexus.NexusPlugin.AdminScope;
import com.example.blocknexus.StorageManager.AdminActor;
import com.example.blocknexus.StorageManager.AdminStatus;
import org.bukkit.Material;
import org.bukkit.entity.Player;
import org.bukkit.inventory.ItemStack;

import java.util.OptionalInt;
import java.util.Set;
import java.util.UUID;
import java.util.function.IntUnaryOperator;

final class NexusMenuOperations {
    private final NexusPlugin plugin;

    NexusMenuOperations(NexusPlugin plugin) {
        this.plugin = plugin;
    }

    NexusTrackingManager.BindingCheck checkBinding(AdminScope scope, UUID owner, int slot, Material material,
                                                    boolean replacing) {
        return plugin.getNexusTrackingManager().validateBinding(plugin.getStorageManager(), scope, owner,
            slot, material, replacing);
    }

    DurableTransfers.Result recordBinding(AdminScope scope, UUID owner, int slot, Material material, Player admin) {
        return plugin.getStorageManager().recordNodeBinding(scope, owner, slot, material,
            admin == null ? null : new AdminActor(admin.getUniqueId(), admin.getName()));
    }

    OptionalInt personalOfferSlot(AdminScope scope, UUID owner, Material material, int unlocked) {
        if (scope.mode() == NexusTrackingManager.TrackingMode.SERVER) {
            return plugin.isPersonalServerBinMaterial(material) ? OptionalInt.of(-1) : OptionalInt.empty();
        }
        var tracking = plugin.getNexusTrackingManager();
        Integer slot = tracking.findOfferSlot(scope.worldGroup(), owner, material, unlocked);
        if (slot == null) return OptionalInt.empty();
        Material bound = tracking.getSlotMaterial(owner, slot, null);
        return OptionalInt.of(bound == null || bound.isAir() ? slot : -1);
    }

    boolean acceptsAdminOffer(AdminScope scope, UUID owner, Material material) {
        if (scope.mode() == NexusTrackingManager.TrackingMode.SERVER) {
            return plugin.isPersonalServerBinMaterial(material);
        }
        return plugin.getNexusTrackingManager().hasPlayerBinding(scope.worldGroup(), owner, material,
            plugin.unlockedNodes(scope.worldGroup(), owner));
    }

    DurableTransfers.Result offer(Player player, Material material, int items, int bindingSlot,
                                 String description, IntUnaryOperator removeItems) {
        UUID owner = player.getUniqueId();
        int requested = plugin.getNexusAcceptedDepositAmount(owner, material, items);
        return plugin.getStorageManager().transfer(player, material.name(), requested, bindingSlot, description, removeItems);
    }

    DurableTransfers.Result withdraw(Player player, Material material, int requested) {
        int capacity = getMaxWithdrawAmount(player, material, requested);
        return withdrawWithinCapacity(player, material, capacity);
    }

    private DurableTransfers.Result withdrawWithinCapacity(Player player, Material material, int capacity) {
        return plugin.getStorageManager().transfer(player, material.name(), -capacity, -1,
            "inventory withdrawal", accepted -> deliverWithdrawal(player, material, accepted));
    }

    DurableTransfers.Result transferAdmin(Player player, AdminScope scope, UUID owner, Material material,
                                          int change, int bindingSlot, IntUnaryOperator deliver) {
        return plugin.getStorageManager().transferAdmin(scope, owner, material.name(), change, bindingSlot,
            new AdminActor(player.getUniqueId(), player.getName()), deliver);
    }

    enum WithdrawalSize { STACK, ALL }

    sealed interface NodeWithdrawal permits EmptyNode, InventoryFull, Withdrawn {}
    sealed interface AdminWithdrawal permits EmptyNode, InventoryFull, WithdrawalRejected, Withdrawn {}

    record EmptyNode(boolean clearable) implements NodeWithdrawal, AdminWithdrawal {}
    record InventoryFull() implements NodeWithdrawal, AdminWithdrawal {}
    record WithdrawalRejected(AdminStatus status) implements AdminWithdrawal {}
    record Withdrawn(DurableTransfers.Result transfer) implements NodeWithdrawal, AdminWithdrawal {}

    NodeWithdrawal withdrawPersonalNode(Player player, Material material, WithdrawalSize size) {
        UUID owner = player.getUniqueId();
        plugin.settleBinUse(player, material);
        var storage = plugin.getStorageManager();
        int stored = storage.getBinAmount(owner, material.name());
        if (stored <= 0) {
            var bins = storage.networkedBins();
            return new EmptyNode(!bins.linked(owner, bins.bin(owner, material)));
        }
        if (size == WithdrawalSize.STACK) {
            return new Withdrawn(withdraw(player, material, Math.min(material.getMaxStackSize(), stored)));
        }
        int capacity = getMaxWithdrawAmount(player, material, stored);
        return capacity == 0 ? new InventoryFull() : new Withdrawn(withdrawWithinCapacity(player, material, capacity));
    }

    AdminWithdrawal withdrawAdminNode(Player player, AdminScope scope, UUID owner, Material material) {
        var storage = plugin.getStorageManager();
        int stored = storage.getAmount(scope.mode(), scope.worldGroup(), owner, material.name());
        if (stored <= 0) return new EmptyNode(scope.mode() == NexusTrackingManager.TrackingMode.PLAYER);

        AdminStatus status = storage.adminEditStatus(scope, owner, material.name());
        if (status != AdminStatus.APPLIED) return new WithdrawalRejected(status);
        int requested = Math.min(material.getMaxStackSize(), stored);
        int capacity = getMaxWithdrawAmount(player, material, requested);
        if (capacity == 0) return new InventoryFull();

        return new Withdrawn(transferAdmin(player, scope, owner, material, -capacity, -1,
            accepted -> deliverWithdrawal(player, material, accepted)));
    }

    AdminStatus deleteAdminNode(Player admin, AdminScope scope, UUID owner, Material material) {
        return plugin.getStorageManager().adjustAdminAmount(scope, owner, material.name(), 0, false,
            "GUI_DELETE", new AdminActor(admin.getUniqueId(), admin.getName())).status();
    }

    enum LayoutEdit { REPAIR, UNLOCK, LOCK }

    sealed interface LayoutResult permits CapacityUnchanged, NodesWouldHide, LayoutSaved {}

    record CapacityUnchanged(int unlocked) implements LayoutResult {}
    record NodesWouldHide(Set<String> materials) implements LayoutResult {}
    record LayoutSaved(AdminStatus status, int before, int after, boolean bindingsChanged,
                       Set<String> orphaned) implements LayoutResult {}

    LayoutResult editLayout(Player admin, AdminScope scope, UUID target, LayoutEdit change, int slot) {
        var storage = plugin.getStorageManager();
        var tracking = plugin.getNexusTrackingManager();
        NexusCapacity capacity = plugin.nodeCapacity();
        int stored = storage.getUpgradedSlots(scope.worldGroup(), target);
        int before = capacity.unlocked(stored);
        boolean repair = change == LayoutEdit.REPAIR;
        int after = switch (change) {
            case REPAIR -> before;
            case UNLOCK -> capacity.unlocked(Math.max(before, slot + 1));
            case LOCK -> capacity.unlocked(Math.min(before, slot));
        };
        if (!repair && before == after) return new CapacityUnchanged(before);

        var snapshot = tracking.bindingSnapshot(scope.worldGroup(), target);
        var plan = tracking.planLayout(snapshot.bindings(), tracking.protectedMaterials(storage, scope, target),
            before, after);
        if (!plan.wouldHide().isEmpty()) return new NodesWouldHide(plan.wouldHide());
        String action = repair ? "GUI_REPAIR_NODES" : "GUI_SLOTS_SET";
        var status = storage.commitNodeLayout(tracking, scope, target, snapshot, repair ? stored : after, plan,
            action, new AdminActor(admin.getUniqueId(), admin.getName()));
        return new LayoutSaved(status, before, after, !snapshot.bindings().equals(plan.bindings()), plan.orphaned());
    }

    int matchingInventoryCount(Player player, Material material) {
        int total = 0;
        for (ItemStack stack : player.getInventory().getStorageContents()) {
            if (stack != null && stack.getType() == material && plugin.isNexusStorableItem(stack)) {
                total += stack.getAmount();
            }
        }
        return total;
    }

    static int takeFromSlot(Player player, int slot, ItemStack original, int accepted) {
        player.getInventory().setItem(slot, remainder(original, accepted));
        return accepted;
    }

    static int deliverWithdrawal(Player player, Material material, int accepted) {
        var leftovers = player.getInventory().addItem(new ItemStack(material, accepted));
        return accepted - leftovers.values().stream().mapToInt(ItemStack::getAmount).sum();
    }

    static ItemStack remainder(ItemStack original, int removed) {
        int amount = original.getAmount() - removed;
        if (amount <= 0) return null;
        ItemStack stack = original.clone();
        stack.setAmount(amount);
        return stack;
    }

    static int getMaxWithdrawAmount(Player player, Material material, int available) {
        if (player == null || material == null || available <= 0) return 0;

        return inventoryCapacity(player, new ItemStack(material), available);
    }

    static boolean fits(Player player, ItemStack template) {
        return inventoryCapacity(player, template, template.getAmount()) >= template.getAmount();
    }

    static int inventoryCapacity(Player player, ItemStack template, int limit) {
        int capacity = 0;
        var inventory = player.getInventory();
        int maxStack = Math.min(template.getMaxStackSize(), inventory.getMaxStackSize());
        for (ItemStack stack : inventory.getStorageContents()) {
            if (stack == null || stack.getType() == Material.AIR) {
                capacity += maxStack;
            } else if (template.isSimilar(stack)) {
                capacity += Math.max(0, maxStack - stack.getAmount());
            }
            if (capacity >= limit) return limit;
        }

        return capacity;
    }

    int depositMatchingInventoryItems(Player player, Material material, int acceptedAmount) {
        if (player == null || material == null || acceptedAmount <= 0) return 0;

        int remaining = acceptedAmount;
        int removed = 0;
        var inventory = player.getInventory();
        ItemStack[] contents = inventory.getStorageContents();
        var changed = new java.util.BitSet(contents.length);
        for (int slot = 0; slot < contents.length && remaining > 0; slot++) {
            ItemStack stack = contents[slot];
            if (stack == null || stack.getType() != material || !plugin.isNexusStorableItem(stack)) continue;

            int taken = Math.min(stack.getAmount(), remaining);
            removed += taken;
            remaining -= taken;

            contents[slot] = remainder(stack, taken);
            changed.set(slot);
        }

        // Finish validation and cloning before making the first custody change.
        for (int slot = changed.nextSetBit(0); slot >= 0; slot = changed.nextSetBit(slot + 1)) {
            inventory.setItem(slot, contents[slot]);
        }
        return removed;
    }

}
