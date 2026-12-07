package com.example.blocknexus;

import com.example.blocknexus.NexusPlugin.AdminScope;
import com.example.blocknexus.StorageManager.AdminStatus;
import org.bukkit.Bukkit;
import org.bukkit.Material;
import org.bukkit.OfflinePlayer;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.inventory.ClickType;
import org.bukkit.event.inventory.InventoryClickEvent;
import org.bukkit.event.inventory.InventoryCreativeEvent;
import org.bukkit.event.inventory.InventoryDragEvent;
import org.bukkit.inventory.Inventory;
import org.bukkit.inventory.InventoryView;
import org.bukkit.inventory.PlayerInventory;
import org.bukkit.inventory.ItemFlag;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.meta.ItemMeta;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.function.IntUnaryOperator;

public class NexusAdminGUI implements Listener {
    private static final int SLOT_UNLOCK_TOOL = 0;
    private static final int SLOT_DELETE_TOOL = 1;
    private static final int SLOT_LOCK_TOOL = 2;
    private static final int SLOT_PREVIOUS_PAGE = 3;
    private static final int SLOT_INFO = 4;
    private static final int SLOT_WORLD_GROUP = 5;
    private static final int SLOT_VIEW_SERVER = 6;
    private static final int SLOT_VIEW_PLAYER = 7;
    private static final int SLOT_NEXT_PAGE = 8;

    private static final String PERM_INSPECT = "blocknexus.admin.inspect";
    private static final String PERM_ADJUST = "blocknexus.admin.adjust";
    private static final String PERM_SLOTS = "blocknexus.admin.bins";

    private final NexusPlugin plugin;
    private final NexusMenuOperations operations;
    private final Map<ViewKey, Selection> selections = new HashMap<>();

    private record ViewKey(UUID viewer, UUID target) {}

    private record Selection(AdminScope scope, int page) {}

    public NexusAdminGUI(NexusPlugin plugin) {
        this.plugin = plugin;
        this.operations = new NexusMenuOperations(plugin);
    }

    AdminScope selectedScope(Player viewer, UUID targetUuid) {
        Selection selected = selections.get(new ViewKey(viewer.getUniqueId(), targetUuid));
        return selected != null && plugin.getConfiguredWorldGroupNames().contains(selected.scope().worldGroup())
            ? selected.scope() : null;
    }

    void open(Player viewer, UUID targetUuid, AdminScope scope) {
        Selection previous = selections.get(new ViewKey(viewer.getUniqueId(), targetUuid));
        int page = previous != null && previous.scope().equals(scope) ? previous.page() : 0;
        open(viewer, targetUuid, NexusAdminGuiMode.VIEW, NexusAdminSlotToolMode.NONE, scope, page,
            BedrockPlayerDetector.isBedrockPlayer(viewer));
    }

    private void open(Player viewer, UUID targetUuid, NexusAdminGuiMode mode, NexusAdminSlotToolMode slotToolMode,
                      AdminScope scope, int requestedPage, boolean bedrock) {
        if (!viewer.hasPermission(PERM_INSPECT) || !plugin.getConfiguredWorldGroupNames().contains(scope.worldGroup())) return;
        boolean playerSelect = scope.mode() == NexusTrackingManager.TrackingMode.PLAYER;
        Map<Integer, Material> serverMaterials = playerSelect ? Map.of() : plugin.getServerBinMaterialMap();
        int unlockedSlots = playerSelect ? getDesiredSlotCount(scope.worldGroup(), targetUuid) : serverMaterials.size();
        var slots = playerSelect ? getPlayerDisplaySlots(scope.worldGroup(), targetUuid) : serverMaterials.keySet();
        var layout = NexusNodeLayout.page(slots, requestedPage, bedrock);
        String title = "\u00A7dNexus\u00A77: " + resolveName(targetUuid);

        NexusAdminInventoryHolder holder = new NexusAdminInventoryHolder(
            NexusMenuSession.open(plugin, viewer), targetUuid, mode, scope, layout, unlockedSlots, slots.size(), slotToolMode
        );
        Inventory inv = Bukkit.createInventory(holder, layout.inventorySize(), title);
        holder.setInventory(inv);
        fill(inv, holder, serverMaterials);
        viewer.openInventory(inv);
        selections.put(new ViewKey(viewer.getUniqueId(), targetUuid), new Selection(scope, layout.index()));
    }

    private void reopen(Player viewer, NexusAdminInventoryHolder holder, NexusAdminGuiMode mode,
                        NexusAdminSlotToolMode slotToolMode, AdminScope scope, int page) {
        InventoryView source = viewer.getOpenInventory();
        if (!canDispatch(viewer, source, holder)) return;
        plugin.getBedrockMenuTransitions().navigate(viewer, source,
            () -> canUseMenu(viewer, holder) && plugin.getConfiguredWorldGroupNames().contains(scope.worldGroup()),
            () -> open(viewer, holder.getTargetUuid(), mode, slotToolMode, scope, page, holder.layout().bedrock()));
    }

    private void refresh(Player viewer, NexusAdminInventoryHolder holder) {
        InventoryView source = viewer.getOpenInventory();
        plugin.getBedrockMenuTransitions().updateNextTick(viewer, source, () -> canDispatch(viewer, source, holder), () -> {
            Map<Integer, Material> serverMaterials = holder.isPlayerSelect() ? Map.of() : plugin.getServerBinMaterialMap();
            var slots = holder.isPlayerSelect() ? getPlayerDisplaySlots(holder.getWorldGroup(), holder.getTargetUuid())
                : serverMaterials.keySet();
            int unlocked = holder.isPlayerSelect() ? getDesiredSlotCount(holder.getWorldGroup(), holder.getTargetUuid())
                : serverMaterials.size();
            var layout = NexusNodeLayout.page(slots, holder.getPage(), holder.layout().bedrock());
            if (layout.equals(holder.layout()) && unlocked == holder.getSlotCount()
                && slots.size() == holder.getDisplaySlots()) {
                fill(holder.getInventory(), holder, serverMaterials);
            } else {
                reopen(viewer, holder, holder.getMode(), holder.getSlotToolMode(), holder.getScope(), holder.getPage());
            }
        });
    }

    private void fill(Inventory inv, NexusAdminInventoryHolder holder, Map<Integer, Material> serverMaterials) {
        inv.clear();

        UUID targetUuid = holder.getTargetUuid();
        String worldGroup = holder.getWorldGroup();
        boolean playerSelect = holder.isPlayerSelect();
        int unlockedSlots = holder.getSlotCount();
        var layout = holder.layout();
        boolean deleteMode = holder.getMode() == NexusAdminGuiMode.DELETE;
        NexusAdminSlotToolMode slotToolMode = holder.getSlotToolMode();

        for (int rawSlot = 0; rawSlot < layout.slots().size(); rawSlot++) {
            int i = layout.slotAt(rawSlot);

            Material defaultMat = playerSelect ? Material.AIR : serverMaterials.get(i);
            Material mat = playerSelect
                ? plugin.getNexusTrackingManager().getSlotMaterial(worldGroup, targetUuid, i, defaultMat)
                : defaultMat;

            boolean locked = playerSelect && i >= unlockedSlots;
            if (mat == null || mat == Material.AIR || !mat.isItem()) {
                inv.setItem(rawSlot, locked ? sealedSlotItem(holder.getScope(),
                    slotToolMode == NexusAdminSlotToolMode.UNLOCK && i < plugin.nodeCapacity().max(),
                    slotToolMode == NexusAdminSlotToolMode.LOCK) : emptySlotItem(holder.getScope()));
                continue;
            }

            int count = plugin.getStorageManager().getAmount(holder.getStorageMode(), worldGroup, targetUuid, mat.name());

            ItemStack icon = new ItemStack(mat, 1);
            ItemMeta meta = icon.getItemMeta();
            if (meta != null) {
                meta.setDisplayName("\u00A7r\u00A7d" + NexusGUI.prettyName(mat));
                List<String> lore = new ArrayList<>();
                lore.add("\u00A78\u00A7oA remembered shape drifts beyond the node.");
                lore.add("\u00A77Blocks stored: \u00A7b" + count);
                lore.add("\u00A77Scope: \u00A7f" + holder.getScope().description());
                if (locked) {
                    lore.add("\u00A75Outside unlocked capacity. Use Repair Nodes to try to move it.");
                } else if (deleteMode) {
                    lore.add("\u00A75Delete mode: click to delete");
                } else {
                    lore.add("\u00A77Left-click: \u00A7fwithdraw a stack");
                    if (playerSelect) {
                        lore.add("\u00A77When empty: \u00A7fclear the node");
                        lore.add("\u00A77Click w/ item: \u00A7fbind the node");
                    }
                    lore.add("\u00A77Shift-left inventory: \u00A7fdeposit blocks");
                }
                meta.setLore(lore);
                meta.addItemFlags(ItemFlag.HIDE_ATTRIBUTES);
                icon.setItemMeta(meta);
            }
            if (deleteMode && !locked) {
                NexusItem.setGlint(icon, true);
            }
            inv.setItem(rawSlot, icon);
        }

        int toolRowStart = holder.getToolRowStart();
        inv.setItem(toolRowStart + SLOT_UNLOCK_TOOL, slotToolItem(NexusAdminSlotToolMode.UNLOCK, holder.getSlotToolMode(), holder.isPlayerSelect(), holder.getScope()));
        inv.setItem(toolRowStart + SLOT_DELETE_TOOL, deleteToolItem(holder.getMode(), holder.getScope()));
        inv.setItem(toolRowStart + SLOT_LOCK_TOOL, slotToolItem(NexusAdminSlotToolMode.LOCK, holder.getSlotToolMode(), holder.isPlayerSelect(), holder.getScope()));
        String infoTitle = playerSelect ? "\u00A7fInfo / Repair Nodes" : "\u00A7fInfo";
        inv.setItem(toolRowStart + SLOT_INFO, navItem(Material.BOOK, infoTitle, infoLore(holder)));
        inv.setItem(toolRowStart + SLOT_WORLD_GROUP, worldGroupItem(worldGroup));
        inv.setItem(toolRowStart + SLOT_VIEW_SERVER, storageModeItem(NexusTrackingManager.TrackingMode.SERVER, holder.getStorageMode()));
        inv.setItem(toolRowStart + SLOT_VIEW_PLAYER, storageModeItem(NexusTrackingManager.TrackingMode.PLAYER, holder.getStorageMode()));
        if (holder.getPage() > 0) {
            inv.setItem(toolRowStart + SLOT_PREVIOUS_PAGE, navItem(Material.ARROW, "\u00A7fPrevious page", List.of()));
        }
        if (layout.hasPage(layout.index() + 1)) {
            inv.setItem(toolRowStart + SLOT_NEXT_PAGE, navItem(Material.ARROW, "\u00A7fNext page", List.of()));
        }
    }

    private ItemStack navItem(Material material, String name, List<String> lore) {
        ItemStack item = new ItemStack(material);
        ItemMeta meta = item.getItemMeta();
        if (meta != null) {
            meta.setDisplayName(name);
            meta.setLore(lore);
            meta.addItemFlags(ItemFlag.HIDE_ATTRIBUTES);
            item.setItemMeta(meta);
        }
        return item;
    }

    private List<String> infoLore(NexusAdminInventoryHolder holder) {
        List<String> lore = new ArrayList<>(List.of(
            "\u00A77Target: \u00A7f" + resolveName(holder.getTargetUuid()),
            "\u00A77Scope: \u00A7f" + holder.getScope().description(),
            "\u00A77Page: \u00A7f" + (holder.getPage() + 1) + "/" + holder.layout().pageCount(),
            "\u00A78Delete tool toggles click-to-delete",
            "\u00A78Shift-click from your inventory deposits blocks"
        ));
        if (holder.isPlayerSelect()) {
            lore.add("\u00A77Click to repair duplicate and hidden bindings.");
            lore.add("\u00A77Restores stocked or linked materials to free nodes.");
        } else {
            lore.add("\u00A77Set server nodes in tracking.server-bins.materials.");
            lore.add("\u00A77Players can list hidden stock with /nexus recover.");
        }
        return lore;
    }

    private ItemStack worldGroupItem(String worldGroup) {
        return navItem(Material.RECOVERY_COMPASS, "\u00A7dWorld group: \u00A7f" + worldGroup, List.of(
            "\u00A77Left-click: \u00A7fnext world group",
            "\u00A77Right-click: \u00A7fprevious world group"
        ));
    }

    private ItemStack storageModeItem(NexusTrackingManager.TrackingMode mode, NexusTrackingManager.TrackingMode current) {
        boolean active = mode == current;
        Material material = mode == NexusTrackingManager.TrackingMode.PLAYER ? Material.ENDER_CHEST : Material.CHEST;
        String name = mode == NexusTrackingManager.TrackingMode.PLAYER ? "\u00A7bPlayer Ledger" : "\u00A76Server Ledger";
        List<String> lore = new ArrayList<>();
        lore.add("\u00A77Click to inspect the " + prettyTrackingMode(mode).toLowerCase(java.util.Locale.ROOT) + " Nexus ledger.");
        lore.add(active ? "\u00A7aCurrently selected." : "\u00A78Stored separately from the other mode.");

        ItemStack item = navItem(material, name, lore);
        if (active) {
            NexusItem.setGlint(item, true);
        }
        return item;
    }

    private ItemStack deleteToolItem(NexusAdminGuiMode mode, AdminScope scope) {
        boolean active = mode == NexusAdminGuiMode.DELETE;
        ItemStack item = new ItemStack(Material.BARRIER);
        ItemMeta meta = item.getItemMeta();
        if (meta != null) {
            meta.setDisplayName(active ? "\u00A75Delete Tool \u00A77(ON)" : "\u00A75Delete Tool \u00A77(OFF)");
            List<String> lore = new ArrayList<>();
            lore.add("\u00A77Click to toggle delete mode");
            lore.add("\u00A78When ON, entries glow and click deletes");
            lore.add("\u00A77Scope: \u00A7f" + scope.description());
            meta.setLore(lore);
            meta.addItemFlags(ItemFlag.HIDE_ATTRIBUTES);
            item.setItemMeta(meta);
        }
        if (active) {
            NexusItem.setGlint(item, true);
        }
        return item;
    }

    private boolean canDispatch(Player player, InventoryView view, NexusAdminInventoryHolder holder) {
        return holder.session().isCurrent(plugin, player, view, holder.getInventory()) && canUseMenu(player, holder);
    }

    private boolean canUseMenu(Player player, NexusAdminInventoryHolder holder) {
        return holder.session().revision() == plugin.menuRevision() && holder.session().matchesViewer(plugin, player)
            && player.hasPermission(PERM_INSPECT) && plugin.getConfiguredWorldGroupNames().contains(holder.getWorldGroup());
    }

    private static boolean isOfferMode(NexusAdminInventoryHolder holder) {
        return holder.getMode() == NexusAdminGuiMode.VIEW && holder.getSlotToolMode() == NexusAdminSlotToolMode.NONE;
    }

    private boolean canEdit(Player player, String permission) {
        if (player.hasPermission(permission)) return true;
        player.sendMessage(PERM_SLOTS.equals(permission)
            ? "\u00A75You cannot change the Nexus's sealed nodes." : "\u00A75You cannot rewrite this Nexus.");
        return false;
    }

    @EventHandler(priority = EventPriority.HIGHEST)
    public void onClick(InventoryClickEvent event) {
        InventoryView view = event.getView();
        Inventory top = view.getTopInventory();
        if (!(top.getHolder() instanceof NexusAdminInventoryHolder holder)) return;

        int rawSlot = event.getRawSlot();
        boolean clickedTop = NexusMenuSession.isTopSlot(view, rawSlot);
        boolean wasCancelled = event.isCancelled();
        if (NexusMenuSession.protectsDisplay(event)) event.setCancelled(true);
        if (wasCancelled || event instanceof InventoryCreativeEvent || !(event.getWhoClicked() instanceof Player player)
            || !canDispatch(player, view, holder)
            || NexusPlacementListener.isPlacementPreview(event.getCurrentItem())
            || NexusPlacementListener.isPlacementPreview(event.getCursor())) return;
        ClickType click = event.getClick();
        if (clickedTop) {
            if (!NexusMenuSession.isTap(click)) return;
            int control = rawSlot - holder.getToolRowStart();
            if (control >= 0) {
                AdminAction action = footerAction(control);
                if (action != null) dispatchFooter(action, player, holder, click, BedrockNexusView.hasEmptyCursor(event));
                return;
            }
            int slot = holder.layout().slotAt(rawSlot);
            if (slot >= 0) dispatchNode(event, player, holder, slot);
        } else if (NexusMenuSession.isShiftTap(click) && isOfferMode(holder)
            && event.getClickedInventory() == view.getBottomInventory()
            && event.getClickedInventory() instanceof PlayerInventory && canEdit(player, PERM_ADJUST)) {
            offerInventory(event, player, holder);
        }
    }

    private enum AdminAction { TOGGLE_UNLOCK, TOGGLE_DELETE, TOGGLE_LOCK, REPAIR, WORLD_GROUP,
        SERVER_LEDGER, PLAYER_LEDGER, PREVIOUS_PAGE, NEXT_PAGE }

    private static AdminAction footerAction(int control) {
        return switch (control) {
            case SLOT_UNLOCK_TOOL -> AdminAction.TOGGLE_UNLOCK;
            case SLOT_DELETE_TOOL -> AdminAction.TOGGLE_DELETE;
            case SLOT_LOCK_TOOL -> AdminAction.TOGGLE_LOCK;
            case SLOT_INFO -> AdminAction.REPAIR;
            case SLOT_WORLD_GROUP -> AdminAction.WORLD_GROUP;
            case SLOT_VIEW_SERVER -> AdminAction.SERVER_LEDGER;
            case SLOT_VIEW_PLAYER -> AdminAction.PLAYER_LEDGER;
            case SLOT_PREVIOUS_PAGE -> AdminAction.PREVIOUS_PAGE;
            case SLOT_NEXT_PAGE -> AdminAction.NEXT_PAGE;
            default -> null;
        };
    }

    private void dispatchFooter(AdminAction action, Player player, NexusAdminInventoryHolder holder,
                                ClickType click, boolean emptyCursor) {
        switch (action) {
            case TOGGLE_UNLOCK, TOGGLE_LOCK -> {
                if (!holder.isPlayerSelect() || !canEdit(player, PERM_SLOTS)) return;
                var tool = action == AdminAction.TOGGLE_UNLOCK ? NexusAdminSlotToolMode.UNLOCK : NexusAdminSlotToolMode.LOCK;
                var next = holder.getSlotToolMode() == tool ? NexusAdminSlotToolMode.NONE : tool;
                reopen(player, holder, NexusAdminGuiMode.VIEW, next, holder.getScope(), holder.getPage());
            }
            case TOGGLE_DELETE -> {
                if (!canEdit(player, PERM_ADJUST)) return;
                var next = holder.getMode() == NexusAdminGuiMode.DELETE ? NexusAdminGuiMode.VIEW : NexusAdminGuiMode.DELETE;
                reopen(player, holder, next, NexusAdminSlotToolMode.NONE, holder.getScope(), holder.getPage());
            }
            case REPAIR -> {
                if (holder.isPlayerSelect() && isOfferMode(holder) && emptyCursor && canEdit(player, PERM_SLOTS)) {
                    updateLayout(player, holder, NexusMenuOperations.LayoutEdit.REPAIR, -1);
                }
            }
            case WORLD_GROUP -> {
                String group = cycleWorldGroup(holder.getWorldGroup(), click == ClickType.RIGHT ? -1 : 1);
                changeScope(player, holder, new AdminScope(group, holder.getStorageMode()));
            }
            case SERVER_LEDGER -> changeScope(player, holder,
                new AdminScope(holder.getWorldGroup(), NexusTrackingManager.TrackingMode.SERVER));
            case PLAYER_LEDGER -> changeScope(player, holder,
                new AdminScope(holder.getWorldGroup(), NexusTrackingManager.TrackingMode.PLAYER));
            case PREVIOUS_PAGE, NEXT_PAGE -> {
                int page = holder.getPage() + (action == AdminAction.PREVIOUS_PAGE ? -1 : 1);
                if (holder.layout().hasPage(page)) {
                    reopen(player, holder, holder.getMode(), holder.getSlotToolMode(), holder.getScope(), page);
                }
            }
        }
    }

    private enum NodeAction { SET_CAPACITY, DELETE, OFFER_AND_BIND, REBIND, WITHDRAW }

    private void dispatchNode(InventoryClickEvent event, Player player, NexusAdminInventoryHolder holder, int slot) {
        boolean emptyCursor = BedrockNexusView.hasEmptyCursor(event);
        if (!isOfferMode(holder) && !emptyCursor) return;
        if (holder.isPlayerSelect()
            && holder.getSlotCount() != getDesiredSlotCount(holder.getWorldGroup(), holder.getTargetUuid())) {
            refresh(player, holder);
            return;
        }
        if (holder.getSlotToolMode() != NexusAdminSlotToolMode.NONE) {
            if (holder.isPlayerSelect() && canEdit(player, PERM_SLOTS)) {
                runNodeAction(NodeAction.SET_CAPACITY, event, player, holder, slot, null);
            }
            return;
        }
        if (holder.isPlayerSelect() && slot >= holder.getSlotCount() || !canEdit(player, PERM_ADJUST)) return;

        Material material = holder.isPlayerSelect()
            ? plugin.getNexusTrackingManager().getSlotMaterial(holder.getWorldGroup(), holder.getTargetUuid(), slot, Material.AIR)
            : plugin.getServerBinMaterialMap().get(slot);
        boolean bound = material != null && !material.isAir();
        if (holder.isPlayerSelect() && isOfferMode(holder) && !emptyCursor) {
            if (!bound) {
                runNodeAction(NodeAction.OFFER_AND_BIND, event, player, holder, slot, material);
                return;
            }
            if (event.getClick() == ClickType.LEFT) {
                runNodeAction(NodeAction.REBIND, event, player, holder, slot, material);
                return;
            }
        }
        if (bound && material.isItem()) {
            runNodeAction(holder.getMode() == NexusAdminGuiMode.DELETE ? NodeAction.DELETE : NodeAction.WITHDRAW,
                event, player, holder, slot, material);
        }
    }

    private void runNodeAction(NodeAction action, InventoryClickEvent event, Player player,
                               NexusAdminInventoryHolder holder, int slot, Material material) {
        switch (action) {
            case SET_CAPACITY -> updateLayout(player, holder,
                holder.getSlotToolMode() == NexusAdminSlotToolMode.UNLOCK
                    ? NexusMenuOperations.LayoutEdit.UNLOCK : NexusMenuOperations.LayoutEdit.LOCK, slot);
            case DELETE -> deleteNode(player, holder, material);
            case OFFER_AND_BIND -> {
                ItemStack cursor = event.getCursor();
                if (!plugin.canOfferToNexus(player, cursor)) return;
                int requested = event.getClick() == ClickType.RIGHT ? 1 : cursor.getAmount();
                offer(player, holder, cursor.getType(), requested, slot, accepted -> {
                    event.getView().setCursor(NexusMenuOperations.remainder(cursor, accepted));
                    return accepted;
                });
            }
            case REBIND -> {
                ItemStack cursor = event.getCursor();
                if (plugin.canOfferToNexus(player, cursor) && bindNode(player, holder, slot, cursor.getType())) {
                    refresh(player, holder);
                }
            }
            case WITHDRAW -> withdrawNode(player, holder, slot, material);
        }
    }

    private void offerInventory(InventoryClickEvent event, Player player, NexusAdminInventoryHolder holder) {
        ItemStack clicked = event.getCurrentItem();
        if (clicked == null || clicked.getType().isAir() || !plugin.canOfferToNexus(player, clicked)) return;
        Material material = clicked.getType();
        if (!operations.acceptsAdminOffer(holder.getScope(), holder.getTargetUuid(), material)) {
            player.sendMessage("\u00A75That block is not bound to a node in this Nexus.");
            return;
        }
        int inventorySlot = event.getSlot();
        offer(player, holder, material, clicked.getAmount(), -1,
            accepted -> NexusMenuOperations.takeFromSlot(player, inventorySlot, clicked, accepted));
    }

    private void deleteNode(Player player, NexusAdminInventoryHolder holder, Material material) {
        UUID target = holder.getTargetUuid();
        var status = operations.deleteAdminNode(player, holder.getScope(), target, material);
        if (!reportEditStatus(player, holder, status)) return;
        player.sendMessage("\u00A7aDeleted \u00A7f" + material.name() + "\u00A7a from \u00A7f" + resolveName(target)
            + "\u00A77 (" + holder.getScope().description() + ")\u00A7a.");
        refresh(player, holder);
    }

    private void withdrawNode(Player player, NexusAdminInventoryHolder holder, int slot, Material material) {
        UUID target = holder.getTargetUuid();
        var scope = holder.getScope();
        switch (operations.withdrawAdminNode(player, scope, target, material)) {
            case NexusMenuOperations.EmptyNode(boolean clearable) -> {
                if (clearable) {
                    if (bindNode(player, holder, slot, null)) refresh(player, holder);
                } else {
                    player.sendMessage("\u00A75The Nexus answers with silence.");
                    refresh(player, holder);
                }
            }
            case NexusMenuOperations.WithdrawalRejected(var status) -> reportEditStatus(player, holder, status);
            case NexusMenuOperations.InventoryFull ignored -> showInventoryFull(player);
            case NexusMenuOperations.Withdrawn(var result) -> {
                if (NexusGUI.showTransferUnavailable(player, result)) return;
                if (result.accepted() == 0) {
                    showInventoryFull(player);
                    return;
                }
                player.sendMessage("\u00A7aWithdrew " + result.accepted() + " " + NexusGUI.prettyName(material)
                    + "\u00A77 (" + scope.description() + ")\u00A7a.");
                refresh(player, holder);
            }
        }
    }

    private static void showInventoryFull(Player player) {
        player.sendMessage("\u00A75Your inventory has no space for that block.");
    }

    private void changeScope(Player player, NexusAdminInventoryHolder holder, AdminScope scope) {
        if (!scope.equals(holder.getScope())) {
            reopen(player, holder, NexusAdminGuiMode.VIEW, NexusAdminSlotToolMode.NONE, scope, 0);
        }
    }

    private boolean bindNode(Player player, NexusAdminInventoryHolder holder, int slot, Material material) {
        var check = operations.checkBinding(holder.getScope(), holder.getTargetUuid(), slot, material, true);
        if (!NexusGUI.reportBindingProblem(player, check) || !check.changed()) return false;
        var result = operations.recordBinding(holder.getScope(), holder.getTargetUuid(), slot, material, player);
        if (NexusGUI.showTransferUnavailable(player, result)) return false;
        String effect = material == null ? "Cleared node " : "Bound " + NexusGUI.prettyName(material) + " to node ";
        player.sendMessage("\u00A7a" + effect + (slot + 1) + "\u00A77 (" + holder.getScope().description() + ")\u00A7a.");
        return true;
    }

    private boolean reportEditStatus(Player player, NexusAdminInventoryHolder holder, AdminStatus status) {
        if (status == AdminStatus.APPLIED) return true;
        player.sendMessage("\u00A75" + status.message + " \u00A77(" + holder.getScope().description() + ")");
        return false;
    }

    private void offer(Player player, NexusAdminInventoryHolder holder, Material material, int requested, int bindingSlot,
                       IntUnaryOperator removeItems) {
        StorageManager storage = plugin.getStorageManager();
        var scope = holder.getScope();
        var target = holder.getTargetUuid();
        String name = material.name();
        if (bindingSlot >= 0 && !NexusGUI.reportBindingProblem(player,
            operations.checkBinding(scope, target, bindingSlot, material, false))) return;
        if (!reportEditStatus(player, holder, storage.adminEditStatus(scope, target, name))) return;
        var transfer = operations.transferAdmin(player, scope, target, material, requested, bindingSlot, removeItems);
        if (NexusGUI.showTransferUnavailable(player, transfer)) return;
        int accepted = transfer.accepted();
        if (bindingSlot >= 0) {
            player.sendMessage("\u00A7aBound " + NexusGUI.prettyName(material) + " to node " + (bindingSlot + 1)
                + "\u00A77 (" + scope.description() + ")\u00A7a.");
        }
        if (accepted > 0) {
            player.sendMessage("\u00A7aDeposited " + accepted + " " + NexusGUI.prettyName(material)
                + "\u00A77 (" + scope.description() + ")\u00A7a.");
        }
        if (accepted > 0 || bindingSlot >= 0) refresh(player, holder);
        if (accepted < requested) player.sendMessage("\u00A75That ledger cannot hold any more " + NexusGUI.prettyName(material) + ".");
    }

    @EventHandler(priority = EventPriority.HIGHEST)
    public void onDrag(InventoryDragEvent event) {
        InventoryView view = event.getView();
        if (!(view.getTopInventory().getHolder() instanceof NexusAdminInventoryHolder holder)) return;
        if (event.getRawSlots().stream().noneMatch(slot -> NexusMenuSession.isTopSlot(view, slot))) return;

        boolean wasCancelled = event.isCancelled();
        event.setCancelled(true);
        if (wasCancelled || !(event.getWhoClicked() instanceof Player player) || !canDispatch(player, view, holder)
            || !isOfferMode(holder) || !holder.isPlayerSelect() || event.getNewItems().size() != 1
            || !canEdit(player, PERM_ADJUST)) return;

        int slot = holder.layout().slotAt(event.getRawSlots().iterator().next());
        if (slot < 0 || slot >= holder.getSlotCount()
            || slot >= getDesiredSlotCount(holder.getWorldGroup(), holder.getTargetUuid())) return;
        ItemStack stack = event.getOldCursor();
        if (NexusPlacementListener.isPlacementPreview(stack)) return;
        if (stack.getType() == Material.AIR) return;
        if (!plugin.canOfferToNexus(player, stack)) return;

        if (bindNode(player, holder, slot, stack.getType())) refresh(player, holder);
    }

    private void updateLayout(Player player, NexusAdminInventoryHolder holder, NexusMenuOperations.LayoutEdit edit, int slot) {
        AdminScope scope = holder.getScope();
        UUID target = holder.getTargetUuid();
        boolean repair = edit == NexusMenuOperations.LayoutEdit.REPAIR;
        var result = operations.editLayout(player, scope, target, edit, slot);
        switch (result) {
            case NexusMenuOperations.CapacityUnchanged(int before) ->
                player.sendMessage("\u00A77The unlocked node count is already " + before + ".");
            case NexusMenuOperations.NodesWouldHide(var materials) ->
                player.sendMessage("\u00A75Keep more nodes unlocked or free an unlocked node for "
                    + materialList(materials) + ". Withdraw stock or disconnect linked nodes to free space.");
            case NexusMenuOperations.LayoutSaved(var status, int before, int after, boolean changed, var orphaned) -> {
                if (!reportEditStatus(player, holder, status)) return;
                if (repair) {
                    player.sendMessage(changed ? "\u00A7aRepaired node bindings." : "\u00A77No bindings needed repair.");
                } else {
                    plugin.syncNexusItemsToStoredSlots(target, scope.worldGroup());
                    player.sendMessage("\u00A7aUnlocked nodes: " + before + " -> " + after
                        + "\u00A77 (" + scope.description() + ")\u00A7a.");
                }
                if (!orphaned.isEmpty()) {
                    player.sendMessage("\u00A77Still without an accessible node: " + materialList(orphaned)
                        + ". Unlock more nodes or have the player use /nexus recover or Node Networking.");
                }
                refresh(player, holder);
            }
        }
    }

    private static String materialList(Set<String> names) {
        return names.stream().sorted().map(name -> {
            Material material = Material.matchMaterial(name);
            return material == null ? name : NexusGUI.prettyName(material);
        }).collect(java.util.stream.Collectors.joining(", "));
    }

    private String prettyTrackingMode(NexusTrackingManager.TrackingMode mode) {
        return mode == NexusTrackingManager.TrackingMode.PLAYER ? "Player" : "Server";
    }

    private int getDesiredSlotCount(String worldGroup, UUID targetUuid) {
        return plugin.unlockedNodes(worldGroup, targetUuid);
    }

    private List<Integer> getPlayerDisplaySlots(String group, UUID target) {
        // Let admins inspect old bindings above the playable capacity.
        int max = plugin.nodeCapacity().max();
        List<Integer> slots = new ArrayList<>(NexusNodeLayout.unlockedSlots(max));
        plugin.getNexusTrackingManager().getAllSlotMaterials(group, target).forEach((slot, material) -> {
            if (slot >= max && slot < NexusCapacity.TAG_LIMIT && material != null) slots.add(slot);
        });
        return slots;
    }

    private String cycleWorldGroup(String currentWorldGroup, int direction) {
        List<String> groups = plugin.getConfiguredWorldGroupNames();
        int index = groups.indexOf(currentWorldGroup);
        return groups.get(Math.floorMod(index + direction, groups.size()));
    }

    private ItemStack emptySlotItem(AdminScope scope) {
        ItemStack icon = new ItemStack(Material.LIGHT_GRAY_STAINED_GLASS_PANE, 1);
        ItemMeta meta = icon.getItemMeta();
        if (meta != null) {
            meta.setDisplayName("\u00A7r\u00A77Unbound Node");
            List<String> lore = new ArrayList<>();
            lore.add("\u00A77Scope: \u00A7f" + scope.description());
            lore.add("\u00A78\u00A7oNo block bound.");
            lore.add("\u00A77Offer a block here to bind this node.");
            meta.setLore(lore);
            meta.setEnchantmentGlintOverride(true);
            icon.setItemMeta(meta);
        }
        return icon;
    }

    private ItemStack sealedSlotItem(AdminScope scope, boolean canUnlock, boolean lockMode) {
        ItemStack icon = new ItemStack(Material.ENDER_PEARL, 1);
        ItemMeta meta = icon.getItemMeta();
        if (meta != null) {
            meta.setDisplayName("\u00A7r\u00A75Locked Node");
            List<String> lore = new ArrayList<>();
            lore.add("\u00A77Scope: \u00A7f" + scope.description());
            lore.add("\u00A78\u00A7oThe node resists the hand.");
            if (canUnlock) {
                lore.add("\u00A7aNode tool active: \u00A7fclick to unlock");
            } else if (lockMode) {
                lore.add("\u00A75Node tool active: \u00A7fclick to set lock point");
            } else {
                lore.add("\u00A77A stronger Nexus may remember more.");
            }
            meta.setLore(lore);

            icon.setItemMeta(meta);
        }
        NexusItem.setGlint(icon, true);
        return icon;
    }

    private ItemStack slotToolItem(NexusAdminSlotToolMode tool, NexusAdminSlotToolMode current, boolean enabled, AdminScope scope) {
        boolean active = tool != null && tool == current && current != NexusAdminSlotToolMode.NONE;
        Material mat;
        String name;
        List<String> lore = new ArrayList<>();
        lore.add("\u00A77Scope: \u00A7f" + scope.description());

        if (tool == NexusAdminSlotToolMode.UNLOCK) {
            mat = Material.LIME_DYE;
            name = active ? "\u00A7aUnlock Nodes Tool \u00A77(ON)" : "\u00A7aUnlock Nodes Tool";
            lore.add("\u00A77Click to toggle.");
            lore.add("\u00A77When ON: click a sealed node to unlock");
            lore.add("\u00A77up to that node.");
        } else {
            mat = Material.RED_DYE;
            name = active ? "\u00A75Seal Nodes Tool \u00A77(ON)" : "\u00A75Seal Nodes Tool";
            lore.add("\u00A77Click to toggle.");
            lore.add("\u00A77When ON: click the first node you");
            lore.add("\u00A77want to become locked.");
        }

        if (!enabled) {
            lore.add("\u00A78(Select the Player Ledger to use this tool.)");
        }

        ItemStack item = navItem(mat, name, lore);
        if (active) {
            NexusItem.setGlint(item, true);
        }
        return item;
    }

    private String resolveName(UUID uuid) {
        try {
            Player online = Bukkit.getPlayer(uuid);
            if (online != null) return online.getName();
        } catch (Throwable ignored) {
        }

        try {
            OfflinePlayer off = Bukkit.getOfflinePlayer(uuid);
            if (off != null && off.getName() != null) return off.getName();
        } catch (Throwable ignored) {
        }

        return uuid == null ? "unknown" : uuid.toString();
    }
}
