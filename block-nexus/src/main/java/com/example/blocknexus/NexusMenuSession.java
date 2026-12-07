package com.example.blocknexus;

import org.bukkit.entity.Player;
import org.bukkit.event.inventory.ClickType;
import org.bukkit.event.inventory.InventoryAction;
import org.bukkit.event.inventory.InventoryClickEvent;
import org.bukkit.inventory.Inventory;
import org.bukkit.inventory.InventoryView;

import java.util.UUID;

record NexusMenuSession(UUID viewer, String worldGroup, NexusTrackingManager.TrackingMode trackingMode, long revision) {
    static NexusMenuSession open(NexusPlugin plugin, Player viewer) {
        return new NexusMenuSession(viewer.getUniqueId(), plugin.getWorldGroupName(viewer),
            NexusTrackingManager.resolveTrackingMode(plugin), plugin.menuRevision());
    }

    boolean isCurrent(NexusPlugin plugin, Player player, InventoryView view, Inventory inventory) {
        return player.getOpenInventory() == view && view.getTopInventory() == inventory && matchesViewer(plugin, player);
    }

    boolean matchesViewer(NexusPlugin plugin, Player player) {
        return viewer.equals(player.getUniqueId()) && worldGroup.equals(plugin.getWorldGroupName(player));
    }

    static boolean isTopSlot(InventoryView view, int rawSlot) {
        return rawSlot >= 0 && rawSlot < view.getTopInventory().getSize();
    }

    static boolean protectsDisplay(InventoryClickEvent event) {
        return isTopSlot(event.getView(), event.getRawSlot())
            || event.isShiftClick() || event.getClick() == ClickType.DOUBLE_CLICK
            || event.getAction() == InventoryAction.COLLECT_TO_CURSOR
            || event.getAction() == InventoryAction.MOVE_TO_OTHER_INVENTORY;
    }

    static boolean isShiftTap(ClickType click) {
        return click == ClickType.SHIFT_LEFT || click == ClickType.SHIFT_RIGHT;
    }

    static boolean isTap(ClickType click) {
        return click == ClickType.LEFT || click == ClickType.RIGHT;
    }
}
