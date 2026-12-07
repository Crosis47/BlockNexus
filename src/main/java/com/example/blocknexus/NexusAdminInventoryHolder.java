package com.example.blocknexus;

import org.bukkit.inventory.Inventory;
import org.bukkit.inventory.InventoryHolder;

import java.util.UUID;

public final class NexusAdminInventoryHolder implements InventoryHolder {
    private final NexusMenuSession session;
    private final UUID targetUuid;
    private final NexusAdminGuiMode mode;
    private final NexusPlugin.AdminScope scope;
    private final NexusNodeLayout.Page layout;
    private final int slotCount;
    private final int displaySlots;
    private final NexusAdminSlotToolMode slotToolMode;
    private Inventory inventory;

    NexusAdminInventoryHolder(
        NexusMenuSession session,
        UUID targetUuid,
        NexusAdminGuiMode mode,
        NexusPlugin.AdminScope scope,
        NexusNodeLayout.Page layout,
        int slotCount,
        int displaySlots,
        NexusAdminSlotToolMode slotToolMode
    ) {
        this.session = session;
        this.targetUuid = targetUuid;
        this.mode = mode == null ? NexusAdminGuiMode.VIEW : mode;
        this.scope = scope;
        this.layout = layout;
        this.slotCount = slotCount;
        this.displaySlots = displaySlots;
        this.slotToolMode = slotToolMode == null ? NexusAdminSlotToolMode.NONE : slotToolMode;
    }

    NexusMenuSession session() {
        return session;
    }

    public UUID getTargetUuid() {
        return targetUuid;
    }

    public NexusAdminGuiMode getMode() {
        return mode;
    }

    public NexusTrackingManager.TrackingMode getStorageMode() {
        return scope.mode();
    }

    public String getWorldGroup() {
        return scope.worldGroup();
    }

    public boolean isPlayerSelect() {
        return scope.mode() == NexusTrackingManager.TrackingMode.PLAYER;
    }

    NexusPlugin.AdminScope getScope() {
        return scope;
    }

    int getPage() {
        return layout.index();
    }

    NexusNodeLayout.Page layout() {
        return layout;
    }

    public int getSlotCount() {
        return slotCount;
    }

    public int getDisplaySlots() {
        return displaySlots;
    }

    public int getNexusSize() {
        return layout.footerStart();
    }

    public int getToolRowStart() {
        return layout.footerStart();
    }

    public NexusAdminSlotToolMode getSlotToolMode() {
        return slotToolMode;
    }

    void setInventory(Inventory inventory) {
        this.inventory = inventory;
    }

    @Override
    public Inventory getInventory() {
        return inventory;
    }
}
