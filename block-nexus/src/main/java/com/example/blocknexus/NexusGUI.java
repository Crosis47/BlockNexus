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
import java.util.concurrent.ThreadLocalRandom;
import java.util.function.BooleanSupplier;

public class NexusGUI implements Listener {
    private static final String GUI_TITLE = "Block Nexus";
    private static final String TRASH_FILTER_GUI_TITLE = "Block Nexus: Void Filter";
    private static final String PICKUP_FILTER_GUI_TITLE = "Void Filter";
    private static final NamespacedKey BACK_ARROW_MODEL = NexusPlugin.nexusKey("back_arrow");
    private static final int BOTTOM_ROW_SIZE = 9;
    private static final int BOTTOM_ROW_TRASH_FILTER_SLOT = 1;
    private static final int BOTTOM_ROW_UNBIND_SLOT = 2;
    private static final int BOTTOM_ROW_RECOVERY_SLOT = 3;
    private static final int BOTTOM_ROW_ENDER_CHEST_SLOT = 7;
    private static final int BOTTOM_ROW_NETWORK_SLOT = 8;
    private static final int BOTTOM_ROW_BOOK_SLOT = 4;
    private static final int TRASH_FILTER_SIZE = 54;
    private static final int TRASH_FILTER_BACK_SLOT = TRASH_FILTER_SIZE - 1;
    private static final String VOID_FILTER_SCOPE = "Applies in all world groups that allow the Void Filter.";
    private static final String VOID_FILTER_MATCH = "Matches item type and all item data, regardless of stack size.";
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
    private final Map<Integer, Material> slotMaterialMap;
    private final Set<UUID> suppressNextCloseSound;
    private final Set<UUID> recentPlacementExits = new HashSet<>();
    private final Set<UUID> pendingInteractionOpens = new HashSet<>();
    private List<Material> trackedMaterials;

    public NexusGUI(NexusPlugin plugin) {
        this.plugin = plugin;
        this.modeManager = plugin.getNexusModeManager();
        this.slotMaterialMap = new HashMap<>();
        this.suppressNextCloseSound = Collections.newSetFromMap(new java.util.concurrent.ConcurrentHashMap<>());
        this.trackedMaterials = new ArrayList<>();
        this.instructionsGUI = new NexusInstructionsGUI(plugin);

        try {
            slotMaterialMap.putAll(plugin.getPersonalServerBinMaterialMap());
            trackedMaterials.addAll(slotMaterialMap.values());
        } catch (Exception e) {
            plugin.getLogger().severe("Failed to load server Node materials: " + e.getMessage());
        }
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

    private List<ItemStack> getCapacityScanContents(Player player) {
        List<ItemStack> contents = new ArrayList<>(Arrays.asList(player.getInventory().getContents()));
        try {
            ItemStack snapshot = plugin.getPlacementNexusSnapshot(player.getUniqueId());
            if (snapshot != null && snapshot.getType() != Material.AIR) {
                contents.add(snapshot);
            }
        } catch (Throwable ignored) {
        }
        return contents;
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
        Bukkit.getScheduler().runTask(plugin, () -> {
            if (player.getOpenInventory() == view) player.closeInventory();
        });
    }

    private void openBedrockInstructions(Player player, boolean withdrawing) {
        InventoryView view = player.getOpenInventory();
        Runnable open = () -> instructionsGUI.openBedrock(player, () -> openPersonalNexus(player, withdrawing));
        transitionNexusPanel(player, view, open);
    }

    public void openTrashFilterPanel(Player player) {
        if (player == null) return;
        deliverTrashFilterReturns(player);
        if (!plugin.canUseVoidFilter(player)) return;
        InventoryView source = player.getOpenInventory();
        boolean withdrawing = source.getTopInventory().getHolder() instanceof BedrockNexusView nexus && nexus.isWithdrawing();
        transitionNexusPanel(player, source, () -> openTrashFilter(player, withdrawing));
    }

    private void transitionNexusPanel(Player player, InventoryView source, Runnable open) {
        BooleanSupplier allowed = accessForCurrentGroup(player);
        if (plugin.getBedrockMenuTransitions().schedule(player, source, allowed, open)) return;
        Bukkit.getScheduler().runTask(plugin, () -> {
            if (player.isOnline() && player.getOpenInventory() == source && allowed.getAsBoolean()) open.run();
        });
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
        if (!plugin.getBedrockMenuTransitions().schedule(player, view, allowed, open)) {
            Bukkit.getScheduler().runTask(plugin, () -> {
                if (player.getOpenInventory() == view && allowed.getAsBoolean()) open.run();
            });
        }
    }

    private void openNexus(Player player) {
        openPersonalNexus(player);
    }

    public void openPersonalNexus(Player player) {
        openPersonalNexus(player, false);
    }

    private int unlockedNetworkSlots(Player player) {
        return plugin.unlockedNodes(player);
    }

    private NexusPlugin.AdminScope bindingScope(Player player) {
        return new NexusPlugin.AdminScope(plugin.getWorldGroupName(player.getUniqueId()),
            plugin.getNexusTrackingManager().getTrackingMode());
    }

    private int serverDisplaySlots() {
        return slotMaterialMap.keySet().stream().mapToInt(Integer::intValue).max().orElse(-1) + 1;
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
            slotMaterialMap.entrySet().stream().sorted(Map.Entry.comparingByKey()).map(Map.Entry::getValue)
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
        if (!plugin.getNexusTrackingManager().isPlayerSelectableTrackingEnabled()) return slotMaterialMap.containsValue(material);
        var scope = bindingScope(player);
        return plugin.getNexusTrackingManager().hasVisibleBinding(scope, player.getUniqueId(),
            plugin.getStorageManager(), material);
    }

    Integer availableNetworkNodeSlot(Player player, Material material) {
        if (!hasNormalNexus(player) || !plugin.getNexusTrackingManager().isPlayerSelectableTrackingEnabled()
            || !plugin.isNexusStorableMaterial(material)) return null;
        return plugin.getNexusTrackingManager().findOfferSlot(bindingScope(player).worldGroup(),
            player.getUniqueId(), material, unlockedNetworkSlots(player));
    }

    boolean hasBoundNetworkNode(UUID player, NetworkedBins.Bin bin, Material material) {
        if (bin.mode() != plugin.getNexusTrackingManager().getTrackingMode()) return false;
        if (bin.mode() == NexusTrackingManager.TrackingMode.SERVER) return slotMaterialMap.containsValue(material);
        return plugin.getNexusTrackingManager().hasVisibleBinding(new NexusPlugin.AdminScope(bin.worldGroup(), bin.mode()),
            player, plugin.getStorageManager(), material);
    }

    private boolean isNetworked(UUID player, Material material) {
        NetworkedBins bins = plugin.getStorageManager().networkedBins();
        return bins.linked(player, bins.bin(player, material));
    }

    boolean hasServerNode(Material material) {
        return slotMaterialMap.containsValue(material);
    }

    void updateOpenNetworkedBin(Player player) {
        InventoryView view = player.getOpenInventory();
        if (!isPersonalNexus(view) || !canDispatchPersonal(player, view)) return;
        boolean withdrawing = view.getTopInventory().getHolder() instanceof BedrockNexusView bedrock && bedrock.isWithdrawing();
        Inventory updated = buildPersonalInventory(player, withdrawing);
        Inventory current = view.getTopInventory();
        if (current.getSize() != updated.getSize()) return;
        for (int slot = 0; slot < current.getSize() - BOTTOM_ROW_SIZE; slot++) {
            ItemStack item = updated.getItem(slot);
            if (!Objects.equals(current.getItem(slot), item)) current.setItem(slot, item);
        }
    }

    private void openPersonalNexus(Player player, boolean withdrawing) {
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

        Inventory inventory = buildPersonalInventory(player, withdrawing);
        player.openInventory(inventory);
    }

    private boolean canUnbindNodes(Player player) {
        return plugin.getNexusTrackingManager().isPlayerSelectableTrackingEnabled() && hasNormalNexus(player);
    }

    private Inventory buildPersonalInventory(Player player, boolean withdrawing) {
        UUID uuid = player.getUniqueId();
        Material selected = modeManager.getPlacementMaterial(uuid);
        boolean playerSelect = plugin.getNexusTrackingManager() != null
            && plugin.getNexusTrackingManager().isPlayerSelectableTrackingEnabled();

        boolean hasNormalNexus = hasNormalNexus(player);

        boolean useDynamicSlots = playerSelect && hasNormalNexus;
        int slotCount = useDynamicSlots ? unlockedNetworkSlots(player) : serverDisplaySlots();

        int itemCount = Math.max(1, slotCount);
        int rows = Math.max(1, (itemCount + 8) / 9);
        int binSlots = rows * 9;

        NexusMenuSession session = NexusMenuSession.open(plugin, player);
        boolean bedrock = BedrockPlayerDetector.isBedrockPlayer(player);
        BedrockNexusView bedrockView = bedrock
            ? new BedrockNexusView(GUI_TITLE, session, binSlots, withdrawing) : null;
        Inventory inv = bedrock
            ? bedrockView.getInventory() : new JavaNexusView(session, binSlots + BOTTOM_ROW_SIZE).getInventory();

        for (int i = 0; i < binSlots; i++) {
            if (useDynamicSlots) {
                if (i >= slotCount) {
                    if (!withdrawing) inv.setItem(i, sealedSlotItem(true, bedrock));
                    continue;
                }
            } else {
                if (!slotMaterialMap.containsKey(i)) {
                    if (playerSelect && !withdrawing) inv.setItem(i, sealedSlotItem(false, bedrock));
                    continue;
                }
            }

            Material defaultMat = useDynamicSlots ? Material.AIR : slotMaterialMap.get(i);
            Material mat = playerSelect
                ? plugin.getNexusTrackingManager().getSlotMaterial(uuid, i, defaultMat)
                : defaultMat;

            if (mat == null || mat == Material.AIR) {
                if (withdrawing) continue;
                ItemStack icon = new ItemStack(Material.LIGHT_GRAY_STAINED_GLASS_PANE, 1);
                ItemMeta meta = icon.getItemMeta();
                if (meta != null) {
                    meta.setDisplayName(bedrock ? "\u00A7r\u00A77Unbound Node" : "Unbound Node");
                    meta.setLore(List.of("Offer a block here to bind this node."));
                    meta.setEnchantmentGlintOverride(true);
                    if (bedrock) BedrockNexusAppearance.MenuPane.UNBOUND.apply(meta);
                    icon.setItemMeta(meta);
                }
                inv.setItem(i, icon);
                continue;
            }

            if (!mat.isItem()) continue;
            StorageManager storage = plugin.getStorageManager();
            NetworkedBins bins = storage.networkedBins();
            boolean networked = bins.linked(uuid, bins.bin(uuid, mat));
            long count = storage.getBinTotal(uuid, mat.name());
            if (withdrawing && count <= 0) continue;

            ItemStack icon = new ItemStack(mat, 1);
            ItemMeta meta = icon.getItemMeta();
            if (meta != null) {
                meta.setDisplayName((bedrock ? "\u00A7r\u00A7d" : "") + prettyName(mat));
                List<String> lore = new ArrayList<>();
                lore.add(networked ? "Network balance: " + count : (bedrock ? "\u00A77Stored: \u00A7b" : "Stored: ") + count);
                int own = storage.getAmount(uuid, mat.name());
                if (networked) {
                    lore.add("Networked Node");
                    lore.add("Your node balance: " + own);
                }
                int maxPerBin = plugin.getNexusItemMax();
                if (maxPerBin > 0 && own > maxPerBin) {
                    lore.add(bedrock ? "\u00A75\u00A7oThis Node is overfull." : "This node is over capacity.");
                    lore.add((bedrock ? "\u00A78Limit: " : "Limit: ") + maxPerBin + " blocks");
                }
                if (playerSelect && !networked) {
                    lore.add(bedrock ? "\u00A78Use Unbind Node for empty nodes." : "Right-click an empty node to unbind it.");
                }
                if (selected != null && selected == mat) {
                    lore.add(bedrock ? "\u00A7a\u00A7lAttuned" : "Selected for placement");
                }
                meta.setLore(lore);
                icon.setItemMeta(meta);
            }
            inv.setItem(i, icon);
        }

        int bottomRowStart = inv.getSize() - BOTTOM_ROW_SIZE;
        for (int i = 0; i < BOTTOM_ROW_SIZE; i++) {
            if (i == BOTTOM_ROW_TRASH_FILTER_SLOT && plugin.canUseVoidFilter(player)) {
                inv.setItem(bottomRowStart + i, buildTrashFilterButton(bedrock));
            } else if (i == BOTTOM_ROW_UNBIND_SLOT && useDynamicSlots) {
                inv.setItem(bottomRowStart + i, menuItem(Material.SHEARS, "Unbind Node",
                    "Unbind a block from an empty, private node."));
            } else if (i == BOTTOM_ROW_RECOVERY_SLOT) {
                inv.setItem(bottomRowStart + i, recoveryButton(player));
            } else if (i == BedrockNexusView.MODE_FOOTER_SLOT && bedrockView != null) {
                inv.setItem(bottomRowStart + i, bedrockView.modeButton());
            } else if (i == BOTTOM_ROW_ENDER_CHEST_SLOT) {
                inv.setItem(bottomRowStart + i, plugin.getNexusEnderChest().menuButton(player));
            } else if (i == BOTTOM_ROW_NETWORK_SLOT) {
                inv.setItem(bottomRowStart + i, NetworkedBinsGUI.button());
            } else if (i == BOTTOM_ROW_BOOK_SLOT) {
                inv.setItem(bottomRowStart + i, instructionsGUI.menuBook(bedrock));
            }
        }

        return inv;
    }

    private static final class JavaNexusView implements InventoryHolder {
        private final NexusMenuSession session;
        private final Inventory inventory;

        private JavaNexusView(NexusMenuSession session, int size) {
            this.session = session;
            inventory = Bukkit.createInventory(this, size, GUI_TITLE);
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

        private UnbindNodesView(NexusMenuSession session, int size, boolean withdrawing) {
            this.session = session;
            this.withdrawing = withdrawing;
            inventory = Bukkit.createInventory(this, size, "Unbind Node");
        }

        @Override
        public Inventory getInventory() {
            return inventory;
        }
    }

    private void openUnbindNodes(Player player, boolean withdrawing) {
        if (!canUnbindNodes(player)) return;
        UUID playerId = player.getUniqueId();
        int slots = unlockedNetworkSlots(player);
        int binSlots = ((slots + 8) / 9) * 9;
        int size = BedrockPlayerDetector.isBedrockPlayer(player)
            ? BedrockNexusView.inventorySize(binSlots) : binSlots + BOTTOM_ROW_SIZE;
        Inventory inventory = new UnbindNodesView(NexusMenuSession.open(plugin, player), size, withdrawing).getInventory();
        for (int slot = 0; slot < slots; slot++) {
            Material material = plugin.getNexusTrackingManager().getSlotMaterial(playerId, slot, null);
            if (material == null || material.isAir() || !material.isItem()) continue;
            var check = plugin.getNexusTrackingManager().validateBinding(plugin.getStorageManager(),
                bindingScope(player), playerId, slot, null, false);
            String hint = check.allowed() ? "Select to unbind this node." : check.problem();
            inventory.setItem(slot, menuItem(material, prettyName(material), hint));
        }
        inventory.setItem(size - 1, backButton("Back to Nexus"));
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

    private ItemStack recoveryButton(Player player) {
        var storage = plugin.getStorageManager();
        var tracking = plugin.getNexusTrackingManager();
        var scope = bindingScope(player);
        UUID id = player.getUniqueId();
        var hidden = tracking.protectedMaterials(storage, scope, id).stream()
            .filter(name -> !tracking.hasVisibleBinding(scope, id, storage, Material.matchMaterial(name)))
            .toList();
        if (hidden.isEmpty()) {
            return menuItem(Material.RECOVERY_COMPASS, "Recover Hidden Stock",
                "List materials available through /nexus recover.");
        }
        List<String> lore = new ArrayList<>();
        lore.add("Stocked or linked materials outside this layout:");
        hidden.stream().limit(5).forEach(name -> lore.add("\u00A77" + name));
        if (hidden.size() > 5) lore.add("\u00A77+" + (hidden.size() - 5) + " more");
        lore.add("Use /nexus recover for stock or Node Networking for links.");
        return menuItem(Material.RECOVERY_COMPASS, "Recover Hidden Stock", lore.toArray(String[]::new));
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
        int slot = event.getRawSlot();
        if (!BedrockNexusView.hasEmptyCursor(event)) return;

        if (slot == menu.inventory.getSize() - 1) {
            transitionNexusPanel(player, view, () -> openPersonalNexus(player, menu.withdrawing));
            return;
        }
        if (!canUnbindNodes(player) || slot >= unlockedNetworkSlots(player)) return;
        UUID playerId = player.getUniqueId();
        Material material = plugin.getNexusTrackingManager().getSlotMaterial(playerId, slot, null);
        ItemStack icon = event.getCurrentItem();
        if (material == null || icon == null || icon.getType() != material) return;
        if (unbindNode(player, slot, material)) menu.inventory.clear(slot);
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
        var check = plugin.getNexusTrackingManager().validateBinding(plugin.getStorageManager(), bindingScope(player),
            player.getUniqueId(), slot, material, false);
        return reportBindingProblem(player, check);
    }

    static boolean reportBindingProblem(Player player, NexusTrackingManager.BindingCheck check) {
        if (check.allowed()) return true;
        player.sendMessage("\u00A75" + check.problem());
        return false;
    }

    private boolean editBinding(Player player, int slot, Material material) {
        if (!validateNewBinding(player, slot, material)) return false;
        var result = plugin.getStorageManager().recordNodeBinding(bindingScope(player), player.getUniqueId(),
            slot, material, null);
        return !showTransferUnavailable(player, result) && result.status() != DurableTransfers.Status.UNCHANGED;
    }

    private static final class VoidFilterView implements InventoryHolder {
        private final NexusMenuSession session;
        private final Inventory inventory;
        private final boolean withdrawing;

        private VoidFilterView(NexusMenuSession session, boolean bedrock, boolean withdrawing) {
            this.session = session;
            this.withdrawing = withdrawing;
            inventory = Bukkit.createInventory(this, TRASH_FILTER_SIZE, bedrock ? TRASH_FILTER_GUI_TITLE : PICKUP_FILTER_GUI_TITLE);
        }

        @Override
        public Inventory getInventory() {
            return inventory;
        }
    }

    private void openTrashFilter(Player player, boolean withdrawing) {
        if (!plugin.canUseVoidFilter(player)) return;
        boolean bedrock = BedrockPlayerDetector.isBedrockPlayer(player);
        Inventory inv = new VoidFilterView(NexusMenuSession.open(plugin, player), bedrock, withdrawing).getInventory();
        StorageManager storage = plugin.getStorageManager();
        for (int slot = 0; slot < TRASH_FILTER_BACK_SLOT; slot++) {
            var entry = storage.getTrashFilterEntry(player.getUniqueId(), slot);
            if (entry != null) inv.setItem(slot, buildTrashFilterEntry(entry));
        }
        ItemStack back = backButton("Back to Nexus");
        ItemMeta meta = back.getItemMeta();
        meta.setLore(List.of(VOID_FILTER_SCOPE, VOID_FILTER_MATCH));
        back.setItemMeta(meta);
        inv.setItem(TRASH_FILTER_BACK_SLOT, back);
        player.openInventory(inv);
        player.sendMessage("\u00A77Void Filter destroys matching pickups. " + VOID_FILTER_SCOPE);
        player.sendMessage("\u00A77" + VOID_FILTER_MATCH);
        NexusSounds.playNexusOpen(player);
    }

    private void refreshNexus(Player player, InventoryView view) {
        BooleanSupplier allowed = () -> canDispatchPersonal(player, view);
        if (view.getTopInventory().getHolder() instanceof BedrockNexusView) {
            BedrockNexusView.refresh(plugin, player, view, accessForCurrentGroup(player),
                withdrawing -> buildPersonalInventory(player, withdrawing));
            return;
        }
        Bukkit.getScheduler().runTask(plugin, () -> {
            if (!allowed.getAsBoolean()) return;
            suppressNextCloseSound.add(player.getUniqueId());
            openPersonalNexus(player);
        });
    }

    private void handleInventoryNexusOffer(InventoryClickEvent event, Player player, ItemStack cursor) {
        if (!plugin.canOfferToNexus(player, cursor)) return;
        Material material = cursor.getType();

        UUID uuid = player.getUniqueId();
        boolean playerSelect = plugin.getNexusTrackingManager() != null
            && plugin.getNexusTrackingManager().isPlayerSelectableTrackingEnabled();
        boolean hasNormalNexus = hasNormalNexus(player);

        boolean useDynamicSlots = playerSelect && hasNormalNexus;
        boolean bound = useDynamicSlots
            ? plugin.getNexusTrackingManager().hasVisibleBinding(bindingScope(player), uuid, plugin.getStorageManager(), material)
            : trackedMaterials.contains(material);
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

        if (isPersonalNexus(event.getView())) refreshNexus(player, event.getView());
    }

    private ItemStack sealedSlotItem(boolean upgradeable, boolean bedrock) {
        ItemStack icon = new ItemStack(Material.ENDER_PEARL, 1);
        ItemMeta meta = icon.getItemMeta();
        if (meta != null) {
            if (!bedrock) {
                meta.setDisplayName("Locked Node");
                meta.setLore(List.of(upgradeable ? "Unlock more nodes to use this slot." : "This slot has no configured node."));
            } else {
                meta.setDisplayName("\u00A7r\u00A75Locked Node");
                List<String> lore = new ArrayList<>();
                lore.add(randomLockedBinDormantLine());
                lore.add(buildLockedBinSecondaryHint(upgradeable));
                meta.setLore(lore);
            }
            icon.setItemMeta(meta);
        }
        NexusItem.setGlint(icon, true);
        return icon;
    }

    private String randomLockedBinDormantLine() {
        return LOCKED_BIN_DORMANT_LINES.get(ThreadLocalRandom.current().nextInt(LOCKED_BIN_DORMANT_LINES.size()));
    }

    private String buildLockedBinSecondaryHint(boolean upgradeable) {
        if (upgradeable && Bukkit.getRecipe(NexusPlugin.UPGRADE_CRAFT_RECIPE_KEY) != null) {
            return "\u00A77Craft a Nexus upgrade to unlock more nodes.";
        }
        return LOCKED_BIN_GENERIC_HINT_LINES.get(ThreadLocalRandom.current().nextInt(LOCKED_BIN_GENERIC_HINT_LINES.size()));
    }

    private static boolean isPersonalNexus(InventoryView view) {
        InventoryHolder holder = view.getTopInventory().getHolder();
        return holder instanceof JavaNexusView || holder instanceof BedrockNexusView;
    }

    private boolean hasNexusAccess(Player player) {
        return player.hasPermission("blocknexus.use") && plugin.isWorldGroupUseAllowed(player);
    }

    private BooleanSupplier accessForCurrentGroup(Player player) {
        NexusMenuSession session = NexusMenuSession.open(plugin, player);
        return () -> hasNexusAccess(player) && session.worldGroup().equals(plugin.getWorldGroupName(player))
            && session.trackingMode() == NexusTrackingManager.resolveTrackingMode(plugin);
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
        int topSize = view.getTopInventory().getSize();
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

        BedrockNexusView bedrockView = holder instanceof BedrockNexusView bedrock ? bedrock : null;
        boolean withdrawing = bedrockView != null && bedrockView.isWithdrawing();
        boolean inventoryOffer = !clickedTop && player.getOpenInventory() == view && isPlayerInventoryClick(event) && tap
            && NexusItem.isNexusItem(event.getCurrentItem()) && !BedrockNexusView.hasEmptyCursor(event);
        if (inventoryOffer) event.setCancelled(true);

        if (!canDispatchPersonal(player, view)) return;
        if (clickedTop) {
            boolean bulkWithdrawal = bedrockView == null && click == ClickType.SHIFT_RIGHT
                && BedrockNexusView.hasEmptyCursor(event) && rawSlot < topSize - BOTTOM_ROW_SIZE;
            if (!tap && !bulkWithdrawal) return;
            if (withdrawing && !BedrockNexusView.hasEmptyCursor(event)) return;
        } else {
            if (withdrawing || !isPlayerInventoryClick(event)) return;
            if (inventoryOffer) {
                handleInventoryNexusOffer(event, player, event.getCursor());
                return;
            }
            if (click != ClickType.SHIFT_LEFT && click != ClickType.SHIFT_RIGHT) return;
        }

        UUID uuid = player.getUniqueId();
        boolean playerSelect = plugin.getNexusTrackingManager().isPlayerSelectableTrackingEnabled();
        boolean hasNormalNexus = hasNormalNexus(player);

        boolean useDynamicSlots = playerSelect && hasNormalNexus;
        int slotCount = useDynamicSlots ? unlockedNetworkSlots(player) : serverDisplaySlots();

        if (clickedTop) {
            int bottomRowStart = topSize - BOTTOM_ROW_SIZE;
            // Knowledge book icon click in bottom row
            if (rawSlot >= bottomRowStart && rawSlot < bottomRowStart + BOTTOM_ROW_SIZE) {
                if (rawSlot == bottomRowStart + BOTTOM_ROW_TRASH_FILTER_SLOT) {
                    if (BedrockNexusView.hasEmptyCursor(event)) {
                        openTrashFilterPanel(player);
                    }
                    return;
                }
                if (rawSlot == bottomRowStart + BOTTOM_ROW_UNBIND_SLOT) {
                    if (useDynamicSlots && BedrockNexusView.hasEmptyCursor(event)) {
                        transitionNexusPanel(player, event.getView(), () -> openUnbindNodes(player, withdrawing));
                    }
                    return;
                }
                if (rawSlot == bottomRowStart + BOTTOM_ROW_RECOVERY_SLOT) {
                    if (BedrockNexusView.hasEmptyCursor(event)) NexusCommand.showRecovery(player, plugin);
                    return;
                }
                if (rawSlot == bottomRowStart + BedrockNexusView.MODE_FOOTER_SLOT && bedrockView != null) {
                    if (BedrockNexusView.hasEmptyCursor(event)) {
                        BedrockNexusView.switchMode(plugin, player, view, accessForCurrentGroup(player),
                            targetMode -> buildPersonalInventory(player, targetMode));
                    }
                    return;
                }
                if (rawSlot == bottomRowStart + BOTTOM_ROW_ENDER_CHEST_SLOT) {
                    ItemStack icon = event.getCurrentItem();
                    NexusEnderChest enderChest = plugin.getNexusEnderChest();
                    if (icon != null && icon.getType() == Material.ENDER_CHEST && enderChest.canAccess(player)) {
                        World clickedWorld = player.getWorld();
                        BooleanSupplier canOpen = () -> player.getWorld().equals(clickedWorld)
                            && player.hasPermission("blocknexus.use")
                            && plugin.isWorldGroupUseAllowed(player) && enderChest.canAccess(player);
                        Runnable open = () -> enderChest.open(player);
                        if (!plugin.getBedrockMenuTransitions().schedule(player, view, canOpen, open)) {
                            Bukkit.getScheduler().runTask(plugin, () -> {
                                if (player.getOpenInventory() == view && canOpen.getAsBoolean()) open.run();
                            });
                        }
                    }
                    return;
                }
                if (rawSlot == bottomRowStart + BOTTOM_ROW_NETWORK_SLOT) {
                    if (BedrockNexusView.hasEmptyCursor(event)) {
                        plugin.getNetworkedBinsGUI().openFrom(player, event.getView());
                    }
                    return;
                }
                if (rawSlot == bottomRowStart + BOTTOM_ROW_BOOK_SLOT && bedrockView != null
                    && BedrockNexusView.hasEmptyCursor(event)) {
                    openBedrockInstructions(player, withdrawing);
                }
                return;
            }

            int binSlot = rawSlot;
            boolean isTrackedSlot = useDynamicSlots
                ? binSlot >= 0 && binSlot < slotCount
                : slotMaterialMap.containsKey(binSlot);

            if (!isTrackedSlot) {
                ItemStack cursor = event.getCursor();
                if (useDynamicSlots && !isEmpty(cursor) && plugin.canOfferToNexus(player, cursor)) {
                    validateNewBinding(player, binSlot, cursor.getType());
                }
                return;
            }

            Material defaultMat = useDynamicSlots ? Material.AIR : slotMaterialMap.get(binSlot);
            Material mat = playerSelect
                ? plugin.getNexusTrackingManager().getSlotMaterial(uuid, binSlot, defaultMat)
                : defaultMat;

            if (mat != null && !mat.isAir() && !mat.isItem()) return;
            if (withdrawing && !BedrockNexusView.matchesBlock(event, mat)) return;
            if (bedrockView != null && BedrockNexusView.hasEmptyCursor(event)) {
                if (!BedrockNexusView.matchesBlock(event, mat)) return;
                if (withdrawing) {
                    plugin.settleBinUse(player, mat);
                    int stored = plugin.getStorageManager().getBinAmount(uuid, mat.name());
                    if (stored <= 0) {
                        refreshNexus(player, view);
                        return;
                    }
                    var transfer = withdraw(player, mat, Math.min(mat.getMaxStackSize(), stored));
                    if (transfer.unavailableNow()) return;
                    if (transfer.accepted() > 0) {
                        NexusSounds.playNexusOffer(player);
                        refreshNexus(player, view);
                    } else {
                        player.sendMessage("\u00A77Your inventory is full.");
                    }
                } else if (selectPlacement(player, uuid, mat, false)) {
                    closeAfterPlacementSelection(plugin, player, event.getView());
                }
                return;
            }

            // Player-select: clicking an unbound slot with items should OFFER that amount into storage
            // (and bind the slot to that material), rather than only setting the material type.
            if (playerSelect && (mat == null || mat == Material.AIR)) {
                ItemStack cursor = event.getCursor();
                if (cursor != null && cursor.getType() != Material.AIR) {
                    if (!hasNormalNexus) {
                        player.sendMessage("\u00A75You need the Nexus to bind blocks to nodes.");
                        return;
                    }
                    if (!plugin.canOfferToNexus(player, cursor)) return;
                    Material newMat = cursor.getType();

                    if (!validateNewBinding(player, binSlot, newMat)) return;

                    int cursorAmount = cursor.getAmount();
                    int offerAmount = event.getClick().isRightClick() ? 1 : cursorAmount;
                    var transfer = offerCursor(event, player, cursor, offerAmount, binSlot);
                    if (transfer.unavailableNow()) return;
                    NexusSounds.playNexusBind(player);

                    if (transfer.accepted() < offerAmount) {
                        player.sendMessage("\u00A77That node is full.");
                    }

                    refreshNexus(player, view);
                    return;
                }
            }

            // Clicking a bound node with a matching stack on the cursor offers it into storage.
            ItemStack cursor = event.getCursor();
            if (cursor != null && cursor.getType() != Material.AIR) {
                if (!hasNormalNexus) {
                    player.sendMessage("\u00A75You need the Nexus to deposit blocks.");
                    return;
                }
                if (mat == null || mat == Material.AIR) {
                    return;
                }

                if (!plugin.canOfferToNexus(player, cursor)) return;
                Material offeredMat = cursor.getType();
                if (offeredMat != mat) {
                    player.sendMessage("\u00A75That node is bound to " + prettyName(mat) + ".");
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

                refreshNexus(player, view);
                return;
            }

            if (bedrockView != null) return;

            if (click == ClickType.LEFT) {
                if (selectPlacement(player, uuid, mat, true)) {
                    if (modeManager.isPlacementModeEnabled(uuid)) {
                        closeAfterPlacementSelection(plugin, player, event.getView());
                    } else {
                        refreshNexus(player, view);
                    }
                }
                return;
            }

            boolean withdrawAll = click == ClickType.SHIFT_RIGHT;
            if (click == ClickType.RIGHT || withdrawAll) {
                if (mat == null || mat == Material.AIR) return;

                plugin.settleBinUse(player, mat);
                int current = plugin.getStorageManager().getBinAmount(uuid, mat.name());
                if (!withdrawAll && playerSelect && current <= 0 && !isNetworked(uuid, mat)) {
                    if (unbindNode(player, binSlot, mat)) refreshNexus(player, view);
                    return;
                }

                int withdrawAmount = withdrawAll
                    ? getMaxWithdrawAmount(player, mat, current)
                    : Math.min(mat.getMaxStackSize(), current);
                if (withdrawAmount <= 0) {
                    player.sendMessage("\u00A75The Nexus answers with silence.");
                    return;
                }

                var transfer = withdraw(player, mat, withdrawAmount);
                if (transfer.accepted() > 0) {
                    NexusSounds.playNexusOffer(player);
                    refreshNexus(player, view);
                }
            }

            return;
        }

        if (click == ClickType.SHIFT_RIGHT) {
            ItemStack clicked = event.getCurrentItem();
            if (clicked == null || clicked.getType() == Material.AIR) return;

            if (!hasNormalNexus) {
                player.sendMessage("\u00A75You need the Nexus to deposit blocks.");
                return;
            }

            if (!plugin.canOfferToNexus(player, clicked)) return;
            Material mat = clicked.getType();

            boolean allowed;
            int bindingSlot = -1;
            if (playerSelect) {
                Integer depositSlot = plugin.getNexusTrackingManager().findOfferSlot(bindingScope(player).worldGroup(), uuid, mat, slotCount);
                if (depositSlot != null) {
                    Material effective = plugin.getNexusTrackingManager().getSlotMaterial(uuid, depositSlot, null);
                    if (effective == null || effective == Material.AIR) {
                        bindingSlot = depositSlot;
                    }
                    allowed = true;
                } else {
                    allowed = false;
                }
            } else {
                allowed = trackedMaterials.contains(mat);
            }

            if (!allowed) {
                if (playerSelect) {
                    player.sendMessage("\u00A75No unbound node remains in the Nexus.");
                }
                return;
            }

            int totalMatching = 0;
            for (ItemStack stack : player.getInventory().getStorageContents()) {
                if (stack == null || stack.getType() != mat || !plugin.isNexusStorableItem(stack)) continue;
                totalMatching += stack.getAmount();
            }
            if (totalMatching <= 0) return;

            if (bindingSlot >= 0 && !validateNewBinding(player, bindingSlot, mat)) return;
            int requested = plugin.getNexusAcceptedDepositAmount(uuid, mat, totalMatching);
            var transfer = plugin.getStorageManager().transfer(uuid, mat.name(), requested, bindingSlot, "inventory offer",
                accepted -> depositMatchingInventoryItems(player, mat, accepted));
            if (showTransferUnavailable(player, transfer)) return;
            if (transfer.accepted() == 0) {
                player.sendMessage("\u00A77That node is full.");
                if (bindingSlot >= 0) refreshNexus(player, view);
                return;
            }

            if (bindingSlot >= 0) {
                NexusSounds.playNexusBind(player);
            } else {
                NexusSounds.playNexusOffer(player);
            }

            if (transfer.accepted() < totalMatching) {
                player.sendMessage("\u00A77That node is full.");
            }

            refreshNexus(player, view);
            return;
        }

        if (click == ClickType.SHIFT_LEFT) {
            ItemStack clicked = event.getCurrentItem();

            if (clicked == null || clicked.getType() == Material.AIR) return;

            if (!hasNormalNexus) {
                player.sendMessage("\u00A75You need the Nexus to deposit blocks.");
                return;
            }
            if (!plugin.canOfferToNexus(player, clicked)) return;
            Material mat = clicked.getType();
            boolean allowed;
            int bindingSlot = -1;
            if (playerSelect) {
                Integer depositSlot = plugin.getNexusTrackingManager().findOfferSlot(bindingScope(player).worldGroup(), uuid, mat, slotCount);
                if (depositSlot != null) {
                    Material effective = plugin.getNexusTrackingManager().getSlotMaterial(uuid, depositSlot, null);
                    if (effective == null || effective == Material.AIR) {
                        bindingSlot = depositSlot;
                    }
                    allowed = true;
                } else {
                    allowed = false;
                }
            } else {
                allowed = trackedMaterials.contains(mat);
            }

            if (!allowed) {
                if (playerSelect) {
                    player.sendMessage("\u00A75No unbound node remains in the Nexus.");
                }
                return;
            }

            if (bindingSlot >= 0 && !validateNewBinding(player, bindingSlot, mat)) return;
            int amount = clicked.getAmount();
            int requested = plugin.getNexusAcceptedDepositAmount(uuid, mat, amount);
            var transfer = plugin.getStorageManager().transfer(uuid, mat.name(), requested, bindingSlot,
                "inventory slot " + event.getSlot() + " offer", accepted -> {
                    player.getInventory().setItem(event.getSlot(), remainder(clicked, accepted));
                    return accepted;
                });
            if (showTransferUnavailable(player, transfer)) return;
            if (transfer.accepted() == 0) {
                player.sendMessage("\u00A77That node is full.");
                if (bindingSlot >= 0) refreshNexus(player, view);
                return;
            }

            if (bindingSlot >= 0) {
                NexusSounds.playNexusBind(player);
            } else {
                NexusSounds.playNexusOffer(player);
            }

            if (transfer.accepted() < amount) {
                player.sendMessage("\u00A77That node is full.");
            }

            refreshNexus(player, view);
        }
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

    private void handleTrashFilterInventoryClick(InventoryClickEvent event, Player player, VoidFilterView filter) {
        InventoryView view = event.getView();
        int rawSlot = event.getRawSlot();
        ItemStack cursor = event.getCursor();
        if (rawSlot == TRASH_FILTER_BACK_SLOT) {
            if (isEmpty(cursor)) {
                transitionNexusPanel(player, view, () -> openPersonalNexus(player, filter.withdrawing));
            }
            return;
        }

        if (!plugin.canUseVoidFilter(player)) return;

        UUID playerId = player.getUniqueId();
        StorageManager storage = plugin.getStorageManager();
        if (storage.isTrashFilterWritePending(playerId)) {
            player.sendMessage("\u00A77A Void Filter edit is still saving.");
            return;
        }
        var current = storage.getTrashFilterEntry(playerId, rawSlot);
        if (isEmpty(cursor)) {
            if (current == null) return;
            ItemStack sample = current.sample();
            if (sample != null && getInventoryCapacity(player, sample) < sample.getAmount()) {
                player.sendMessage("\u00A77Make room in your inventory to remove this Void Filter entry.");
                return;
            }
            queueTrashFilterEdit(player, view, rawSlot, current, null);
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
            player.sendMessage("\u00A75This item differs from the saved sample. Choose another slot.");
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
        queueTrashFilterEdit(player, view, rawSlot, current, cursor.clone());
    }

    private void queueTrashFilterEdit(Player player, InventoryView view, int slot, StorageManager.TrashFilterEntry expected,
                                      ItemStack offered) {
        StorageManager storage = plugin.getStorageManager();
        UUID playerId = player.getUniqueId();
        ItemStack sample = offered == null ? null : offered.clone();
        ItemStack remaining = offered == null ? null : remainder(offered, 1);
        ItemStack returned = offered == null ? expected.sample() : null;
        if (sample != null) {
            sample.setAmount(1);
            view.setCursor(remaining);
        }

        // Hold the offered sample while SQL is pending. Nothing in the writer reads Bukkit state.
        var write = storage.changeTrashFilter(playerId, slot, expected, sample,
            callback -> Bukkit.getScheduler().runTask(plugin, callback));
        var sessionCheck = Bukkit.getScheduler().runTaskTimer(plugin, () -> {
            boolean valid = player.isOnline() && !player.isDead() && plugin.getNexusGUI() == this
                && canDispatchPersonal(player, view) && plugin.canUseVoidFilter(player)
                && sameTrashFilterCursor(view.getCursor(), remaining);
            if (!valid || returned != null && getInventoryCapacity(player, returned) < returned.getAmount()) write.cancel();
        }, 1L, 1L);
        write.completion().thenAccept(result -> {
            sessionCheck.cancel();
            if (result == StorageManager.TrashFilterResult.COMMITTED) {
                publishTrashFilterEdit(player, slot, expected, sample, returned);
                return;
            }
            Player online = Bukkit.getPlayer(playerId);
            if (sample != null) {
                if (online == player && !player.isDead() && player.getOpenInventory() == view
                    && sameTrashFilterCursor(view.getCursor(), remaining)) {
                    view.setCursor(offered);
                } else {
                    returnTrashFilterSample(playerId, sample);
                }
            }
            if (online != null) {
                online.sendMessage(result == StorageManager.TrashFilterResult.CANCELLED
                    ? "\u00A77The Void Filter edit was cancelled."
                    : "\u00A77The Void Filter could not save this change. Try again.");
            }
        });
    }

    private static boolean sameTrashFilterCursor(ItemStack current, ItemStack expected) {
        return expected == null ? isEmpty(current) : expected.equals(current);
    }

    private void publishTrashFilterEdit(Player player, int slot, StorageManager.TrashFilterEntry expected,
                                        ItemStack sample, ItemStack returned) {
        UUID playerId = player.getUniqueId();
        Player online = Bukkit.getPlayer(playerId);
        boolean delivered = returned == null || returnTrashFilterSample(playerId, returned);
        if (online == null) return;

        InventoryView current = online.getOpenInventory();
        if (current.getTopInventory().getHolder() instanceof VoidFilterView
            && canDispatchPersonal(online, current) && plugin.canUseVoidFilter(online)) {
            var entry = plugin.getStorageManager().getTrashFilterEntry(playerId, slot);
            current.getTopInventory().setItem(slot, entry == null ? null : buildTrashFilterEntry(entry));
        }

        if (sample != null) {
            online.sendMessage(expected == null
                ? "\u00A75Added 1 × " + prettyName(sample.getType()) + " to the Void Filter."
                : "\u00A75Repaired and activated the Void Filter entry.");
        } else if (returned == null) {
            online.sendMessage("\u00A77Cleared the inactive Void Filter entry.");
        } else if (delivered) {
            online.sendMessage("\u00A77Returned " + returned.getAmount() + " × "
                + prettyName(returned.getType()) + " to your inventory.");
        }
    }

    private boolean returnTrashFilterSample(UUID playerId, ItemStack sample) {
        StorageManager storage = plugin.getStorageManager();
        Player player = Bukkit.getPlayer(playerId);
        if (player == null || player.isDead()) {
            storage.keepTrashFilterReturn(playerId, sample);
            return false;
        }
        var leftovers = player.getInventory().addItem(sample.clone());
        if (leftovers.isEmpty()) return true;
        leftovers.values().forEach(item -> storage.keepTrashFilterReturn(playerId, item));
        player.sendMessage("\u00A77A Void Filter item is waiting. Make room and reopen the filter to collect it.");
        return false;
    }

    private void deliverTrashFilterReturns(Player player) {
        UUID playerId = player.getUniqueId();
        plugin.getStorageManager().takeTrashFilterReturns(playerId).forEach(item -> returnTrashFilterSample(playerId, item));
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
        UUID id = player.getUniqueId();
        Material material = cursor.getType();
        int capacity = plugin.getNexusAcceptedDepositAmount(id, material, offer);
        var transfer = plugin.getStorageManager().transfer(id, material.name(), capacity, bindingSlot, "cursor offer",
            accepted -> {
                event.setCursor(remainder(cursor, accepted));
                return accepted;
            });
        showTransferUnavailable(player, transfer);
        return transfer;
    }

    DurableTransfers.Result withdraw(Player player, Material material, int requested) {
        int capacity = getMaxWithdrawAmount(player, material, requested);
        var transfer = plugin.getStorageManager().transfer(player.getUniqueId(), material.name(), -capacity, -1,
            "inventory withdrawal", accepted -> deliverWithdrawal(player, material, accepted));
        showTransferUnavailable(player, transfer);
        return transfer;
    }

    static int deliverWithdrawal(Player player, Material material, int accepted) {
        var leftovers = player.getInventory().addItem(new ItemStack(material, accepted));
        return accepted - leftovers.values().stream().mapToInt(ItemStack::getAmount).sum();
    }

    static boolean showTransferUnavailable(Player player, DurableTransfers.Result transfer) {
        if (!transfer.unavailableNow()) return false;
        player.sendMessage("\u00A75The Nexus could not record this transfer. Please try again later.");
        return true;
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

        return Math.min(available, getInventoryCapacity(player, new ItemStack(material)));
    }

    private static int getInventoryCapacity(Player player, ItemStack template) {
        int capacity = 0;
        int maxStack = Math.min(template.getMaxStackSize(), player.getInventory().getMaxStackSize());
        for (ItemStack stack : player.getInventory().getStorageContents()) {
            if (stack == null || stack.getType() == Material.AIR) {
                capacity += maxStack;
                continue;
            }
            if (!template.isSimilar(stack)) continue;

            int room = maxStack - stack.getAmount();
            if (room > 0) {
                capacity += room;
            }
        }

        return capacity;
    }

    private int depositMatchingInventoryItems(Player player, Material material, int acceptedAmount) {
        if (player == null || material == null || acceptedAmount <= 0) return 0;

        int remaining = acceptedAmount;
        int removed = 0;
        ItemStack[] contents = player.getInventory().getStorageContents();
        for (int slot = 0; slot < contents.length && remaining > 0; slot++) {
            ItemStack stack = contents[slot];
            if (stack == null || stack.getType() != material || !plugin.isNexusStorableItem(stack)) continue;

            int taken = Math.min(stack.getAmount(), remaining);
            removed += taken;
            remaining -= taken;

            if (taken >= stack.getAmount()) {
                contents[slot] = null;
            } else {
                ItemStack updated = stack.clone();
                updated.setAmount(stack.getAmount() - taken);
                contents[slot] = updated;
            }
        }

        player.getInventory().setStorageContents(contents);
        return removed;
    }

    @EventHandler
    public void onInventoryClose(InventoryCloseEvent event) {
        if (!(event.getPlayer() instanceof Player player)) return;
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

        int slot = event.getRawSlots().iterator().next();
        if (slot >= view.getTopInventory().getSize() - BOTTOM_ROW_SIZE || !hasNormalNexus(player)) return;
        ItemStack stack = event.getOldCursor();
        if (isEmpty(stack) || NexusPlacementListener.isPlacementPreview(stack) || !plugin.canOfferToNexus(player, stack)) return;

        if (editBinding(player, slot, stack.getType())) {
            NexusSounds.playNexusBind(player);
            player.sendMessage("\u00A77Bound " + prettyName(stack.getType()) + " to node " + (slot + 1) + ".");
            refreshNexus(player, view);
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
