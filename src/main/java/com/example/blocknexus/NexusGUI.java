package com.example.blocknexus;

import org.bukkit.Bukkit;
import org.bukkit.FluidCollisionMode;
import org.bukkit.GameMode;
import org.bukkit.Material;
import org.bukkit.NamespacedKey;
import org.bukkit.World;
import org.bukkit.attribute.Attribute;
import org.bukkit.entity.ExperienceOrb;
import org.bukkit.entity.Item;
import org.bukkit.entity.Player;
import org.bukkit.event.*;
import org.bukkit.event.block.Action;
import org.bukkit.event.entity.EntityDamageByEntityEvent;
import org.bukkit.event.inventory.ClickType;
import org.bukkit.event.inventory.InventoryCreativeEvent;
import org.bukkit.event.inventory.InventoryClickEvent;
import org.bukkit.event.inventory.InventoryCloseEvent;
import org.bukkit.event.inventory.InventoryDragEvent;
import org.bukkit.event.inventory.InventoryType;
import org.bukkit.event.player.PlayerAnimationEvent;
import org.bukkit.event.player.PlayerInteractEvent;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.event.player.PlayerRespawnEvent;
import org.bukkit.inventory.*;
import org.bukkit.inventory.meta.ItemMeta;
import org.bukkit.inventory.PlayerInventory;

import java.util.*;
import java.util.function.BooleanSupplier;
import java.util.function.IntUnaryOperator;

import static com.example.blocknexus.NexusMenuOperations.fits;
import static com.example.blocknexus.NexusMenuOperations.remainder;

public class NexusGUI implements Listener {
    private static final String GUI_TITLE = "Block Nexus";
    private static final String TRASH_FILTER_GUI_TITLE = "Block Nexus: Void Filter";
    private static final String PICKUP_FILTER_GUI_TITLE = "Void Filter";
    private static final NamespacedKey BACK_ARROW_MODEL = NexusPlugin.nexusKey("back_arrow");
    private static final int BOTTOM_ROW_SIZE = NexusNodeLayout.ROW_SIZE;
    private static final int BOTTOM_ROW_TRASH_FILTER_SLOT = 1;
    private static final int BOTTOM_ROW_UNBIND_SLOT = 2;
    private static final int BOTTOM_ROW_ENDER_CHEST_SLOT = 7;
    private static final int BOTTOM_ROW_NETWORK_SLOT = 8;
    private static final int BOTTOM_ROW_BOOK_SLOT = 4;
    private static final int BOTTOM_ROW_PREVIOUS_PAGE_SLOT = 5;
    private static final int BOTTOM_ROW_NEXT_PAGE_SLOT = 6;
    private static final int TRASH_FILTER_SIZE = 54;
    private static final int FILTER_PAGE_SIZE = TRASH_FILTER_SIZE - 9;
    private static final int FILTER_PREVIOUS = FILTER_PAGE_SIZE + BOTTOM_ROW_PREVIOUS_PAGE_SLOT;
    private static final int FILTER_NEXT = FILTER_PAGE_SIZE + BOTTOM_ROW_NEXT_PAGE_SLOT;
    private static final int TRASH_FILTER_BACK_SLOT = TRASH_FILTER_SIZE - 1;
    private static final String VOID_FILTER_SCOPE = "Applies in all world groups that allow the Void Filter.";
    private static final String VOID_FILTER_MATCH = "Matches by type only, even damaged or enchanted items.";
    private static final List<String> LOCKED_BIN_DORMANT_LINES = List.of(
        "\u00A78\u00A7oThe node lies dormant behind the seal.",
        "\u00A78\u00A7oThis node remains dormant.",
        "\u00A78\u00A7oThe seal keeps this node dormant.",
        "\u00A78\u00A7oA dormant node waits to be stirred.",
        "\u00A78\u00A7oThe node sleeps beneath the ward.",
        "\u00A78\u00A7oThe node remains dormant until the Nexus stirs."
    );
    private static final List<String> LOCKED_BIN_GENERIC_HINT_LINES = List.of(
        "\u00A77This space is still sealed.",
        "\u00A77The Nexus has not yet opened this node.",
        "\u00A77This node waits for the Nexus to deepen."
    );
    private final NexusInstructionsGUI instructionsGUI;

    private final NexusPlugin plugin;
    private final NexusModeManager modeManager;
    private final NexusMenuOperations operations;
    private final MenuTransferQueue transfers = new MenuTransferQueue();
    private org.bukkit.scheduler.BukkitTask transferTask;
    private final Set<UUID> suppressNextCloseSound;
    private final Set<UUID> recentPlacementExits = new HashSet<>();
    private final Set<UUID> pendingInteractionOpens = new HashSet<>();

    public NexusGUI(NexusPlugin plugin) {
        this.plugin = plugin;
        this.modeManager = plugin.getNexusModeManager();
        this.operations = new NexusMenuOperations(plugin);
        transfers.setBudgetMillis(plugin.menuTransferBudgetMillis());
        this.suppressNextCloseSound = Collections.newSetFromMap(new java.util.concurrent.ConcurrentHashMap<>());
        this.instructionsGUI = new NexusInstructionsGUI(plugin);
    }

    boolean hasNormalNexus(Player player) {
        if (player == null) return false;

        // Any nexus item in inventory counts.
        for (ItemStack invItem : player.getInventory().getContents()) {
            if (!NexusItem.isNexusItem(invItem)) continue;
            return true;
        }

        return false;
    }

    @EventHandler(ignoreCancelled = true)
    public void onUseNexus(PlayerInteractEvent event) {
        Player player = event.getPlayer();

        if (!player.isSneaking()) return;

        // Avoid firing twice (main hand + offhand).
        if (event.getHand() != EquipmentSlot.HAND) return;
        if (event.getAction() == org.bukkit.event.block.Action.LEFT_CLICK_AIR && plugin.isHoldingPlacementBlock(player)) return;

        // event.getItem() can be null for some actions; read from inventory directly.
        // Treat the nexus as "held" if it's in either hand.
        ItemStack main = player.getInventory().getItemInMainHand();
        ItemStack off = player.getInventory().getItemInOffHand();
        boolean holdingNexus = NexusItem.isNexusItem(main) || NexusItem.isNexusItem(off);
        if (!holdingNexus) return;

        String action = event.getAction().toString();

        // Sneak-left-click while holding: exit placement mode first; only open the GUI when already out of placement mode.
        if (action.contains("LEFT_CLICK")) {
            event.setCancelled(true);
            handleSneakLeftClickNexus(player);
        }
    }

    @EventHandler(ignoreCancelled = false, priority = EventPriority.HIGHEST)
    public void onUseHeldNexus(PlayerInteractEvent event) {
        EquipmentSlot hand = event.getHand();
        Action action = event.getAction();
        if (hand == null || (action != Action.RIGHT_CLICK_AIR && action != Action.RIGHT_CLICK_BLOCK)) return;
        Player player = event.getPlayer();
        PlayerInventory inventory = player.getInventory();
        ItemStack used = inventory.getItem(hand);
        ItemStack other = inventory.getItem(hand == EquipmentSlot.HAND ? EquipmentSlot.OFF_HAND : EquipmentSlot.HAND);
        boolean usingNexus = NexusItem.isNexusItem(used);
        // An empty-hand event can accompany use from the other hand. Protect legacy Nexus carriers too.
        if (!usingNexus && (!isEmpty(used) || !NexusItem.isNexusItem(other))) return;

        boolean itemUseAvailable = event.useItemInHand() == Event.Result.DEFAULT;
        event.setUseItemInHand(Event.Result.DENY);
        // RIGHT_CLICK_AIR starts with block use denied, since there is no clicked block.
        if (!usingNexus || !itemUseAvailable || !canOpenFromHand(player, hand)) return;
        boolean sneaking = player.isSneaking();
        if (action == Action.RIGHT_CLICK_BLOCK) {
            var clicked = event.getClickedBlock();
            if (clicked == null || event.useInteractedBlock() == Event.Result.DENY
                || (!sneaking && clicked.getType().isInteractable())) return;
        } else if (pointsAtInteraction(player, sneaking)) {
            return;
        }

        InventoryView source = player.getOpenInventory();
        if (source.getType() != InventoryType.CRAFTING && source.getType() != InventoryType.CREATIVE) return;
        int heldSlot = inventory.getHeldItemSlot();
        UUID id = player.getUniqueId();
        if (!pendingInteractionOpens.add(id)) return;
        if (sneaking && action == Action.RIGHT_CLICK_BLOCK) event.setUseInteractedBlock(Event.Result.DENY);
        // Let the interaction finish first so another handler can open its own screen.
        Bukkit.getScheduler().runTask(plugin, () -> {
            pendingInteractionOpens.remove(id);
            if (!player.isOnline() || player.isDead() || player.getOpenInventory() != source
                || player.getInventory().getHeldItemSlot() != heldSlot || !canOpenFromHand(player, hand)) return;
            if (!sneaking && action == Action.RIGHT_CLICK_BLOCK && event.useInteractedBlock() == Event.Result.DENY) return;
            openNexus(player);
        });
    }

    private boolean canOpenFromHand(Player player, EquipmentSlot hand) {
        if (player.getGameMode() == GameMode.SPECTATOR || plugin.isHoldingPlacementBlock(player)) return false;
        PlayerInventory inventory = player.getInventory();
        ItemStack other = inventory.getItem(hand == EquipmentSlot.HAND ? EquipmentSlot.OFF_HAND : EquipmentSlot.HAND);
        // Give the other hand first use, including items whose interaction is defined by another plugin.
        return NexusItem.isNexusItem(inventory.getItem(hand))
            && (isEmpty(other) || (hand == EquipmentSlot.HAND && NexusItem.isNexusItem(other)));
    }

    private static boolean isEmpty(ItemStack stack) {
        return stack == null || stack.getType().isAir();
    }

    private static boolean pointsAtInteraction(Player player, boolean sneaking) {
        var blockReach = player.getAttribute(Attribute.BLOCK_INTERACTION_RANGE);
        var entityReach = player.getAttribute(Attribute.ENTITY_INTERACTION_RANGE);
        double blockRange = blockReach == null ? 4.5 : blockReach.getValue();
        double entityRange = entityReach == null ? 3.0 : entityReach.getValue();
        var hit = player.rayTraceBlocks(Math.max(blockRange, entityRange), FluidCollisionMode.NEVER);
        var eye = player.getEyeLocation();
        if (hit != null && hit.getHitBlock() != null) {
            double distance = hit.getHitPosition().distance(eye.toVector());
            if (!sneaking && distance <= blockRange && hit.getHitBlock().getType().isInteractable()) return true;
            entityRange = Math.min(entityRange, distance);
        }
        return entityRange > 0 && player.getWorld().rayTraceEntities(eye, eye.getDirection(), entityRange,
            target -> target != player && target != player.getVehicle() && !target.isDead()
                && !(target instanceof Item) && !(target instanceof ExperienceOrb)) != null;
    }

    @EventHandler(priority = EventPriority.HIGHEST)
    public void onSneakLeftClickAirOpen(PlayerAnimationEvent event) {
        Player player = event.getPlayer();
        if (!player.isSneaking()) return;
        if (plugin.isHoldingPlacementBlock(player)) return;

        ItemStack main = player.getInventory().getItemInMainHand();
        ItemStack off = player.getInventory().getItemInOffHand();
        if (!NexusItem.isNexusItem(main) && !NexusItem.isNexusItem(off)) return;

        // If a block is being targeted, PlayerInteractEvent (LEFT_CLICK_BLOCK) will handle it.
        // This is the fallback for left-click air.
        if (player.getTargetBlockExact(5) != null) return;

        handleSneakLeftClickNexus(player);
    }

    @EventHandler(ignoreCancelled = true, priority = EventPriority.HIGHEST)
    public void onSneakLeftClickEntityOpen(EntityDamageByEntityEvent event) {
        if (!(event.getDamager() instanceof Player player)) return;
        if (!player.isSneaking()) return;

        ItemStack main = player.getInventory().getItemInMainHand();
        ItemStack off = player.getInventory().getItemInOffHand();
        if (!NexusItem.isNexusItem(main) && !NexusItem.isNexusItem(off)) return;

        event.setCancelled(true);
        handleSneakLeftClickNexus(player);
    }

    private void handleSneakLeftClickNexus(Player player) {
        if (player == null) return;

        UUID playerId = player.getUniqueId();
        if (recentPlacementExits.contains(playerId)) return;
        if (modeManager.isPlacementModeEnabled(playerId)) {
            exitPlacementFromSneakAttack(player);
            return;
        }

        openNexus(player);
        NexusSounds.playNexusOpen(player);
    }

    public void exitPlacementFromSneakAttack(Player player) {
        boolean bedrock = BedrockPlayerDetector.isBedrockPlayer(player);
        UUID playerId = player.getUniqueId();
        // One attack can report both an interaction and an arm swing.
        if (!recentPlacementExits.add(playerId)) return;
        Bukkit.getScheduler().runTaskLater(plugin, () -> recentPlacementExits.remove(playerId), 2L);
        plugin.disablePlacementMode(player);
        NexusSounds.playPlacementExit(player);
        player.sendMessage(bedrock ? "\u00A77The Nexus falls silent." : "Placement mode off.");
    }

    boolean recentlyExitedPlacement(Player player) {
        return recentPlacementExits.contains(player.getUniqueId());
    }

    static void closeAfterPlacementSelection(NexusPlugin plugin, Player player, InventoryView view) {
        plugin.getBedrockMenuTransitions().updateNextTick(player, view, () -> true, player::closeInventory);
    }

    private Runnable personalMenuReturn(Player player, InventoryView view) {
        InventoryHolder holder = view.getTopInventory().getHolder();
        NexusNodeLayout.Page page = personalLayout(holder);
        boolean withdrawing = holder instanceof BedrockNexusView bedrock && bedrock.isWithdrawing();
        BooleanSupplier allowed = accessForCurrentGroup(player);
        return () -> {
            if (player.isOnline() && allowed.getAsBoolean()) {
                player.openInventory(buildPersonalInventory(player, withdrawing, page.index(), page.bedrock()));
            }
        };
    }

    public void openTrashFilterPanel(Player player) {
        if (player == null) return;
        deliverTrashFilterReturns(player);
        if (!plugin.canUseVoidFilter(player)) return;
        InventoryView source = player.getOpenInventory();
        boolean withdrawing = source.getTopInventory().getHolder() instanceof BedrockNexusView nexus && nexus.isWithdrawing();
        int page = isPersonalNexus(source) ? personalLayout(source.getTopInventory().getHolder()).index() : 0;
        transitionNexusPanel(player, source, () -> openTrashFilter(player, withdrawing, page));
    }

    private void transitionNexusPanel(Player player, InventoryView source, Runnable open) {
        plugin.getBedrockMenuTransitions().navigate(player, source, accessForCurrentGroup(player), open);
    }

    @EventHandler(ignoreCancelled = true, priority = EventPriority.HIGHEST)
    public void onRightClickNexusInInventory(InventoryClickEvent event) {
        InventoryView view = event.getView();
        if (!isPlayerInventoryView(view)) return;

        if (!(event.getWhoClicked() instanceof Player player)) return;
        if (player.getOpenInventory() != view || !isPlayerInventoryClick(event)) return;
        if (!NexusMenuSession.isTap(event.getClick())) return;

        ItemStack clicked = event.getCurrentItem();
        if (!NexusItem.isNexusItem(clicked)) return;

        ItemStack cursor = event.getCursor();
        if (NexusPlacementListener.isPlacementPreview(cursor)) return;
        if (!isEmpty(cursor)) {
            event.setCancelled(true);
            if (hasNexusAccess(player)) handleInventoryNexusOffer(event, player, cursor);
            return;
        }

        if (event.getClick() != ClickType.RIGHT) return;

        event.setCancelled(true);
        BooleanSupplier allowed = accessForCurrentGroup(player);
        Runnable open = () -> {
            plugin.disablePlacementMode(player);
            openNexus(player);
            NexusSounds.playNexusOpen(player);
        };
        plugin.getBedrockMenuTransitions().navigate(player, view, allowed, open);
    }

    private void openNexus(Player player) {
        openPersonalNexus(player);
    }

    public void openPersonalNexus(Player player) {
        openPersonalNexus(player, false, 0);
    }

    private int unlockedNetworkSlots(Player player) {
        return plugin.unlockedNodes(player);
    }

    private NexusPlugin.AdminScope bindingScope(Player player) {
        return new NexusPlugin.AdminScope(plugin.getWorldGroupName(player.getUniqueId()),
            plugin.getNexusTrackingManager().getTrackingMode());
    }

    private Map<Integer, Material> fixedNodeMaterials(boolean playerSelect) {
        return playerSelect ? plugin.getPlayerFallbackNodeMaterials() : plugin.getPersonalServerBinMaterialMap();
    }

    List<Material> networkBinMaterials(Player player) {
        Set<Material> materials = new LinkedHashSet<>();
        UUID id = player.getUniqueId();
        if (plugin.getNexusTrackingManager().isPlayerSelectableTrackingEnabled()) {
            for (int slot = 0; slot < unlockedNetworkSlots(player); slot++) {
                Material material = plugin.getNexusTrackingManager().getSlotMaterial(id, slot, null);
                if (NexusPlacementListener.isPlacementMaterial(material)) materials.add(material);
            }
        } else {
            plugin.getPersonalServerBinMaterialMap().entrySet().stream().sorted(Map.Entry.comparingByKey()).map(Map.Entry::getValue)
                .filter(NexusPlacementListener::isPlacementMaterial).forEach(materials::add);
        }
        NetworkedBins bins = plugin.getStorageManager().networkedBins();
        bins.materials(id, bins.bin(id, Material.AIR)).stream().map(Material::matchMaterial)
            .filter(material -> material != null && !material.isLegacy() && material.isItem() && !material.isAir())
            .forEach(materials::add);
        return List.copyOf(materials);
    }

    boolean hasNetworkBin(Player player, Material material) {
        if (!hasNormalNexus(player)) return false;
        if (!plugin.getNexusTrackingManager().isPlayerSelectableTrackingEnabled()) return hasServerNode(material);
        var scope = bindingScope(player);
        return plugin.getNexusTrackingManager().hasVisibleBinding(scope, player.getUniqueId(),
            plugin.getStorageManager(), material);
    }

    boolean hasBoundNetworkNode(UUID player, NetworkedBins.Bin bin, Material material) {
        if (bin.mode() != plugin.getNexusTrackingManager().getTrackingMode()) return false;
        if (bin.mode() == NexusTrackingManager.TrackingMode.SERVER) return hasServerNode(material);
        return plugin.getNexusTrackingManager().hasVisibleBinding(new NexusPlugin.AdminScope(bin.worldGroup(), bin.mode()),
            player, plugin.getStorageManager(), material);
    }

    boolean hasServerNode(Material material) {
        return plugin.isPersonalServerBinMaterial(material);
    }

    void updateOpenNetworkedBin(Player player, Set<String> materials) {
        InventoryView view = player.getOpenInventory();
        if (materials.isEmpty() || !isPersonalNexus(view) || !canDispatchPersonal(player, view)) return;
        InventoryHolder holder = view.getTopInventory().getHolder();
        NexusNodeLayout.Page layout = personalLayout(holder);
        var page = personalPage(player, layout.index(), layout.bedrock());
        if (!page.layout().equals(layout) || page.dynamic() != isDynamicLayout(holder)) return;
        boolean withdrawing = holder instanceof BedrockNexusView bedrock && bedrock.isWithdrawing();
        renderPersonalNodes(player, personalCells(holder), page, withdrawing, materials);
    }

    void refreshOpenPersonalMenu(Player player, InventoryView source) {
        if (!isPersonalNexus(source) || !canDispatchPersonal(player, source)) return;
        showPersonalPageNow(player, source, personalLayout(source.getTopInventory().getHolder()).index(), null);
    }

    private void openPersonalNexus(Player player, boolean withdrawing, int page) {
        try {
            if (!player.hasPermission("blocknexus.use")) {
                player.sendMessage("\u00A75You cannot open the Nexus.");
                return;
            }
        } catch (Throwable ignored) {
            return;
        }
        if (!plugin.isWorldGroupUseAllowed(player)) {
            player.sendMessage("\u00A75The Nexus will not open in this world group.");
            return;
        }

        Inventory inventory = buildPersonalInventory(player, withdrawing, page, BedrockPlayerDetector.isBedrockPlayer(player));
        player.openInventory(inventory);
    }

    private boolean canUnbindNodes(Player player) {
        return plugin.getNexusTrackingManager().isPlayerSelectableTrackingEnabled() && hasNormalNexus(player);
    }

    private record PersonalPage(NexusNodeLayout.Page layout, boolean playerSelect, boolean dynamic,
                                Map<Integer, Material> fixedNodes) {}

    private record NodeDisplay(Material material, long count, boolean networked, int own, int overfullLimit,
                               boolean selected) {}

    private record LockedNode(boolean upgradeable, boolean recipeAvailable) {}

    private enum PersonalIcon { UNBOUND, PREVIOUS, NEXT, FILTER, UNBIND, PLACEMENT, WITHDRAWAL, NETWORK, INSTRUCTIONS }

    private PersonalPage personalPage(Player player, int requestedPage, boolean bedrock) {
        boolean playerSelect = plugin.getNexusTrackingManager().isPlayerSelectableTrackingEnabled();
        boolean dynamic = playerSelect && hasNormalNexus(player);
        Map<Integer, Material> fixed = dynamic ? Map.of() : fixedNodeMaterials(playerSelect);
        var slots = dynamic ? NexusNodeLayout.unlockedSlots(unlockedNetworkSlots(player)) : fixed.keySet();
        return new PersonalPage(NexusNodeLayout.page(slots, requestedPage, bedrock), playerSelect, dynamic, fixed);
    }

    private Inventory buildPersonalInventory(Player player, boolean withdrawing, int requestedPage, boolean bedrock) {
        return openablePersonalInventory(player, withdrawing, personalPage(player, requestedPage, bedrock));
    }

    private Inventory openablePersonalInventory(Player player, boolean withdrawing, PersonalPage page) {
        NexusMenuSession session = NexusMenuSession.open(plugin, player);
        var layout = page.layout();
        InventoryHolder holder = layout.bedrock()
            ? new BedrockNexusView(GUI_TITLE, session, layout, page.dynamic(), withdrawing)
            : new JavaNexusView(session, layout, page.dynamic());
        renderPersonalPage(player, personalCells(holder), page, withdrawing);
        return holder.getInventory();
    }

    private static MenuCells personalCells(InventoryHolder holder) {
        return holder instanceof BedrockNexusView bedrock ? bedrock.cells() : ((JavaNexusView) holder).cells;
    }

    private void renderPersonalPage(Player player, MenuCells cells, PersonalPage page, boolean withdrawing) {
        renderPersonalNodes(player, cells, page, withdrawing, null);
        renderPersonalFooter(player, cells, page, withdrawing);
    }

    private void renderPersonalNodes(Player player, MenuCells cells, PersonalPage page, boolean withdrawing,
                                     Set<String> dirty) {
        var layout = page.layout();
        var scope = bindingScope(player);
        var tracking = plugin.getNexusTrackingManager();
        StorageManager storage = plugin.getStorageManager();
        NetworkedBins bins = storage.networkedBins();
        UUID viewer = player.getUniqueId();
        Material selected = modeManager.getPlacementMaterial(viewer);
        int limit = plugin.getNexusItemMax();
        boolean bedrock = layout.bedrock();
        for (int cell = 0; cell < layout.slots().size(); cell++) {
            int slot = layout.slotAt(cell);
            Material fallback = page.dynamic() ? Material.AIR : page.fixedNodes().get(slot);
            Material material = page.playerSelect()
                ? tracking.getSlotMaterial(scope.worldGroup(), viewer, slot, fallback) : fallback;
            if (dirty != null && (material == null || !dirty.contains(material.name()))
                && (!(cells.model(cell) instanceof NodeDisplay previous) || !dirty.contains(previous.material().name()))) {
                continue;
            }
            if (material == null || material.isAir()) {
                if (withdrawing) cells.clear(cell);
                else cells.render(cell, PersonalIcon.UNBOUND, () -> unboundIcon(bedrock));
                continue;
            }
            if (!material.isItem()) {
                cells.clear(cell);
                continue;
            }
            var bin = new NetworkedBins.Bin(scope.worldGroup(), scope.mode(), material.name());
            long count = bins.total(viewer, bin);
            if (withdrawing && count <= 0) {
                cells.clear(cell);
                continue;
            }
            boolean connected = bins.linked(viewer, bin);
            int own = connected || limit > 0 ? bins.own(viewer, bin) : 0;
            int overfullLimit = limit > 0 && own > limit ? limit : 0;
            var display = new NodeDisplay(material, count, connected, connected ? own : 0, overfullLimit, selected == material);
            cells.render(cell, display, () -> nodeIcon(display, page.playerSelect(), bedrock));
        }

        if (dirty != null) return;
        boolean showLocked = page.playerSelect() && !withdrawing;
        var locked = new LockedNode(page.dynamic(), page.dynamic() && Bukkit.getRecipe(NexusPlugin.UPGRADE_CRAFT_RECIPE_KEY) != null);
        for (int cell = layout.slots().size(); cell < layout.footerStart(); cell++) {
            if (showLocked && cell < layout.nodeRowsSize()) {
                int seed = System.identityHashCode(cells) + cell;
                cells.render(cell, locked, () -> sealedSlotItem(locked, bedrock, seed));
            } else {
                cells.clear(cell);
            }
        }
    }

    private void renderPersonalFooter(Player player, MenuCells cells, PersonalPage page, boolean withdrawing) {
        var layout = page.layout();
        boolean bedrock = layout.bedrock();
        int footer = layout.footerStart();
        cells.render(footer + BOTTOM_ROW_PREVIOUS_PAGE_SLOT,
            layout.hasPage(layout.index() - 1) ? PersonalIcon.PREVIOUS : null, () -> menuItem(Material.ARROW, "Previous page"));
        cells.render(footer + BOTTOM_ROW_NEXT_PAGE_SLOT,
            layout.hasPage(layout.index() + 1) ? PersonalIcon.NEXT : null, () -> menuItem(Material.ARROW, "Next page"));
        cells.render(footer + BOTTOM_ROW_TRASH_FILTER_SLOT, plugin.canUseVoidFilter(player) ? PersonalIcon.FILTER : null,
            () -> buildTrashFilterButton(bedrock));
        cells.render(footer + BOTTOM_ROW_UNBIND_SLOT, page.dynamic() ? PersonalIcon.UNBIND : null,
            () -> menuItem(Material.SHEARS, "Unbind Node", "Unbind a block from an empty, private node."));
        if (bedrock) {
            cells.render(footer + BedrockNexusView.MODE_FOOTER_SLOT, withdrawing ? PersonalIcon.PLACEMENT : PersonalIcon.WITHDRAWAL,
                () -> BedrockNexusView.modeButton(withdrawing));
        }
        ItemStack enderChest = plugin.getNexusEnderChest().menuButton(player);
        cells.render(footer + BOTTOM_ROW_ENDER_CHEST_SLOT, enderChest, () -> enderChest);
        cells.render(footer + BOTTOM_ROW_NETWORK_SLOT, PersonalIcon.NETWORK, NetworkedBinsGUI::button);
        cells.render(footer + BOTTOM_ROW_BOOK_SLOT, PersonalIcon.INSTRUCTIONS, () -> instructionsGUI.menuBook(bedrock));
    }

    private static ItemStack unboundIcon(boolean bedrock) {
        ItemStack icon = new ItemStack(Material.LIGHT_GRAY_STAINED_GLASS_PANE, 1);
        ItemMeta meta = icon.getItemMeta();
        if (meta != null) {
            meta.setDisplayName(bedrock ? "\u00A7r\u00A77Unbound Node" : "Unbound Node");
            meta.setLore(List.of("Offer a block here to bind this node."));
            meta.setEnchantmentGlintOverride(true);
            if (bedrock) BedrockNexusAppearance.MenuPane.UNBOUND.apply(meta);
            icon.setItemMeta(meta);
        }
        return icon;
    }

    private static ItemStack nodeIcon(NodeDisplay display, boolean playerSelect, boolean bedrock) {
        Material material = display.material();
        ItemStack icon = new ItemStack(material, 1);
        ItemMeta meta = icon.getItemMeta();
        if (meta != null) {
            meta.setDisplayName((bedrock ? "\u00A7r\u00A7d" : "") + prettyName(material));
            List<String> lore = new ArrayList<>();
            lore.add(display.networked() ? "Network balance: " + display.count()
                : (bedrock ? "\u00A77Stored: \u00A7b" : "Stored: ") + display.count());
            if (display.networked()) {
                lore.add("Networked Node");
                lore.add("Your node balance: " + display.own());
            }
            if (display.overfullLimit() > 0) {
                lore.add(bedrock ? "\u00A75\u00A7oThis Node is overfull." : "This node is over capacity.");
                lore.add((bedrock ? "\u00A78Limit: " : "Limit: ") + display.overfullLimit() + " blocks");
            }
            if (playerSelect && !display.networked()) {
                lore.add(bedrock ? "\u00A78Use Unbind Node for empty nodes." : "Right-click an empty node to unbind it.");
            }
            if (display.selected()) lore.add(bedrock ? "\u00A7a\u00A7lAttuned" : "Selected for placement");
            meta.setLore(lore);
            icon.setItemMeta(meta);
        }
        return icon;
    }

    private static final class JavaNexusView implements InventoryHolder {
        private final NexusMenuSession session;
        private final Inventory inventory;
        private final MenuCells cells;

        private final NexusNodeLayout.Page layout;
        private final boolean dynamic;

        private JavaNexusView(NexusMenuSession session, NexusNodeLayout.Page layout, boolean dynamic) {
            this.session = session;
            this.layout = layout;
            this.dynamic = dynamic;
            inventory = Bukkit.createInventory(this, layout.inventorySize(), GUI_TITLE);
            cells = new MenuCells(inventory);
        }

        @Override
        public Inventory getInventory() {
            return inventory;
        }
    }

    private static final class UnbindNodesView implements InventoryHolder {
        private final NexusMenuSession session;
        private final Inventory inventory;
        private final boolean withdrawing;

        private final NexusNodeLayout.Page layout;
        private final int personalPage;

        private UnbindNodesView(NexusMenuSession session, NexusNodeLayout.Page layout, boolean withdrawing, int personalPage) {
            this.session = session;
            this.layout = layout;
            this.withdrawing = withdrawing;
            this.personalPage = personalPage;
            inventory = Bukkit.createInventory(this, layout.inventorySize(), "Unbind Node");
        }

        @Override
        public Inventory getInventory() {
            return inventory;
        }
    }

    private void openUnbindNodes(Player player, boolean withdrawing, NexusNodeLayout.Page sourcePage) {
        if (!canUnbindNodes(player)) return;
        UUID playerId = player.getUniqueId();
        var tracking = plugin.getNexusTrackingManager();
        var scope = bindingScope(player);
        Map<Integer, Material> bindings = new LinkedHashMap<>();
        int unlocked = unlockedNetworkSlots(player);
        for (int slot = 0; slot < unlocked; slot++) {
            Material material = tracking.getSlotMaterial(scope.worldGroup(), playerId, slot, null);
            if (material != null && !material.isAir() && material.isItem()) bindings.put(slot, material);
        }
        var layout = NexusNodeLayout.page(bindings.keySet(), 0, sourcePage.bedrock());
        Inventory inventory = new UnbindNodesView(NexusMenuSession.open(plugin, player), layout, withdrawing,
            sourcePage.index()).getInventory();
        for (int cell = 0; cell < layout.slots().size(); cell++) {
            int slot = layout.slotAt(cell);
            Material material = bindings.get(slot);
            var check = tracking.validateBinding(plugin.getStorageManager(), scope, playerId, slot, null, false);
            String hint = check.allowed() ? "Select to unbind this node." : check.problem();
            inventory.setItem(cell, menuItem(material, prettyName(material), hint));
        }
        inventory.setItem(layout.inventorySize() - 1, backButton("Back to Nexus"));
        player.openInventory(inventory);
    }

    static ItemStack backButton(String name) {
        ItemStack icon = new ItemStack(Material.ARROW);
        ItemMeta meta = icon.getItemMeta();
        meta.setDisplayName(name);
        meta.setItemModel(BACK_ARROW_MODEL);
        icon.setItemMeta(meta);
        return icon;
    }

    private static ItemStack menuItem(Material material, String name, String... lore) {
        ItemStack icon = new ItemStack(material);
        ItemMeta meta = icon.getItemMeta();
        meta.setDisplayName(name);
        if (lore.length > 0) meta.setLore(List.of(lore));
        icon.setItemMeta(meta);
        return icon;
    }

    private void handleUnbindNodesClick(InventoryClickEvent event, Player player, UnbindNodesView menu) {
        InventoryView view = event.getView();
        int cell = event.getRawSlot();
        if (!BedrockNexusView.hasEmptyCursor(event)) return;

        if (cell == menu.inventory.getSize() - 1) {
            transitionNexusPanel(player, view, () -> openPersonalNexus(player, menu.withdrawing, menu.personalPage));
            return;
        }
        int slot = menu.layout.slotAt(cell);
        if (!canUnbindNodes(player) || slot < 0 || slot >= unlockedNetworkSlots(player)) return;
        UUID playerId = player.getUniqueId();
        Material material = plugin.getNexusTrackingManager().getSlotMaterial(playerId, slot, null);
        ItemStack icon = event.getCurrentItem();
        if (material == null || icon == null || icon.getType() != material) return;
        if (unbindNode(player, slot, material)) menu.inventory.clear(cell);
    }

    private boolean unbindNode(Player player, int slot, Material material) {
        UUID playerId = player.getUniqueId();
        plugin.settleBinUse(player, material);
        if (!editBinding(player, slot, null)) return false;
        if (modeManager.getPlacementMaterial(playerId) == material
            && !plugin.getNexusTrackingManager().hasVisibleBinding(bindingScope(player), playerId,
                plugin.getStorageManager(), material)) {
            plugin.disablePlacementMode(player);
        }
        NexusSounds.playNexusRelease(player);
        player.sendMessage("\u00A77Unbound " + prettyName(material) + " from its node.");
        return true;
    }

    private boolean validateNewBinding(Player player, int slot, Material material) {
        var check = operations.checkBinding(bindingScope(player), player.getUniqueId(), slot, material, false);
        return reportBindingProblem(player, check);
    }

    static boolean reportBindingProblem(Player player, NexusTrackingManager.BindingCheck check) {
        if (check.allowed()) return true;
        player.sendMessage("\u00A75" + check.problem());
        return false;
    }

    private boolean editBinding(Player player, int slot, Material material) {
        if (!validateNewBinding(player, slot, material)) return false;
        var result = operations.recordBinding(bindingScope(player), player.getUniqueId(), slot, material, null);
        return !showTransferUnavailable(player, result) && result.status() != DurableTransfers.Status.UNCHANGED;
    }

    private static final class VoidFilterView implements InventoryHolder {
        private final NexusMenuSession session;
        private final Inventory inventory;
        private final boolean withdrawing;

        private final int personalPage;

        private int filterPage;
        private int pageCount;

        private VoidFilterView(NexusMenuSession session, boolean bedrock, boolean withdrawing, int personalPage) {
            this.session = session;
            this.withdrawing = withdrawing;
            this.personalPage = personalPage;
            inventory = Bukkit.createInventory(this, TRASH_FILTER_SIZE, bedrock ? TRASH_FILTER_GUI_TITLE : PICKUP_FILTER_GUI_TITLE);
        }

        @Override
        public Inventory getInventory() {
            return inventory;
        }
    }

    private void openTrashFilter(Player player, boolean withdrawing, int page) {
        if (!plugin.canUseVoidFilter(player)) return;
        boolean bedrock = BedrockPlayerDetector.isBedrockPlayer(player);
        var filter = new VoidFilterView(NexusMenuSession.open(plugin, player), bedrock, withdrawing, page);
        Inventory inv = filter.getInventory();
        renderFilterPage(player.getUniqueId(), filter, 0);
        ItemStack back = backButton("Back to Nexus");
        ItemMeta meta = back.getItemMeta();
        meta.setLore(List.of(VOID_FILTER_SCOPE, VOID_FILTER_MATCH));
        back.setItemMeta(meta);
        inv.setItem(TRASH_FILTER_BACK_SLOT, back);
        player.openInventory(inv);
        player.sendMessage("\u00A77Void Filter destroys matching pickups while you carry a Nexus. " + VOID_FILTER_SCOPE);
        player.sendMessage("\u00A77" + VOID_FILTER_MATCH);
        NexusSounds.playNexusOpen(player);
    }

    private void refreshNexus(Player player, InventoryView view) {
        plugin.queuePersonalMenuRefresh(player.getUniqueId(), view);
    }

    private void showPersonalPage(Player player, InventoryView view, int page, Boolean targetMode) {
        plugin.getBedrockMenuTransitions().updateNextTick(player, view, () -> canDispatchPersonal(player, view),
            () -> showPersonalPageNow(player, view, page, targetMode));
    }

    private void showPersonalPageNow(Player player, InventoryView view, int requestedPage, Boolean targetMode) {
        Inventory current = view.getTopInventory();
        InventoryHolder holder = current.getHolder();
        var bedrock = holder instanceof BedrockNexusView menu ? menu : null;
        boolean withdrawing = bedrock != null && (targetMode == null ? bedrock.isWithdrawing() : targetMode);
        var page = personalPage(player, requestedPage, bedrock != null);
        boolean sameLayout = personalLayout(holder).equals(page.layout());
        if (isDynamicLayout(holder) == page.dynamic()
            && (sameLayout || bedrock != null && current.getSize() == page.layout().inventorySize())) {
            if (bedrock != null) bedrock.show(page.layout(), withdrawing);
            renderPersonalPage(player, personalCells(holder), page, withdrawing);
            return;
        }

        if (bedrock != null && plugin.getBedrockMenuTransitions().schedule(player, view, accessForCurrentGroup(player),
            () -> player.openInventory(buildPersonalInventory(player, withdrawing, requestedPage, true)))) return;
        if (bedrock == null) suppressNextCloseSound.add(player.getUniqueId());
        player.openInventory(openablePersonalInventory(player, withdrawing, page));
    }

    private void handleInventoryNexusOffer(InventoryClickEvent event, Player player, ItemStack cursor) {
        if (!plugin.canOfferToNexus(player, cursor)) return;
        Material material = cursor.getType();

        UUID uuid = player.getUniqueId();
        boolean playerSelect = plugin.getNexusTrackingManager() != null
            && plugin.getNexusTrackingManager().isPlayerSelectableTrackingEnabled();
        boolean useDynamicSlots = playerSelect && hasNormalNexus(player);
        boolean bound = useDynamicSlots
            ? plugin.getNexusTrackingManager().hasVisibleBinding(bindingScope(player), uuid, plugin.getStorageManager(), material)
            : fixedNodeMaterials(playerSelect).containsValue(material);
        if (!bound) {
            player.sendMessage("\u00A75No node in the Nexus remembers " + prettyName(material) + ".");
            return;
        }

        int cursorAmount = cursor.getAmount();
        int offerAmount = event.getClick().isRightClick() ? 1 : cursorAmount;
        var transfer = offerCursor(event, player, cursor, offerAmount, -1);
        if (transfer.unavailableNow()) return;
        if (transfer.accepted() == 0) {
            player.sendMessage("\u00A77That node is full.");
            return;
        }

        NexusSounds.playNexusOffer(player);

        if (transfer.accepted() < offerAmount) {
            player.sendMessage("\u00A77That node is full.");
        }

    }

    private static ItemStack sealedSlotItem(LockedNode locked, boolean bedrock, int seed) {
        ItemStack icon = new ItemStack(Material.ENDER_PEARL, 1);
        ItemMeta meta = icon.getItemMeta();
        if (meta != null) {
            if (!bedrock) {
                meta.setDisplayName("Locked Node");
                meta.setLore(List.of(locked.upgradeable() ? "Unlock more nodes to use this slot." : "This slot has no configured node."));
            } else {
                meta.setDisplayName("\u00A7r\u00A75Locked Node");
                String dormant = LOCKED_BIN_DORMANT_LINES.get(Math.floorMod(seed, LOCKED_BIN_DORMANT_LINES.size()));
                String hint = locked.recipeAvailable() ? "\u00A77Craft a Nexus upgrade to unlock more nodes."
                    : LOCKED_BIN_GENERIC_HINT_LINES.get(Math.floorMod(seed, LOCKED_BIN_GENERIC_HINT_LINES.size()));
                meta.setLore(List.of(dormant, hint));
            }
            icon.setItemMeta(meta);
        }
        NexusItem.setGlint(icon, true);
        return icon;
    }

    private static boolean isPersonalNexus(InventoryView view) {
        InventoryHolder holder = view.getTopInventory().getHolder();
        return holder instanceof JavaNexusView || holder instanceof BedrockNexusView;
    }

    private static NexusNodeLayout.Page personalLayout(InventoryHolder holder) {
        return holder instanceof BedrockNexusView bedrock ? bedrock.layout() : ((JavaNexusView) holder).layout;
    }

    private static boolean isDynamicLayout(InventoryHolder holder) {
        return holder instanceof BedrockNexusView bedrock ? bedrock.isDynamic() : ((JavaNexusView) holder).dynamic;
    }

    private boolean hasNexusAccess(Player player) {
        return player.hasPermission("blocknexus.use") && plugin.isWorldGroupUseAllowed(player);
    }

    private BooleanSupplier accessForCurrentGroup(Player player) {
        NexusMenuSession session = NexusMenuSession.open(plugin, player);
        return () -> session.revision() == plugin.menuRevision() && hasNexusAccess(player)
            && session.worldGroup().equals(plugin.getWorldGroupName(player))
            && session.trackingMode() == NexusTrackingManager.resolveTrackingMode(plugin);
    }

    static boolean hasNodeLayout(InventoryView view) {
        return isPersonalNexus(view) || view.getTopInventory().getHolder() instanceof UnbindNodesView;
    }

    private static NexusMenuSession sessionFor(InventoryHolder holder) {
        return switch (holder) {
            case JavaNexusView menu -> menu.session;
            case BedrockNexusView menu -> menu.session();
            case VoidFilterView menu -> menu.session;
            case UnbindNodesView menu -> menu.session;
            case null, default -> null;
        };
    }

    private boolean canDispatchPersonal(Player player, InventoryView view) {
        InventoryHolder holder = view.getTopInventory().getHolder();
        NexusMenuSession session = sessionFor(holder);
        return session != null && session.isCurrent(plugin, player, view, holder.getInventory())
            && (holder instanceof VoidFilterView || session.revision() == plugin.menuRevision())
            && session.trackingMode() == NexusTrackingManager.resolveTrackingMode(plugin) && hasNexusAccess(player);
    }

    private static boolean isPlayerInventoryClick(InventoryClickEvent event) {
        return event.getClickedInventory() == event.getView().getBottomInventory()
            && event.getClickedInventory() instanceof PlayerInventory;
    }

    private static boolean isPlayerInventoryView(InventoryView view) {
        return view.getType() == InventoryType.CRAFTING || view.getType() == InventoryType.CREATIVE;
    }

    @EventHandler(priority = EventPriority.HIGHEST)
    public void onInventoryClick(InventoryClickEvent event) {
        InventoryView view = event.getView();
        InventoryHolder holder = view.getTopInventory().getHolder();
        if (event instanceof InventoryCreativeEvent creative) {
            rejectCreativeReplacement(creative, view, holder);
            return;
        }
        if (sessionFor(holder) == null) return;

        int rawSlot = event.getRawSlot();
        boolean clickedTop = NexusMenuSession.isTopSlot(view, rawSlot);
        boolean wasCancelled = event.isCancelled();
        if (NexusMenuSession.protectsDisplay(event)) event.setCancelled(true);

        if (!(event.getWhoClicked() instanceof Player player)) return;
        ClickType click = event.getClick();
        if (click == ClickType.CREATIVE
            || click == ClickType.MIDDLE && (event.isCancelled() || !isEmpty(view.getCursor()))) {
            rejectAndResync(event, player, view);
            return;
        }
        if (wasCancelled
            || NexusPlacementListener.isPlacementPreview(event.getCurrentItem())
            || NexusPlacementListener.isPlacementPreview(event.getCursor())) return;

        boolean tap = NexusMenuSession.isTap(click);
        if (holder instanceof UnbindNodesView || holder instanceof VoidFilterView) {
            if (!clickedTop || !tap || !canDispatchPersonal(player, view)) return;
            if (holder instanceof UnbindNodesView menu) handleUnbindNodesClick(event, player, menu);
            if (holder instanceof VoidFilterView menu) handleTrashFilterInventoryClick(event, player, menu);
            return;
        }

        var layout = personalLayout(holder);
        var bedrock = holder instanceof BedrockNexusView menu ? menu : null;
        boolean withdrawing = bedrock != null && bedrock.isWithdrawing();
        boolean emptyCursor = BedrockNexusView.hasEmptyCursor(event);
        boolean itemOffer = player.getOpenInventory() == view && tap && isPlayerInventoryClick(event)
            && NexusItem.isNexusItem(event.getCurrentItem()) && !emptyCursor;
        if (itemOffer) event.setCancelled(true);
        if (!canDispatchPersonal(player, view)) return;

        if (!clickedTop) {
            if (withdrawing || !isPlayerInventoryClick(event)) return;
            switch (click) {
                case LEFT, RIGHT -> {
                    if (itemOffer) handleInventoryNexusOffer(event, player, event.getCursor());
                }
                case SHIFT_LEFT -> offerInventory(event, player, InventoryOffer.STACK);
                case SHIFT_RIGHT -> offerInventory(event, player, InventoryOffer.MATCHING);
                default -> { }
            }
            return;
        }

        int slot = layout.slotAt(rawSlot);
        boolean bulkWithdrawal = bedrock == null && click == ClickType.SHIFT_RIGHT && emptyCursor && slot >= 0;
        if ((!tap && !bulkWithdrawal) || (withdrawing && !emptyCursor)) return;
        if (slot >= 0 && emptyCursor && (bedrock == null ? click == ClickType.RIGHT || bulkWithdrawal : withdrawing)
            && alreadyWaiting(player)) return;

        boolean playerSelect = plugin.getNexusTrackingManager().isPlayerSelectableTrackingEnabled();
        boolean hasNexus = (playerSelect || !emptyCursor) && hasNormalNexus(player);
        boolean dynamic = playerSelect && hasNexus;
        if (dynamic != isDynamicLayout(holder)) {
            refreshNexus(player, view);
            return;
        }

        if (rawSlot >= layout.footerStart()) {
            FooterAction action = footerAction(rawSlot - layout.footerStart());
            if (action != null && (emptyCursor || action == FooterAction.ENDER_CHEST)) {
                dispatchFooter(action, event, player, layout, bedrock, dynamic);
            }
            return;
        }
        if (slot < 0 || (dynamic && slot >= unlockedNetworkSlots(player))) return;

        Material fixed = dynamic ? Material.AIR : fixedNodeMaterials(playerSelect).get(slot);
        Material material = playerSelect
            ? plugin.getNexusTrackingManager().getSlotMaterial(player.getUniqueId(), slot, fixed) : fixed;
        if (material != null && !material.isAir() && !material.isItem()) return;
        NodeAction action = nodeAction(event, bedrock, material, emptyCursor);
        if (action != null) dispatchNode(action, event, player, slot, material, playerSelect, hasNexus);
    }

    private enum InventoryOffer { STACK, MATCHING }

    private enum NodeAction { OFFER, PLACE, BEDROCK_PLACE, WITHDRAW, WITHDRAW_ALL, BEDROCK_WITHDRAW }

    private enum FooterAction { PREVIOUS_PAGE, NEXT_PAGE, FILTER, UNBIND, SWITCH_MODE, ENDER_CHEST, NETWORK, INSTRUCTIONS }

    private static FooterAction footerAction(int control) {
        return switch (control) {
            case BOTTOM_ROW_PREVIOUS_PAGE_SLOT -> FooterAction.PREVIOUS_PAGE;
            case BOTTOM_ROW_NEXT_PAGE_SLOT -> FooterAction.NEXT_PAGE;
            case BOTTOM_ROW_TRASH_FILTER_SLOT -> FooterAction.FILTER;
            case BOTTOM_ROW_UNBIND_SLOT -> FooterAction.UNBIND;
            case BedrockNexusView.MODE_FOOTER_SLOT -> FooterAction.SWITCH_MODE;
            case BOTTOM_ROW_ENDER_CHEST_SLOT -> FooterAction.ENDER_CHEST;
            case BOTTOM_ROW_NETWORK_SLOT -> FooterAction.NETWORK;
            case BOTTOM_ROW_BOOK_SLOT -> FooterAction.INSTRUCTIONS;
            default -> null;
        };
    }

    private void dispatchFooter(FooterAction action, InventoryClickEvent event, Player player,
                                NexusNodeLayout.Page layout, BedrockNexusView bedrock, boolean dynamic) {
        InventoryView view = event.getView();
        switch (action) {
            case PREVIOUS_PAGE, NEXT_PAGE -> {
                int page = layout.index() + (action == FooterAction.PREVIOUS_PAGE ? -1 : 1);
                if (layout.hasPage(page)) showPersonalPage(player, view, page, null);
            }
            case FILTER -> openTrashFilterPanel(player);
            case UNBIND -> {
                if (dynamic) {
                    boolean withdrawing = bedrock != null && bedrock.isWithdrawing();
                    transitionNexusPanel(player, view, () -> openUnbindNodes(player, withdrawing, layout));
                }
            }
            case SWITCH_MODE -> {
                if (bedrock != null) {
                    showPersonalPage(player, view, layout.index(), !bedrock.isWithdrawing());
                }
            }
            case ENDER_CHEST -> {
                ItemStack icon = event.getCurrentItem();
                NexusEnderChest enderChest = plugin.getNexusEnderChest();
                if (icon != null && icon.getType() == Material.ENDER_CHEST && enderChest.canAccess(player)) {
                    World clickedWorld = player.getWorld();
                    BooleanSupplier allowed = accessForCurrentGroup(player);
                    plugin.getBedrockMenuTransitions().navigate(player, view,
                        () -> player.getWorld().equals(clickedWorld) && allowed.getAsBoolean() && enderChest.canAccess(player),
                        () -> enderChest.open(player));
                }
            }
            case NETWORK -> plugin.getNetworkedBinsGUI().openFrom(player, view, personalMenuReturn(player, view));
            case INSTRUCTIONS -> {
                if (bedrock != null) {
                    instructionsGUI.openBedrock(player, view, accessForCurrentGroup(player), personalMenuReturn(player, view));
                }
            }
        }
    }

    private static NodeAction nodeAction(InventoryClickEvent event, BedrockNexusView bedrock, Material material,
                                         boolean emptyCursor) {
        if (!emptyCursor) return NodeAction.OFFER;
        if (bedrock != null) {
            if (!BedrockNexusView.matchesBlock(event, material)) return null;
            return bedrock.isWithdrawing() ? NodeAction.BEDROCK_WITHDRAW : NodeAction.BEDROCK_PLACE;
        }
        return switch (event.getClick()) {
            case LEFT -> NodeAction.PLACE;
            case RIGHT -> NodeAction.WITHDRAW;
            case SHIFT_RIGHT -> NodeAction.WITHDRAW_ALL;
            default -> null;
        };
    }

    private void dispatchNode(NodeAction action, InventoryClickEvent event, Player player, int slot, Material material,
                              boolean playerSelect, boolean hasNexus) {
        InventoryView view = event.getView();
        UUID id = player.getUniqueId();
        switch (action) {
            case OFFER -> offerNode(event, player, slot, material, playerSelect, hasNexus);
            case PLACE, BEDROCK_PLACE -> {
                boolean java = action == NodeAction.PLACE;
                if (selectPlacement(player, id, material, java)) {
                    if (!java || modeManager.isPlacementModeEnabled(id)) closeAfterPlacementSelection(plugin, player, view);
                    else refreshNexus(player, view);
                }
            }
            case WITHDRAW, WITHDRAW_ALL, BEDROCK_WITHDRAW -> {
                if (material == null || material.isAir()) return;
                if (!deferTransfer(player, view, material,
                    () -> withdrawNode(action, player, slot, material, playerSelect, true))) {
                    withdrawNode(action, player, slot, material, playerSelect, false);
                }
            }
        }
    }

    private void offerNode(InventoryClickEvent event, Player player, int slot, Material material, boolean playerSelect,
                           boolean hasNexus) {
        ItemStack cursor = event.getCursor();
        boolean empty = material == null || material.isAir();
        boolean bind = empty && playerSelect;
        if (!hasNexus) {
            player.sendMessage(bind ? "\u00A75You need the Nexus to bind blocks to nodes."
                : "\u00A75You need the Nexus to deposit blocks.");
            return;
        }
        if (empty && !bind || !plugin.canOfferToNexus(player, cursor)) return;
        if (bind) {
            if (!validateNewBinding(player, slot, cursor.getType())) return;
        } else if (cursor.getType() != material) {
            player.sendMessage("\u00A75That node is bound to " + prettyName(material) + ".");
            return;
        }

        int amount = event.getClick() == ClickType.RIGHT ? 1 : cursor.getAmount();
        var transfer = offerCursor(event, player, cursor, amount, bind ? slot : -1);
        if (transfer.unavailableNow()) return;
        if (bind) NexusSounds.playNexusBind(player);
        else if (transfer.accepted() > 0) NexusSounds.playNexusOffer(player);
        if (transfer.accepted() < amount) player.sendMessage("\u00A77That node is full.");
    }

    private void withdrawNode(NodeAction action, Player player, int slot, Material material,
                              boolean playerSelect, boolean deferred) {
        if (material == null || material.isAir()) return;
        var size = action == NodeAction.WITHDRAW_ALL
            ? NexusMenuOperations.WithdrawalSize.ALL : NexusMenuOperations.WithdrawalSize.STACK;
        switch (operations.withdrawPersonalNode(player, material, size)) {
            case NexusMenuOperations.EmptyNode(boolean clearable) -> {
                if (action == NodeAction.BEDROCK_WITHDRAW) {
                    plugin.updateNetworkedBinDisplays(List.of(player.getUniqueId()), material.name());
                } else if (!deferred && action == NodeAction.WITHDRAW && playerSelect && clearable) {
                    unbindNode(player, slot, material);
                } else {
                    player.sendMessage("\u00A75The Nexus answers with silence.");
                }
            }
            case NexusMenuOperations.InventoryFull ignored -> showInventoryFull(player);
            case NexusMenuOperations.Withdrawn(var transfer) -> {
                if (showTransferUnavailable(player, transfer)) return;
                if (transfer.accepted() == 0) {
                    showInventoryFull(player);
                } else {
                    NexusSounds.playNexusOffer(player);
                }
            }
        }
    }

    private void offerInventory(InventoryClickEvent event, Player player, InventoryOffer offer) {
        ItemStack clicked = event.getCurrentItem();
        if (isEmpty(clicked) || alreadyWaiting(player)) return;
        offerInventory(player, event.getView(), event.getSlot(), clicked, offer, false);
    }

    private void offerInventory(Player player, InventoryView view, int inventorySlot, ItemStack clicked,
                                InventoryOffer offer, boolean deferred) {
        if (isEmpty(clicked) || NexusPlacementListener.isPlacementPreview(clicked)) return;
        if (!hasNormalNexus(player)) {
            player.sendMessage("\u00A75You need the Nexus to deposit blocks.");
            return;
        }
        if (!plugin.canOfferToNexus(player, clicked)) return;

        Material material = clicked.getType();
        var scope = bindingScope(player);
        int unlocked = scope.mode() == NexusTrackingManager.TrackingMode.PLAYER ? unlockedNetworkSlots(player) : 0;
        var node = operations.personalOfferSlot(scope, player.getUniqueId(), material, unlocked);
        if (node.isEmpty()) {
            if (scope.mode() == NexusTrackingManager.TrackingMode.PLAYER) {
                player.sendMessage("\u00A75No unbound node remains in the Nexus.");
            }
            return;
        }
        int bindingSlot = node.getAsInt();
        if (bindingSlot >= 0 && !validateNewBinding(player, bindingSlot, material)) return;

        if (!deferred && deferTransfer(player, view, material, () ->
            offerInventory(player, view, inventorySlot, player.getInventory().getItem(inventorySlot), offer, true))) return;
        boolean matching = offer == InventoryOffer.MATCHING;
        int amount = matching ? operations.matchingInventoryCount(player, material) : clicked.getAmount();
        if (amount <= 0) return;
        String description = matching ? "inventory offer" : "inventory slot " + inventorySlot + " offer";
        IntUnaryOperator remove = matching
            ? accepted -> operations.depositMatchingInventoryItems(player, material, accepted)
            : accepted -> NexusMenuOperations.takeFromSlot(player, inventorySlot, clicked, accepted);
        var transfer = operations.offer(player, material, amount, bindingSlot, description, remove);
        if (showTransferUnavailable(player, transfer)) return;
        if (transfer.accepted() > 0) {
            if (bindingSlot >= 0) NexusSounds.playNexusBind(player);
            else NexusSounds.playNexusOffer(player);
        }
        if (transfer.accepted() < amount) player.sendMessage("\u00A77That node is full.");
    }

    private boolean alreadyWaiting(Player player) {
        if (!transfers.pending() || !transfers.waiting(player.getUniqueId())) return false;
        notifyBusy(player);
        return true;
    }

    private void notifyBusy(Player player) {
        if (transfers.shouldNotify(player.getUniqueId(), Bukkit.getCurrentTick())) {
            player.sendMessage("\u00A77The Nexus is busy. Please try again.");
        }
    }

    // Only cancelled menu clicks reach here. A waiting action owns no items and retains no event.
    private boolean deferTransfer(Player player, InventoryView view, Material material, Runnable action) {
        int limit = plugin.menuTransfersPerTick();
        if (limit == 0) return false;
        int now = Bukkit.getCurrentTick();
        if (transfers.immediate(now, limit)) return false;

        UUID id = player.getUniqueId();
        if (!transfers.hasRoom(id, limit) || !isEmpty(view.getCursor())) {
            notifyBusy(player);
            return true;
        }
        var holder = view.getTopInventory().getHolder();
        var layout = personalLayout(holder);
        boolean withdrawing = holder instanceof BedrockNexusView menu && menu.isWithdrawing();
        var world = player.getWorld();
        var mode = player.getGameMode();
        var contents = player.getInventory().getContents();
        for (int i = 0; i < contents.length; i++) {
            if (contents[i] != null) contents[i] = contents[i].clone();
        }
        var scope = bindingScope(player);
        var tracking = plugin.getNexusTrackingManager();
        var bindings = tracking.bindingSnapshot(scope.worldGroup(), id);
        var bins = plugin.getStorageManager().networkedBins();
        var bin = bins.bin(id, material);
        var network = bins.networkId(id, bin);
        var members = bins.members(id, bin);
        int own = bins.own(id, bin);
        long total = bins.total(id, bin);
        boolean queued = transfers.enqueue(id, now, limit, () -> {
            if (!player.isOnline() || player.isDead() || player.getWorld() != world || player.getGameMode() != mode
                || !canDispatchPersonal(player, view)) return;
            var current = personalPage(player, layout.index(), layout.bedrock());
            if (!isEmpty(view.getCursor()) || current.dynamic() != isDynamicLayout(holder)
                || !layout.equals(personalLayout(holder))
                || withdrawing != (holder instanceof BedrockNexusView menu && menu.isWithdrawing())
                || !layout.equals(current.layout())
                || !Arrays.equals(contents, player.getInventory().getContents())
                || !scope.equals(bindingScope(player)) || !bindings.equals(tracking.bindingSnapshot(scope.worldGroup(), id))
                || !bin.equals(bins.bin(id, material)) || !Objects.equals(network, bins.networkId(id, bin))
                || !members.equals(bins.members(id, bin)) || own != bins.own(id, bin) || total != bins.total(id, bin)) {
                player.sendMessage("\u00A77The inventory or node changed. Please try again.");
                return;
            }
            action.run();
        });
        if (queued) scheduleTransfers();
        else notifyBusy(player);
        return true;
    }

    private void scheduleTransfers() {
        if (transferTask != null || !transfers.pending()) return;
        // A zero-delay task submitted inside a scheduler heartbeat can run in that same tick.
        transferTask = Bukkit.getScheduler().runTaskLater(plugin, () -> {
            transferTask = null;
            try {
                Runnable next;
                while (plugin.isEnabled() && (next = transfers.poll(Bukkit.getCurrentTick(), plugin.menuTransfersPerTick())) != null) {
                    next.run();
                }
            } finally {
                if (plugin.isEnabled()) scheduleTransfers();
            }
        }, 1L);
    }

    void cancelMenuTransfers() {
        transfers.clear();
        if (plugin.isEnabled()) transfers.setBudgetMillis(plugin.menuTransferBudgetMillis());
        if (transferTask != null) transferTask.cancel();
        transferTask = null;
    }

    private void rejectCreativeReplacement(InventoryCreativeEvent event, InventoryView view, InventoryHolder holder) {
        if (!(event.getWhoClicked() instanceof Player player)) return;
        if (sessionFor(holder) != null) {
            rejectAndResync(event, player, view);
            return;
        }

        // Creative slot packets can use the player's inventory view while a Nexus menu is open.
        // The event cursor is the client's proposed replacement. Resync the open view's actual cursor.
        InventoryView open = player.getOpenInventory();
        if (isPlayerInventoryView(view) && sessionFor(open.getTopInventory().getHolder()) != null) {
            rejectAndResync(event, player, open);
        }
    }

    private void rejectAndResync(InventoryClickEvent event, Player player, InventoryView view) {
        event.setCancelled(true);
        // Send the server's slots and cursor after any corrections made by the click handler itself.
        Bukkit.getScheduler().runTask(plugin, () -> {
            if (player.isOnline() && player.getOpenInventory() == view) player.updateInventory();
        });
    }

    private boolean selectPlacement(Player player, UUID uuid, Material mat, boolean toggleOff) {
        if (mat == null || mat == Material.AIR) {
            player.sendMessage("\u00A75That node has no block bound to it.");
            return false;
        }
        if (!NexusPlacementListener.isPlacementMaterial(mat)) {
            player.sendMessage("\u00A75That material has no placeable block item.");
            return false;
        }

        NexusModeManager.PlacementState current = modeManager.getPlacementState(uuid);
        if (current != null && current.material() == mat) {
            if (!toggleOff) return false;
            plugin.disablePlacementMode(player);
            NexusSounds.playPlacementExit(player);
            player.sendMessage("Placement mode off.");
        } else {
            if (!player.hasPermission("blocknexus.place")) {
                player.sendMessage("\u00A75You cannot attune the Nexus for placement.");
                return false;
            }
            if (!plugin.isWorldGroupPlacementAllowed(player)) {
                player.sendMessage("\u00A75The Nexus will not answer placement in this world group.");
                return false;
            }
            plugin.enablePlacementMode(player, mat);
            if (modeManager.getPlacementMaterial(uuid) != mat) {
                player.sendMessage("This node has no blocks available for placement.");
                return false;
            }
            NexusSounds.playPlacementSelect(player);
            if (toggleOff) {
                player.sendMessage("Placement mode enabled for " + prettyName(mat) + ". Right-click to place. Shift-left-click to stop.");
            } else {
                player.sendMessage("\u00A7aThe Nexus attunes to: \u00A7f" + prettyName(mat));
                player.sendMessage("\u00A77Right-click to place blocks from storage.");
                player.sendMessage("\u00A77Sneak and attack while holding the block to stop.");
            }
        }
        return true;
    }

    private void renderFilterPage(UUID player, VoidFilterView filter, int requestedPage) {
        StorageManager storage = plugin.getStorageManager();
        // Keep one spare page after the last occupied slot, including unreadable legacy entries.
        filter.pageCount = Math.max(2, storage.lastTrashFilterSlot(player) / FILTER_PAGE_SIZE + 2);
        filter.filterPage = Math.min(requestedPage, filter.pageCount - 1);
        Inventory inventory = filter.getInventory();
        int offset = filter.filterPage * FILTER_PAGE_SIZE;
        for (int cell = 0; cell < FILTER_PAGE_SIZE; cell++) {
            var entry = storage.getTrashFilterEntry(player, offset + cell);
            inventory.setItem(cell, entry == null ? null : buildTrashFilterEntry(entry));
        }
        inventory.setItem(FILTER_PAGE_SIZE + 4, menuItem(Material.PAPER,
            "Page " + (filter.filterPage + 1) + " of " + filter.pageCount, "All pages work while you carry a Nexus."));
        inventory.setItem(FILTER_PREVIOUS, filter.filterPage > 0 ? menuItem(Material.ARROW, "Previous page") : null);
        inventory.setItem(FILTER_NEXT, filter.filterPage + 1 < filter.pageCount ? menuItem(Material.ARROW, "Next page") : null);
    }

    private void handleTrashFilterInventoryClick(InventoryClickEvent event, Player player, VoidFilterView filter) {
        InventoryView view = event.getView();
        int rawSlot = event.getRawSlot();
        ItemStack cursor = event.getCursor();
        if (rawSlot == TRASH_FILTER_BACK_SLOT) {
            if (isEmpty(cursor)) {
                transitionNexusPanel(player, view, () -> openPersonalNexus(player, filter.withdrawing, filter.personalPage));
            }
            return;
        }

        if (!plugin.canUseVoidFilter(player)) return;

        UUID playerId = player.getUniqueId();
        StorageManager storage = plugin.getStorageManager();
        if (storage.isTrashFilterWritePending(playerId)) {
            player.sendMessage(storage.isTrashFilterRecoveryPending(playerId)
                ? "\u00A77This Void Filter edit is waiting for recovery. Contact a server administrator."
                : "\u00A77A Void Filter edit is still saving.");
            return;
        }
        if (rawSlot >= FILTER_PAGE_SIZE) {
            if (!isEmpty(cursor)) return;
            if (rawSlot == FILTER_PREVIOUS && filter.filterPage > 0) {
                renderFilterPage(playerId, filter, filter.filterPage - 1);
            } else if (rawSlot == FILTER_NEXT && filter.filterPage + 1 < filter.pageCount) {
                renderFilterPage(playerId, filter, filter.filterPage + 1);
            }
            return;
        }
        int slot = filter.filterPage * FILTER_PAGE_SIZE + rawSlot;
        var current = storage.getTrashFilterEntry(playerId, slot);
        if (isEmpty(cursor)) {
            if (current == null) return;
            ItemStack sample = current.sample();
            if (sample != null && !fits(player, sample)) {
                player.sendMessage("\u00A77Make room in your inventory to remove this Void Filter entry.");
                return;
            }
            queueTrashFilterEdit(player, view, slot, current, null);
            return;
        }

        if (NexusItem.isNexusItem(cursor)) {
            player.sendMessage("\u00A75The void refuses the Nexus.");
            return;
        }
        Material material = cursor.getType();
        if (!NexusPlugin.isVoidFilterMaterial(material)) {
            player.sendMessage("\u00A75" + getTrashFilterRejectMessage(material));
            return;
        }
        if (current != null && current.isActive() && !current.matches(cursor)) {
            player.sendMessage("\u00A75This slot filters a different item type. Choose another slot.");
            return;
        }

        if (storage.matchesTrashFilter(playerId, cursor)) {
            if (current != null && !current.isActive()) {
                player.sendMessage("\u00A75That sample already has a Void Filter entry.");
                return;
            }
            view.setCursor(remainder(cursor, 1));
            player.sendMessage("\u00A75Surrendered 1 × " + prettyName(material) + " to the void.");
            return;
        }
        queueTrashFilterEdit(player, view, slot, current, cursor.clone());
    }

    private void queueTrashFilterEdit(Player player, InventoryView view, int slot, StorageManager.TrashFilterEntry expected,
                                      ItemStack offered) {
        StorageManager storage = plugin.getStorageManager();
        UUID playerId = player.getUniqueId();
        ItemStack sample = offered == null ? null : offered.clone();
        ItemStack remaining = offered == null ? null : remainder(offered, 1);
        ItemStack returned = offered == null ? expected.sample() : null;
        if (sample != null) sample.setAmount(1);

        // Record custody before changing the cursor. The SQL writer never touches Bukkit inventory state.
        var write = storage.changeTrashFilter(playerId, slot, expected, sample, () -> setTrashFilterCursor(view, remaining),
            callback -> Bukkit.getScheduler().runTask(plugin, callback));
        long revision = plugin.menuRevision();
        var sessionCheck = Bukkit.getScheduler().runTaskTimer(plugin, () -> {
            boolean valid = player.isOnline() && !player.isDead() && revision == plugin.menuRevision()
                && canDispatchPersonal(player, view) && plugin.canUseVoidFilter(player)
                && sameTrashFilterCursor(view.getCursor(), remaining);
            if (!valid || returned != null && !fits(player, returned)) write.cancel();
        }, 1L, 1L);
        write.completion().thenAccept(result -> {
            sessionCheck.cancel();
            Player online = Bukkit.getPlayer(playerId);
            var refund = storage.trashFilterReturn(write.custodyId());
            if (result == StorageManager.TrashFilterResult.COMMITTED) {
                int delivered = returnTrashFilterSample(online, refund);
                publishTrashFilterEdit(online, expected, sample, returned, delivered);
                return;
            }
            if (refund != null) {
                if (online == player && !player.isDead() && player.getOpenInventory() == view
                    && sameTrashFilterCursor(view.getCursor(), remaining)) {
                    storage.deliverTrashFilterReturn(refund, amount -> {
                        setTrashFilterCursor(view, offered);
                        return amount;
                    });
                } else {
                    returnTrashFilterSample(online, refund);
                }
            }
            if (online != null) {
                online.sendMessage(switch (result) {
                    case CANCELLED -> "\u00A77The Void Filter edit was cancelled.";
                    case UNCONFIRMED -> "\u00A77This Void Filter edit is waiting for recovery. Contact a server administrator.";
                    default -> "\u00A77The Void Filter could not save this change. Try again.";
                });
            }
        });
    }

    private static boolean sameTrashFilterCursor(ItemStack current, ItemStack expected) {
        return expected == null ? isEmpty(current) : expected.equals(current);
    }

    private static void setTrashFilterCursor(InventoryView view, ItemStack item) {
        view.setCursor(item);
        if (!sameTrashFilterCursor(view.getCursor(), item)) {
            throw new IllegalStateException("Void Filter cursor movement could not be confirmed.");
        }
    }

    private void publishTrashFilterEdit(Player online, StorageManager.TrashFilterEntry expected,
                                        ItemStack sample, ItemStack returned, int delivered) {
        if (online == null) return;
        UUID playerId = online.getUniqueId();
        InventoryView current = online.getOpenInventory();
        if (current.getTopInventory().getHolder() instanceof VoidFilterView filter
            && canDispatchPersonal(online, current) && plugin.canUseVoidFilter(online)) {
            renderFilterPage(playerId, filter, filter.filterPage);
        }

        if (sample != null) {
            online.sendMessage(expected == null
                ? "\u00A75Added 1 × " + prettyName(sample.getType()) + " to the Void Filter."
                : "\u00A75Repaired and activated the Void Filter entry.");
        } else if (returned == null) {
            online.sendMessage("\u00A77Cleared the inactive Void Filter entry.");
        } else if (delivered > 0) {
            online.sendMessage("\u00A77Returned " + delivered + " × " + prettyName(returned.getType()) + " to your inventory.");
        }
    }

    private int returnTrashFilterSample(Player player, VoidFilterCustody.Entry refund) {
        if (refund == null || player == null || player.isDead()) return 0;
        StorageManager storage = plugin.getStorageManager();
        ItemStack sample = storage.trashFilterReturnItem(refund);
        if (sample == null) return 0;
        int moved = 0;
        if (fits(player, sample)) {
            moved = storage.deliverTrashFilterReturn(refund, amount -> {
                var leftovers = player.getInventory().addItem(sample);
                return amount - leftovers.values().stream().mapToInt(ItemStack::getAmount).sum();
            });
        }
        if (storage.trashFilterReturn(refund.id()) != null) {
            player.sendMessage("\u00A77A Void Filter item is waiting. Make room and reopen the filter to collect it.");
        }
        return moved;
    }

    private void deliverTrashFilterReturns(Player player) {
        plugin.getStorageManager().trashFilterReturns(player.getUniqueId())
            .forEach(refund -> returnTrashFilterSample(player, refund));
    }


    @EventHandler
    public void onTrashFilterReturnJoin(PlayerJoinEvent event) {
        deliverTrashFilterReturns(event.getPlayer());
    }

    @EventHandler
    public void onTrashFilterReturnRespawn(PlayerRespawnEvent event) {
        Bukkit.getScheduler().runTask(plugin, () -> deliverTrashFilterReturns(event.getPlayer()));
    }

    private DurableTransfers.Result offerCursor(InventoryClickEvent event, Player player, ItemStack cursor, int offer,
                                                int bindingSlot) {
        var transfer = operations.offer(player, cursor.getType(), offer, bindingSlot, "cursor offer",
            accepted -> {
                event.setCursor(remainder(cursor, accepted));
                return accepted;
            });
        showTransferUnavailable(player, transfer);
        return transfer;
    }

    private static void showInventoryFull(Player player) {
        player.sendMessage("\u00A77Your inventory is full.");
    }

    DurableTransfers.Result withdraw(Player player, Material material, int requested) {
        var transfer = operations.withdraw(player, material, requested);
        showTransferUnavailable(player, transfer);
        return transfer;
    }

    static boolean showTransferUnavailable(Player player, DurableTransfers.Result transfer) {
        if (!transfer.unavailableNow()) return false;
        player.sendMessage("\u00A75The Nexus could not record this transfer. Please try again later.");
        return true;
    }

    @EventHandler
    public void onInventoryClose(InventoryCloseEvent event) {
        if (!(event.getPlayer() instanceof Player player)) return;
        transfers.cancel(player.getUniqueId());
        InventoryHolder holder = event.getView().getTopInventory().getHolder();
        NexusMenuSession session = sessionFor(holder);
        if (session == null || !session.viewer().equals(player.getUniqueId())) return;
        if (holder instanceof VoidFilterView
            || isPersonalNexus(event.getView()) && !suppressNextCloseSound.remove(player.getUniqueId())) {
            NexusSounds.playGuiClose(player);
        }
    }

    @EventHandler(priority = EventPriority.HIGHEST)
    public void onInventoryDrag(InventoryDragEvent event) {
        InventoryView view = event.getView();
        InventoryHolder holder = view.getTopInventory().getHolder();
        boolean mainMenu = isPersonalNexus(view);
        if (sessionFor(holder) == null) return;
        if (event.getRawSlots().stream().noneMatch(slot -> NexusMenuSession.isTopSlot(view, slot))) return;

        boolean wasCancelled = event.isCancelled();
        event.setCancelled(true);
        if (wasCancelled || !mainMenu || !(event.getWhoClicked() instanceof Player player)
            || !canDispatchPersonal(player, view) || event.getNewItems().size() != 1
            || holder instanceof BedrockNexusView bedrock && bedrock.isWithdrawing()) return;

        int slot = personalLayout(holder).slotAt(event.getRawSlots().iterator().next());
        if (slot < 0 || !isDynamicLayout(holder) || !hasNormalNexus(player)) return;
        ItemStack stack = event.getOldCursor();
        if (isEmpty(stack) || NexusPlacementListener.isPlacementPreview(stack) || !plugin.canOfferToNexus(player, stack)) return;

        if (editBinding(player, slot, stack.getType())) {
            NexusSounds.playNexusBind(player);
            player.sendMessage("\u00A77Bound " + prettyName(stack.getType()) + " to node " + (slot + 1) + ".");
        }
    }

    static String prettyName(Material material) {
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

    static ItemStack buildTrashFilterButton(boolean bedrock) {
        ItemStack icon = new ItemStack(Material.SOUL_CAMPFIRE);
        ItemMeta meta = icon.getItemMeta();
        if (meta != null) {
            meta.setDisplayName(bedrock ? "\u00A75Void Filter" : "Void Filter");
            meta.setLore(List.of("\u00A77Automatically destroys matching pickups.",
                "\u00A77" + VOID_FILTER_SCOPE,
                "\u00A77" + VOID_FILTER_MATCH,
                "\u00A77Offer one item as a sample. Take it back to stop filtering."));
            icon.setItemMeta(meta);
        }
        return icon;
    }

    private ItemStack buildTrashFilterEntry(StorageManager.TrashFilterEntry entry) {
        ItemStack icon = entry.sample();
        if (icon == null) {
            Material material = Material.matchMaterial(entry.materialName());
            return menuItem(Material.BARRIER, "Inactive Void Filter Entry",
                "Saved type: " + prettyName(material),
                "Offer one item here to replace the unreadable sample and activate.",
                "Click with an empty cursor to clear.");
        }

        int amount = icon.getAmount();
        icon.setAmount(Math.min(amount, icon.getMaxStackSize()));
        ItemMeta meta = icon.getItemMeta();
        List<String> lore = new ArrayList<>(meta.hasLore() ? meta.getLore() : List.of());
        if (!NexusPlugin.isVoidFilterMaterial(icon.getType())) lore.add("This item type cannot be filtered.");
        lore.add("Click with an empty cursor to take back " + amount + ".");
        meta.setLore(lore);
        icon.setItemMeta(meta);
        return icon;
    }

    private String getTrashFilterRejectMessage(Material material) {
        if (material == null) return "That mark cannot be written here.";
        if (material == Material.ENDER_CHEST) return "Ender chests cannot be surrendered to the void.";
        if (org.bukkit.Tag.SHULKER_BOXES.isTagged(material)) return "Shulker boxes cannot be surrendered to the void.";
        String name = material.name();
        if ("BUNDLE".equals(name) || name.endsWith("_BUNDLE")) {
            return "Bundles cannot be surrendered to the void.";
        }
        return "That mark cannot be written here.";
    }
}
