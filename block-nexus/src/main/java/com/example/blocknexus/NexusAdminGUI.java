package com.example.blocknexus;

import com.example.blocknexus.NexusPlugin.AdminScope;
import com.example.blocknexus.StorageManager.AdminActor;
import com.example.blocknexus.StorageManager.AdminStatus;
import org.bukkit.Bukkit;
import org.bukkit.Material;
import org.bukkit.NamespacedKey;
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
import org.bukkit.persistence.PersistentDataType;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.function.IntUnaryOperator;

public class NexusAdminGUI implements Listener {
    private static final int PAGE_SIZE = 45;
    private static final int TOOL_SIZE = 9;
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
    private final NamespacedKey keyMaterial;
    private final Set<Material> trackedMaterials;
    private final Map<Integer, Material> slotMaterialMap;
    private final Map<ViewKey, Selection> selections = new HashMap<>();

    private record ViewKey(UUID viewer, UUID target) {}

    private record Selection(AdminScope scope, int page) {}

    public NexusAdminGUI(NexusPlugin plugin) {
        this.plugin = plugin;
        this.keyMaterial = new NamespacedKey(plugin, "nexus_admin_mat");
        this.trackedMaterials = loadTrackedMaterials(plugin);
        this.slotMaterialMap = loadSlotMaterialMap(plugin);
    }

    AdminScope selectedScope(Player viewer, UUID targetUuid) {
        Selection selected = selections.get(new ViewKey(viewer.getUniqueId(), targetUuid));
        return selected != null && plugin.getConfiguredWorldGroupNames().contains(selected.scope().worldGroup())
            ? selected.scope() : null;
    }

    void open(Player viewer, UUID targetUuid, AdminScope scope) {
        Selection previous = selections.get(new ViewKey(viewer.getUniqueId(), targetUuid));
        int page = previous != null && previous.scope().equals(scope) ? previous.page() : 0;
        open(viewer, targetUuid, NexusAdminGuiMode.VIEW, NexusAdminSlotToolMode.NONE, scope, page);
    }

    private void open(Player viewer, UUID targetUuid, NexusAdminGuiMode mode, NexusAdminSlotToolMode slotToolMode,
                      AdminScope scope, int requestedPage) {
        if (!viewer.hasPermission(PERM_INSPECT) || !plugin.getConfiguredWorldGroupNames().contains(scope.worldGroup())) return;
        boolean playerSelect = scope.mode() == NexusTrackingManager.TrackingMode.PLAYER;
        int unlockedSlots = playerSelect ? getDesiredSlotCount(scope.worldGroup(), targetUuid) : slotMaterialMap.size();
        int displaySlots = playerSelect ? getPlayerDisplaySlots(scope.worldGroup(), targetUuid)
            : slotMaterialMap.keySet().stream().mapToInt(Integer::intValue).max().orElse(-1) + 1;
        int page = Math.clamp(requestedPage, 0, lastPage(displaySlots));
        int visibleSlots = Math.min(PAGE_SIZE, displaySlots - page * PAGE_SIZE);
        int nexusSize = Math.max(1, (visibleSlots + 8) / 9) * 9;
        String title = "\u00A7dNexus\u00A77: " + resolveName(targetUuid);

        NexusAdminInventoryHolder holder = new NexusAdminInventoryHolder(
            NexusMenuSession.open(plugin, viewer), targetUuid, mode, scope, page, unlockedSlots, displaySlots, nexusSize, nexusSize, slotToolMode
        );
        Inventory inv = Bukkit.createInventory(holder, nexusSize + TOOL_SIZE, title);
        holder.setInventory(inv);
        fill(inv, holder);
        viewer.openInventory(inv);
        selections.put(new ViewKey(viewer.getUniqueId(), targetUuid), new Selection(scope, page));
    }

    private static int lastPage(int displaySlots) {
        return Math.max(0, displaySlots - 1) / PAGE_SIZE;
    }

    private void reopen(Player viewer, NexusAdminInventoryHolder holder, NexusAdminGuiMode mode,
                        NexusAdminSlotToolMode slotToolMode, AdminScope scope, int page) {
        // Bukkit requires inventory navigation to run after the click/drag transaction.
        Bukkit.getScheduler().runTask(plugin, () -> {
            InventoryView view = viewer.getOpenInventory();
            if (viewer.isOnline() && canDispatch(viewer, view, holder)) {
                open(viewer, holder.getTargetUuid(), mode, slotToolMode, scope, page);
            }
        });
    }

    private void refresh(Player viewer, NexusAdminInventoryHolder holder) {
        reopen(viewer, holder, holder.getMode(), holder.getSlotToolMode(), holder.getScope(), holder.getPage());
    }

    private void fill(Inventory inv, NexusAdminInventoryHolder holder) {
        inv.clear();

        UUID targetUuid = holder.getTargetUuid();
        String worldGroup = holder.getWorldGroup();
        boolean playerSelect = holder.isPlayerSelect();
        int unlockedSlots = holder.getSlotCount();
        int displaySlots = holder.getDisplaySlots();
        int nexusSize = holder.getNexusSize();
        boolean deleteMode = holder.getMode() == NexusAdminGuiMode.DELETE;
        NexusAdminSlotToolMode slotToolMode = holder.getSlotToolMode();

        int offset = holder.getPage() * PAGE_SIZE;
        int visibleSlots = Math.min(nexusSize, displaySlots - offset);
        for (int rawSlot = 0; rawSlot < visibleSlots; rawSlot++) {
            int i = offset + rawSlot;

            if (!playerSelect && !slotMaterialMap.containsKey(i)) continue;

            Material defaultMat = playerSelect ? Material.AIR : slotMaterialMap.get(i);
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
                meta.setDisplayName("\u00A7r\u00A7d" + prettyName(mat));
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
                meta.getPersistentDataContainer().set(keyMaterial, PersistentDataType.STRING, mat.name());
                meta.addItemFlags(ItemFlag.HIDE_ATTRIBUTES);
                icon.setItemMeta(meta);
            }
            if (deleteMode && !locked) {
                NexusItem.setGlint(icon, true);
            }
            inv.setItem(rawSlot, icon);
        }

        int toolRowStart = holder.getToolRowStart();
        if (inv.getSize() >= toolRowStart + TOOL_SIZE) {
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
            if (holder.getPage() < lastPage(displaySlots)) {
                inv.setItem(toolRowStart + SLOT_NEXT_PAGE, navItem(Material.ARROW, "\u00A7fNext page", List.of()));
            }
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
            "\u00A77Page: \u00A7f" + (holder.getPage() + 1) + "/" + (lastPage(holder.getDisplaySlots()) + 1),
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
        return holder.session().isCurrent(plugin, player, view, holder.getInventory())
            && player.hasPermission(PERM_INSPECT)
            && plugin.getConfiguredWorldGroupNames().contains(holder.getWorldGroup());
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

        int topSize = top.getSize();
        int rawSlot = event.getRawSlot();
        boolean clickedTop = NexusMenuSession.isTopSlot(view, rawSlot);
        boolean wasCancelled = event.isCancelled();
        if (NexusMenuSession.protectsDisplay(event)) event.setCancelled(true);
        if (wasCancelled || event instanceof InventoryCreativeEvent || !(event.getWhoClicked() instanceof Player player)
            || !canDispatch(player, view, holder)
            || NexusPlacementListener.isPlacementPreview(event.getCurrentItem())
            || NexusPlacementListener.isPlacementPreview(event.getCursor())) return;
        if (clickedTop && !NexusMenuSession.isTap(event.getClick())) return;

        if (clickedTop) {
            int toolStart = holder.getToolRowStart();
            if (topSize >= toolStart + TOOL_SIZE) {
                if (rawSlot == toolStart + SLOT_UNLOCK_TOOL) {
                    if (!holder.isPlayerSelect() || !canEdit(player, PERM_SLOTS)) return;
                    NexusAdminSlotToolMode next = holder.getSlotToolMode() == NexusAdminSlotToolMode.UNLOCK
                        ? NexusAdminSlotToolMode.NONE
                        : NexusAdminSlotToolMode.UNLOCK;
                    reopen(player, holder, NexusAdminGuiMode.VIEW, next, holder.getScope(), holder.getPage());
                    return;
                }
                if (rawSlot == toolStart + SLOT_DELETE_TOOL) {
                    if (!canEdit(player, PERM_ADJUST)) return;
                    NexusAdminGuiMode next = holder.getMode() == NexusAdminGuiMode.DELETE ? NexusAdminGuiMode.VIEW : NexusAdminGuiMode.DELETE;
                    reopen(player, holder, next, NexusAdminSlotToolMode.NONE, holder.getScope(), holder.getPage());
                    return;
                }
                if (rawSlot == toolStart + SLOT_LOCK_TOOL) {
                    if (!holder.isPlayerSelect() || !canEdit(player, PERM_SLOTS)) return;
                    NexusAdminSlotToolMode next = holder.getSlotToolMode() == NexusAdminSlotToolMode.LOCK
                        ? NexusAdminSlotToolMode.NONE
                        : NexusAdminSlotToolMode.LOCK;
                    reopen(player, holder, NexusAdminGuiMode.VIEW, next, holder.getScope(), holder.getPage());
                    return;
                }
                if (rawSlot == toolStart + SLOT_INFO && holder.isPlayerSelect()
                    && isOfferMode(holder) && BedrockNexusView.hasEmptyCursor(event)) {
                    if (canEdit(player, PERM_SLOTS)) updateLayout(player, holder,
                        plugin.getStorageManager().getUpgradedSlots(holder.getWorldGroup(), holder.getTargetUuid()), true);
                    return;
                }
                if (rawSlot == toolStart + SLOT_WORLD_GROUP) {
                    String nextWorldGroup = cycleWorldGroup(holder.getWorldGroup(), event.getClick().isRightClick() ? -1 : 1);
                    changeScope(player, holder, new AdminScope(nextWorldGroup, holder.getStorageMode()));
                    return;
                }
                if (rawSlot == toolStart + SLOT_VIEW_SERVER) {
                    changeScope(player, holder, new AdminScope(holder.getWorldGroup(), NexusTrackingManager.TrackingMode.SERVER));
                    return;
                }
                if (rawSlot == toolStart + SLOT_VIEW_PLAYER) {
                    changeScope(player, holder, new AdminScope(holder.getWorldGroup(), NexusTrackingManager.TrackingMode.PLAYER));
                    return;
                }
                if (rawSlot == toolStart + SLOT_PREVIOUS_PAGE || rawSlot == toolStart + SLOT_NEXT_PAGE) {
                    int step = rawSlot == toolStart + SLOT_PREVIOUS_PAGE ? -1 : 1;
                    int page = holder.getPage() + step;
                    if (page >= 0 && page <= lastPage(holder.getDisplaySlots())) {
                        reopen(player, holder, holder.getMode(), holder.getSlotToolMode(), holder.getScope(), page);
                    }
                    return;
                }
                if (rawSlot >= toolStart && rawSlot < toolStart + TOOL_SIZE) {
                    return;
                }
            }

            if (rawSlot < 0 || rawSlot >= holder.getNexusSize()) return;
            int slot = holder.getPage() * PAGE_SIZE + rawSlot;
            if (slot < 0 || slot >= holder.getDisplaySlots()) return;
            if (!isOfferMode(holder) && !BedrockNexusView.hasEmptyCursor(event)) return;

            if (holder.isPlayerSelect()
                && holder.getSlotCount() != getDesiredSlotCount(holder.getWorldGroup(), holder.getTargetUuid())) {
                refresh(player, holder);
                return;
            }
            if (holder.getSlotToolMode() != NexusAdminSlotToolMode.NONE) {
                if (holder.isPlayerSelect() && canEdit(player, PERM_SLOTS)) handleSlotToolClick(player, holder, slot);
                return;
            }
            if (holder.isPlayerSelect() && slot >= holder.getSlotCount()) return;
            if (!canEdit(player, PERM_ADJUST)) return;

            UUID targetUuid = holder.getTargetUuid();
            String worldGroup = holder.getWorldGroup();
            NexusTrackingManager tracking = plugin.getNexusTrackingManager();

            Material defaultMat = holder.isPlayerSelect() ? Material.AIR : slotMaterialMap.get(slot);
            Material mat = holder.isPlayerSelect() && tracking != null
                ? tracking.getSlotMaterial(worldGroup, targetUuid, slot, defaultMat)
                : defaultMat;

            // Player-select: if slot is empty/unbound and clicking with an item on cursor, bind + offer (mirror NexusGUI)
            if (holder.getMode() != NexusAdminGuiMode.DELETE && holder.isPlayerSelect() && (mat == null || mat == Material.AIR)) {
                ItemStack cursor = event.getCursor();
                if (cursor != null && cursor.getType() != Material.AIR) {
                    if (!plugin.canOfferToNexus(player, cursor)) return;
                    int requested = event.getClick().isRightClick() ? 1 : cursor.getAmount();
                    offer(player, holder, cursor.getType(), requested, slot, accepted -> {
                        event.getView().setCursor(NexusGUI.remainder(cursor, accepted));
                        return accepted;
                    });
                    return;
                }

                // empty slot with empty cursor: nothing to do
                return;
            }

            // If player-select is enabled, allow binding by left-clicking with an item on cursor.
            if (holder.getMode() != NexusAdminGuiMode.DELETE && holder.isPlayerSelect() && event.getClick().isLeftClick()) {
                ItemStack cursor = event.getCursor();
                if (cursor != null && cursor.getType() != Material.AIR) {
                    if (!plugin.canOfferToNexus(player, cursor)) return;
                    if (bindNode(player, holder, slot, cursor.getType())) refresh(player, holder);
                    return;
                }
            }

            if (mat == null || mat == Material.AIR || !mat.isItem()) return;

            StorageManager storage = plugin.getStorageManager();
            if (holder.getMode() == NexusAdminGuiMode.DELETE) {
                var result = storage.adjustAdminAmount(holder.getScope(), targetUuid, mat.name(), 0, false,
                    "GUI_DELETE", new AdminActor(player.getUniqueId(), player.getName()));
                if (!reportEditStatus(player, holder, result.status())) return;
                player.sendMessage("\u00A7aDeleted \u00A7f" + mat.name() + "\u00A7a from \u00A7f" + resolveName(targetUuid) + "\u00A77 (" + holder.getScope().description() + ")\u00A7a.");
                refresh(player, holder);
                return;
            }

            int currentAmount = storage.getAmount(holder.getStorageMode(), worldGroup, targetUuid, mat.name());
            if (currentAmount <= 0) {
                if (holder.isPlayerSelect() && tracking != null) {
                    if (bindNode(player, holder, slot, null)) refresh(player, holder);
                    return;
                }
                player.sendMessage("\u00A75The Nexus answers with silence.");
                refresh(player, holder);
                return;
            }
            if (!reportEditStatus(player, holder, storage.adminEditStatus(holder.getScope(), targetUuid, mat.name()))) return;
            int requested = Math.min(mat.getMaxStackSize(), currentAmount);
            int capacity = NexusGUI.getMaxWithdrawAmount(player, mat, requested);
            if (capacity == 0) {
                player.sendMessage("\u00A75Your inventory has no space for that block.");
                return;
            }

            var transfer = storage.transferAdmin(holder.getScope(), targetUuid, mat.name(), -capacity, -1,
                new AdminActor(player.getUniqueId(), player.getName()),
                accepted -> NexusGUI.deliverWithdrawal(player, mat, accepted));
            if (NexusGUI.showTransferUnavailable(player, transfer)) return;
            if (transfer.accepted() == 0) {
                player.sendMessage("\u00A75Your inventory has no space for that block.");
                return;
            }
            player.sendMessage("\u00A7aWithdrew " + transfer.accepted() + " " + prettyName(mat)
                + "\u00A77 (" + holder.getScope().description() + ")\u00A7a.");

            refresh(player, holder);
            return;
        }

        // Shift-clicks from the viewer's inventory offer blocks in view mode.
        if (isOfferMode(holder) && event.isShiftClick() && event.getClickedInventory() == view.getBottomInventory()
            && event.getClickedInventory() instanceof PlayerInventory && canEdit(player, PERM_ADJUST)) {
            ItemStack clicked = event.getCurrentItem();
            if (clicked == null || clicked.getType() == Material.AIR) return;

            if (!plugin.canOfferToNexus(player, clicked)) return;
            Material mat = clicked.getType();
            UUID targetUuid = holder.getTargetUuid();
            String worldGroup = holder.getWorldGroup();

            if (!isOfferAllowed(worldGroup, targetUuid, mat, holder.getStorageMode())) {
                player.sendMessage("\u00A75That block is not bound to a node in this Nexus.");
                return;
            }

            offer(player, holder, mat, clicked.getAmount(), -1, accepted -> {
                player.getInventory().setItem(event.getSlot(), NexusGUI.remainder(clicked, accepted));
                return accepted;
            });
        }
    }

    private void changeScope(Player player, NexusAdminInventoryHolder holder, AdminScope scope) {
        if (!scope.equals(holder.getScope())) {
            reopen(player, holder, NexusAdminGuiMode.VIEW, NexusAdminSlotToolMode.NONE, scope, 0);
        }
    }

    private boolean bindNode(Player player, NexusAdminInventoryHolder holder, int slot, Material material) {
        var check = plugin.getNexusTrackingManager().validateBinding(plugin.getStorageManager(), holder.getScope(),
            holder.getTargetUuid(), slot, material, true);
        if (!NexusGUI.reportBindingProblem(player, check) || !check.changed()) return false;
        var result = plugin.getStorageManager().recordNodeBinding(holder.getScope(), holder.getTargetUuid(), slot,
            material, new AdminActor(player.getUniqueId(), player.getName()));
        if (NexusGUI.showTransferUnavailable(player, result)) return false;
        String effect = material == null ? "Cleared node " : "Bound " + prettyName(material) + " to node ";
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
        if (bindingSlot >= 0 && !NexusGUI.reportBindingProblem(player, plugin.getNexusTrackingManager()
            .validateBinding(storage, scope, target, bindingSlot, material, false))) return;
        if (!reportEditStatus(player, holder, storage.adminEditStatus(scope, target, name))) return;
        var transfer = storage.transferAdmin(scope, target, name, requested, bindingSlot,
            new AdminActor(player.getUniqueId(), player.getName()), removeItems);
        if (NexusGUI.showTransferUnavailable(player, transfer)) return;
        int accepted = transfer.accepted();
        if (bindingSlot >= 0) {
            player.sendMessage("\u00A7aBound " + prettyName(material) + " to node " + (bindingSlot + 1)
                + "\u00A77 (" + scope.description() + ")\u00A7a.");
        }
        if (accepted > 0) {
            player.sendMessage("\u00A7aDeposited " + accepted + " " + prettyName(material)
                + "\u00A77 (" + scope.description() + ")\u00A7a.");
        }
        if (accepted > 0 || bindingSlot >= 0) refresh(player, holder);
        if (accepted < requested) player.sendMessage("\u00A75That ledger cannot hold any more " + prettyName(material) + ".");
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

        int rawSlot = event.getRawSlots().iterator().next();
        if (rawSlot >= holder.getNexusSize()) return;
        int slot = holder.getPage() * PAGE_SIZE + rawSlot;
        if (slot >= holder.getDisplaySlots() || slot >= holder.getSlotCount()
            || slot >= getDesiredSlotCount(holder.getWorldGroup(), holder.getTargetUuid())) return;
        ItemStack stack = event.getOldCursor();
        if (NexusPlacementListener.isPlacementPreview(stack)) return;
        if (stack.getType() == Material.AIR) return;
        if (!plugin.canOfferToNexus(player, stack)) return;

        if (bindNode(player, holder, slot, stack.getType())) refresh(player, holder);
    }

    private void handleSlotToolClick(Player player, NexusAdminInventoryHolder holder, int rawSlot) {
        UUID targetUuid = holder.getTargetUuid();
        String worldGroup = holder.getWorldGroup();
        int displaySlots = Math.max(0, holder.getDisplaySlots());
        if (rawSlot < 0 || rawSlot >= displaySlots) return;

        int beforeDesired = getDesiredSlotCount(worldGroup, targetUuid);
        int newStored;
        if (holder.getSlotToolMode() == NexusAdminSlotToolMode.UNLOCK) {
            newStored = Math.max(beforeDesired, rawSlot + 1);
        } else {
            // LOCK: click the first slot you want to become locked.
            newStored = Math.min(beforeDesired, rawSlot);
        }
        newStored = Math.max(0, Math.min(displaySlots, newStored));

        updateLayout(player, holder, newStored, false);
    }

    private void updateLayout(Player player, NexusAdminInventoryHolder holder, int newStored, boolean repair) {
        var scope = holder.getScope();
        UUID target = holder.getTargetUuid();
        var storage = plugin.getStorageManager();
        var tracking = plugin.getNexusTrackingManager();
        int stored = storage.getUpgradedSlots(scope.worldGroup(), target);
        NexusCapacity capacity = plugin.nodeCapacity();
        int before = capacity.unlocked(stored);
        int after = capacity.unlocked(newStored);
        if (!repair && before == after) {
            player.sendMessage("\u00A77The unlocked node count is already " + before + ".");
            return;
        }

        var snapshot = tracking.bindingSnapshot(scope.worldGroup(), target);
        var plan = tracking.planLayout(snapshot.bindings(), tracking.protectedMaterials(storage, scope, target),
            before, after);
        if (!plan.wouldHide().isEmpty()) {
            player.sendMessage("\u00A75Keep more nodes unlocked or free an unlocked node for "
                + materialList(plan.wouldHide()) + ". Withdraw stock or disconnect linked nodes to free space.");
            return;
        }
        String action = repair ? "GUI_REPAIR_NODES" : "GUI_SLOTS_SET";
        var result = storage.commitNodeLayout(tracking, scope, target, snapshot, repair ? stored : after, plan,
            action, new AdminActor(player.getUniqueId(), player.getName()));
        if (!reportEditStatus(player, holder, result)) return;

        if (!repair) {
            plugin.syncNexusItemsToStoredSlots(target, scope.worldGroup());
            player.sendMessage("\u00A7aUnlocked nodes: " + before + " -> " + after
                + "\u00A77 (" + scope.description() + ")\u00A7a.");
        } else {
            player.sendMessage(snapshot.bindings().equals(plan.bindings())
                ? "\u00A77No bindings needed repair." : "\u00A7aRepaired node bindings.");
        }
        if (!plan.orphaned().isEmpty()) {
            player.sendMessage("\u00A77Still without an accessible node: " + materialList(plan.orphaned())
                + ". Unlock more nodes or have the player use /nexus recover or Node Networking.");
        }
        refresh(player, holder);
    }

    private static String materialList(Set<String> names) {
        return names.stream().sorted().map(name -> {
            Material material = Material.matchMaterial(name);
            return material == null ? name : prettyName(material);
        }).collect(java.util.stream.Collectors.joining(", "));
    }

    private boolean isOfferAllowed(String worldGroup, UUID targetUuid, Material material, NexusTrackingManager.TrackingMode storageMode) {
        if (storageMode == NexusTrackingManager.TrackingMode.SERVER) return trackedMaterials.contains(material);
        return plugin.getNexusTrackingManager().hasPlayerBinding(worldGroup, targetUuid, material,
            getDesiredSlotCount(worldGroup, targetUuid));
    }

    private String prettyTrackingMode(NexusTrackingManager.TrackingMode mode) {
        return mode == NexusTrackingManager.TrackingMode.PLAYER ? "Player" : "Server";
    }

    private int getDesiredSlotCount(String worldGroup, UUID targetUuid) {
        return plugin.unlockedNodes(worldGroup, targetUuid);
    }

    private int getPlayerDisplaySlots(String group, UUID target) {
        // Let admins inspect old bindings above the playable capacity.
        int lastBound = plugin.getNexusTrackingManager().bindingSnapshot(group, target).bindings().keySet().stream()
            .mapToInt(Integer::intValue).filter(slot -> slot >= 0 && slot < NexusCapacity.TAG_LIMIT).max().orElse(-1);
        return Math.max(plugin.nodeCapacity().max(), lastBound + 1);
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

    private static String prettyName(Material material) {
        if (material == null) return "Unknown";
        String raw = material.name().toLowerCase(java.util.Locale.ROOT).replace('_', ' ');
        StringBuilder out = new StringBuilder(raw.length());
        boolean upperNext = true;
        for (int i = 0; i < raw.length(); i++) {
            char c = raw.charAt(i);
            if (c == ' ') {
                upperNext = true;
                out.append(c);
                continue;
            }
            out.append(upperNext ? Character.toUpperCase(c) : c);
            upperNext = false;
        }
        return out.toString();
    }

    private static Set<Material> loadTrackedMaterials(NexusPlugin plugin) {
        if (plugin == null) return java.util.Collections.emptySet();
        try {
            return new HashSet<>(plugin.getServerBinMaterials());
        } catch (Throwable ignored) {
            return java.util.Collections.emptySet();
        }
    }

    private static Map<Integer, Material> loadSlotMaterialMap(NexusPlugin plugin) {
        if (plugin == null) return java.util.Collections.emptyMap();
        try {
            return plugin.getServerBinMaterialMap();
        } catch (Throwable ignored) {
            return java.util.Collections.emptyMap();
        }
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
