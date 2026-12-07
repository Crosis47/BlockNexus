package com.example.blocknexus;

import org.bukkit.Bukkit;
import org.bukkit.Material;
import org.bukkit.event.inventory.InventoryClickEvent;
import org.bukkit.inventory.Inventory;
import org.bukkit.inventory.InventoryHolder;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.meta.ItemMeta;

import java.util.List;

final class BedrockNexusView implements InventoryHolder {
    static final int MODE_FOOTER_SLOT = 0;

    private final NexusMenuSession session;
    private final Inventory inventory;
    private final MenuCells cells;
    private final boolean dynamic;
    private NexusNodeLayout.Page layout;
    private boolean withdrawing;

    BedrockNexusView(String title, NexusMenuSession session, NexusNodeLayout.Page layout,
                     boolean dynamic, boolean withdrawing) {
        this.session = session;
        this.layout = layout;
        this.dynamic = dynamic;
        this.withdrawing = withdrawing;
        this.inventory = Bukkit.createInventory(this, layout.inventorySize(), title);
        this.cells = new MenuCells(inventory);
    }

    static int inventorySize(int binSlots) {
        // Geyser shows full Bedrock chests and marks missing backing slots as unusable.
        return binSlots + NexusNodeLayout.ROW_SIZE <= 27 ? 27 : 54;
    }

    @Override
    public Inventory getInventory() {
        return inventory;
    }

    NexusMenuSession session() {
        return session;
    }

    NexusNodeLayout.Page layout() {
        return layout;
    }

    boolean isDynamic() {
        return dynamic;
    }

    boolean isWithdrawing() {
        return withdrawing;
    }

    MenuCells cells() {
        return cells;
    }

    void show(NexusNodeLayout.Page page, boolean withdrawing) {
        layout = page;
        this.withdrawing = withdrawing;
    }

    static ItemStack modeButton(boolean withdrawing) {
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

    static boolean matchesBlock(InventoryClickEvent event, Material material) {
        ItemStack icon = event.getCurrentItem();
        return material != null && material.isBlock() && icon != null && icon.getType() == material;
    }
}
