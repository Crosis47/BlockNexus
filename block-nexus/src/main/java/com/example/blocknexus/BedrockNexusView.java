package com.example.blocknexus;

import org.bukkit.Bukkit;
import org.bukkit.Material;
import org.bukkit.entity.Player;
import org.bukkit.event.inventory.InventoryClickEvent;
import org.bukkit.inventory.Inventory;
import org.bukkit.inventory.InventoryHolder;
import org.bukkit.inventory.InventoryView;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.meta.ItemMeta;

import java.util.List;
import java.util.function.BooleanSupplier;
import java.util.function.Function;

final class BedrockNexusView implements InventoryHolder {
    static final int MODE_FOOTER_SLOT = 0;
    private static final int FOOTER_SIZE = 9;

    private final NexusMenuSession session;
    private final Inventory inventory;
    private boolean withdrawing;

    BedrockNexusView(String title, NexusMenuSession session, int binSlots, boolean withdrawing) {
        this.session = session;
        this.withdrawing = withdrawing;
        this.inventory = Bukkit.createInventory(this, inventorySize(binSlots), title);
    }

    static int inventorySize(int binSlots) {
        // Geyser shows full Bedrock chests and marks missing backing slots as unusable.
        return binSlots + FOOTER_SIZE <= 27 ? 27 : 54;
    }

    @Override
    public Inventory getInventory() {
        return inventory;
    }

    NexusMenuSession session() {
        return session;
    }

    boolean isWithdrawing() {
        return withdrawing;
    }

    ItemStack modeButton() {
        ItemStack icon = new ItemStack(withdrawing ? Material.GRASS_BLOCK : Material.CHEST);
        ItemMeta meta = icon.getItemMeta();
        meta.setDisplayName(withdrawing ? "\u00A7aPlacement Mode" : "\u00A76Withdrawal Mode");
        meta.setLore(List.of(withdrawing
            ? "\u00A77Choose a block to place."
            : "\u00A77Withdraw stacks of stored blocks."));
        (withdrawing ? BedrockNexusAppearance.MenuPane.PLACE : BedrockNexusAppearance.MenuPane.WITHDRAW).apply(meta);
        icon.setItemMeta(meta);
        return icon;
    }

    static boolean hasEmptyCursor(InventoryClickEvent event) {
        ItemStack cursor = event.getCursor();
        return cursor == null || cursor.getType().isAir();
    }

    static boolean isTap(InventoryClickEvent event) {
        return event.isLeftClick() || event.isRightClick();
    }

    static boolean matchesBlock(InventoryClickEvent event, Material material) {
        ItemStack icon = event.getCurrentItem();
        return material != null && material.isBlock() && icon != null && icon.getType() == material;
    }

    static void refresh(NexusPlugin plugin, Player player, InventoryView view, BooleanSupplier allowed,
                        Function<Boolean, Inventory> buildInventory) {
        update(plugin, player, view, allowed, buildInventory, null);
    }

    static void switchMode(NexusPlugin plugin, Player player, InventoryView view, BooleanSupplier allowed,
                           Function<Boolean, Inventory> buildInventory) {
        if (view.getTopInventory().getHolder() instanceof BedrockNexusView open) {
            update(plugin, player, view, allowed, buildInventory, !open.withdrawing);
        }
    }

    private static void update(NexusPlugin plugin, Player player, InventoryView view, BooleanSupplier allowed,
                               Function<Boolean, Inventory> buildInventory, Boolean targetMode) {
        Bukkit.getScheduler().runTask(plugin, () -> {
            if (player.getOpenInventory() != view || !allowed.getAsBoolean()) return;
            if (view.getTopInventory().getHolder() instanceof BedrockNexusView open) {
                boolean withdrawing = targetMode == null ? open.withdrawing : targetMode;
                Inventory updated = buildInventory.apply(withdrawing);
                if (updated.getSize() == open.inventory.getSize()) {
                    open.inventory.setContents(updated.getContents());
                    open.withdrawing = withdrawing;
                } else if (plugin.getBedrockMenuTransitions().schedule(player, view, allowed,
                    () -> player.openInventory(buildInventory.apply(withdrawing)))) {
                    return;
                } else {
                    player.openInventory(updated);
                }
            }
            player.updateInventory();
        });
    }
}
