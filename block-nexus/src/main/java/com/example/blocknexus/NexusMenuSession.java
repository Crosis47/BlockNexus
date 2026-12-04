package com.example.blocknexus;

import org.bukkit.entity.Player;
import org.bukkit.event.inventory.ClickType;
import org.bukkit.event.inventory.InventoryAction;
import org.bukkit.event.inventory.InventoryClickEvent;
import org.bukkit.inventory.Inventory;
import org.bukkit.inventory.InventoryView;

import java.util.UUID;

record NexusMenuSession(UUID viewer, String worldGroup, NexusTrackingManager.TrackingMode trackingMode) {
    static NexusMenuSession open(NexusPlugin plugin, Player viewer) {
        return new NexusMenuSession(viewer.getUniqueId(), plugin.getWorldGroupName(viewer),
            NexusTrackingManager.resolveTrackingMode(plugin));
    }

    boolean isCurrent(NexusPlugin plugin, Player player, InventoryView view, Inventory inventory) {
        return viewer.equals(player.getUniqueId()) && player.getOpenInventory() == view
            && view.getTopInventory() == inventory && worldGroup.equals(plugin.getWorldGroupName(player));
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

    static boolean isTap(ClickType click) {
        return click == ClickType.LEFT || click == ClickType.RIGHT;
    }
}
