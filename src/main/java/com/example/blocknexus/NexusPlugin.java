package com.example.blocknexus;

import net.md_5.bungee.api.ChatMessageType;
import net.md_5.bungee.api.chat.TextComponent;
import org.bukkit.Bukkit;
import org.bukkit.GameMode;
import org.bukkit.Material;
import org.bukkit.NamespacedKey;
import org.bukkit.World;
import org.bukkit.configuration.InvalidConfigurationException;
import org.bukkit.configuration.file.FileConfiguration;
import org.bukkit.entity.Player;
import org.bukkit.inventory.InventoryView;
import org.bukkit.inventory.ItemStack;
import org.bukkit.plugin.java.JavaPlugin;
import org.bukkit.scheduler.BukkitTask;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.function.Supplier;

import static com.example.blocknexus.NexusConfiguration.VOID_FILTER_ENABLED;
import static com.example.blocknexus.NexusConfiguration.isNestedStorageItem;

public class NexusPlugin extends JavaPlugin {
    static final NamespacedKey BASE_CRAFT_RECIPE_KEY = nexusKey("nexus_craft");
    static final NamespacedKey UPGRADE_CRAFT_RECIPE_KEY = nexusKey("nexus_upgrade_diamond_block");
    static final String CRAFT_UPGRADE_SETTINGS = "nexus.upgrades.diamond-block-craft";
    private static NexusPlugin instance;
    private StorageDatabase storageDatabase;
    private StorageManager storageManager;
    private NexusPickupListener pickupListener;
    private TransferOutbox transferOutbox;
    private NexusTrackingManager nexusTrackingManager;
    private NexusModeManager nexusModeManager;
    private JavaNexusPack javaNexusPack;
    private NexusGUI nexusGUI;
    private NexusEnderChest nexusEnderChest;
    private BedrockMenuTransitions bedrockMenuTransitions;
    private NetworkedBinsGUI networkedBinsGUI;
    private PlayerIdentities playerIdentities;
    private final Map<UUID, Set<String>> pendingNetworkDisplays = new HashMap<>();
    private final Map<UUID, InventoryView> pendingPersonalRefreshes = new HashMap<>();
    private BukkitTask networkDisplayTask;
    private long menuRevision;
    private NexusUpgradeListener nexusUpgradeListener;
    private NexusPlacementListener nexusPlacementListener;
    private BedrockNexusAppearance bedrockAppearance;

    private static final long BAR_KEEPALIVE_TICKS = 20L;
    private final Map<UUID, PlacementBar> placementBars = new HashMap<>();
    private final Map<UUID, DepositBar> pendingDeposits = new HashMap<>();
    private final Map<UUID, Map<Material, Integer>> pendingPackNotices = new HashMap<>();
    private final Map<UUID, TextBar> pendingBars = new HashMap<>();

    private record PlacementBar(NexusModeManager.PlacementState state, int balance, long tick) {}
    private record DepositBar(Player player, NexusTrackingManager.TrackingMode mode, String group, String material) {}
    private record TextBar(Player player, String text, boolean feedback) {}
    private volatile NexusConfiguration configuration;

    public ItemStack getPlacementNexusSnapshot(UUID playerId) {
        ItemStack book = placementBook(playerId);
        return book == null ? null : book.clone();
    }

    private ItemStack placementBook(UUID playerId) {
        return nexusPlacementListener == null ? null : nexusPlacementListener.equippedBook(playerId);
    }



    @Override
    public void onEnable() {
        instance = this;
        configuration = new NexusConfiguration(this);
        NexusItem.init(this);
        try {
            configuration.start();
        } catch (IOException | InvalidConfigurationException | RuntimeException failure) {
            reportConfigurationFailure("Could not enable Block Nexus with its configuration", failure);
            getServer().getPluginManager().disablePlugin(this);
            return;
        }

        UUID enderChestReset;
        try {
            this.storageDatabase = new StorageDatabase(this);
            this.transferOutbox = new TransferOutbox(TransferOutbox.directory(getDataFolder().toPath()));
            transferOutbox.acquire();
            enderChestReset = StorageMigration.prepare(this, storageDatabase, transferOutbox);
            this.storageManager = new StorageManager(this, storageDatabase, transferOutbox, new MinecraftSaves(this));
            this.nexusTrackingManager = new NexusTrackingManager(this, storageDatabase, storageManager.databaseWriter());
        } catch (Throwable t) {
            getLogger().severe("Failed to initialize storage; disabling Block Nexus.");
            getLogger().severe("Reason: " + StorageDatabase.startupFailureDetail(t));
            try {
                getServer().getPluginManager().disablePlugin(this);
            } catch (Throwable ignored) {
            }
            return;
        }
        getLogger().info("Using " + storageDatabase.name() + " for Nexus storage.");
        this.nexusModeManager = new NexusModeManager();
        try {
            this.javaNexusPack = JavaNexusPack.install(this);
        } catch (IOException | IllegalArgumentException e) {
            getLogger().warning("Could not set up the Java Nexus resource pack: " + e.getMessage());
        }
        BedrockPlayerDetector.install(this);
        this.bedrockAppearance = BedrockNexusAppearance.install(this);

        // Create and register GUI listener
        getServer().getPluginManager().registerEvents(configuration.linkedWorlds(), this);
        this.nexusEnderChest = new NexusEnderChest(getLogger(), enderChestReset);
        getServer().getPluginManager().registerEvents(this.nexusEnderChest, this);
        this.bedrockMenuTransitions = new BedrockMenuTransitions(this);
        getServer().getPluginManager().registerEvents(this.bedrockMenuTransitions, this);
        this.nexusGUI = new NexusGUI(this);
        getServer().getPluginManager().registerEvents(this.nexusGUI, this);
        this.playerIdentities = new PlayerIdentities(getServer());
        getServer().getPluginManager().registerEvents(this.playerIdentities, this);
        this.networkedBinsGUI = new NetworkedBinsGUI(this);
        getServer().getPluginManager().registerEvents(this.networkedBinsGUI, this);
        pickupListener = new NexusPickupListener(this);
        pickupListener.register();
        getServer().getPluginManager().registerEvents(new NexusItemNormalizeListener(this), this);

        this.nexusUpgradeListener = new NexusUpgradeListener(this);
        getServer().getPluginManager().registerEvents(this.nexusUpgradeListener, this);

        this.nexusPlacementListener = new NexusPlacementListener(this);
        getServer().getPluginManager().registerEvents(this.nexusPlacementListener, this);
        this.nexusPlacementListener.start();

        // Optional: Paper-only middle-click pick-block hook (registered via reflection)
        new NexusPickerToolListener(this);




        NexusCommand nexusCommand = new NexusCommand();
        getCommand("nexus").setExecutor(nexusCommand);
        getCommand("nexus").setTabCompleter(nexusCommand);

        NexusAdminCommand nexusAdminCommand = new NexusAdminCommand(this);
        getCommand("nexusadmin").setExecutor(nexusAdminCommand);
        getCommand("nexusadmin").setTabCompleter(nexusAdminCommand);
    }

    static NamespacedKey nexusKey(String key) {
        // Item tags and discovered recipes are saved under this namespace in existing worlds.
        return NamespacedKey.fromString("blocknexus:" + key);
    }

    @Override
    public FileConfiguration getConfig() {
        FileConfiguration yaml = configuration == null ? null : configuration.activeYaml();
        return yaml == null ? super.getConfig() : yaml;
    }

    NexusTrackingManager.TrackingMode configuredTrackingMode() {
        return configuration.settings().mode();
    }

    public synchronized boolean reloadAll() {
        boolean storageChanged;
        try {
            storageChanged = configuration.reload(storageDatabase);
        } catch (IOException | InvalidConfigurationException | RuntimeException failure) {
            reportConfigurationFailure("Reload failed", failure);
            return false;
        }

        reloadGui();
        for (Player player : getServer().getOnlinePlayers()) {
            try {
                refreshReloadedPlayer(player);
            } catch (RuntimeException failure) {
                getLogger().warning("Could not refresh the Nexus for " + player.getName()
                    + ": " + NexusConfiguration.failureDetail(failure));
            }
        }
        if (storageChanged) {
            getLogger().warning("Database settings changed. Restart the server to apply them.");
        }
        return true;
    }

    private void reportConfigurationFailure(String operation, Exception failure) {
        getLogger().severe(operation + ": " + NexusConfiguration.failureDetail(failure));
        for (Throwable rollbackFailure : failure.getSuppressed()) {
            getLogger().severe("Recipe rollback failed: " + NexusConfiguration.failureDetail(rollbackFailure));
        }
    }

    private void refreshReloadedPlayer(Player player) {
        syncNexusItemsToStoredSlots(player, getWorldGroupName(player));
        // Let the placement tick observe the native result before reconciling a captured use.
        if (nexusPlacementListener.hasPendingUse(player)) return;

        UUID id = player.getUniqueId();
        if (nexusModeManager.isPlacementModeEnabled(id)) nexusPlacementListener.refresh(player, false);
        if (bedrockAppearance != null) bedrockAppearance.request(player);
    }

    private synchronized boolean editWorldPolicy(Supplier<NexusConfiguration.WorldEdit> edit) {
        NexusConfiguration.WorldPolicy previous = configuration.worldPolicy();
        NexusConfiguration.WorldEdit result = edit.get();
        if (result == NexusConfiguration.WorldEdit.SAVED) syncOnlineNexusCapacity(previous);
        return result != NexusConfiguration.WorldEdit.REJECTED;
    }

    public List<String> getConfiguredWorldGroupNames() {
        return configuration.getConfiguredWorldGroupNames();
    }

    public List<String> getWorldsForWorldGroup(String worldGroup) {
        return configuration.getWorldsForWorldGroup(worldGroup);
    }

    public Map<String, Boolean> getWorldGroupPermissions(String worldGroup) {
        return configuration.getWorldGroupPermissions(worldGroup);
    }

    public boolean hasWorldGroup(String worldGroup) {
        return resolveAdminWorldGroup(worldGroup) != null;
    }

    public boolean createWorldGroup(String worldGroup) {
        return editWorldPolicy(() -> configuration.createWorldGroup(worldGroup));
    }

    public boolean deleteWorldGroup(String worldGroup) {
        return editWorldPolicy(() -> configuration.deleteWorldGroup(worldGroup));
    }

    public boolean setDefaultWorldGroupName(String worldGroup) {
        return editWorldPolicy(() -> configuration.setDefaultWorldGroupName(worldGroup));
    }

    public boolean assignWorldToWorldGroup(String worldName, String worldGroup) {
        return editWorldPolicy(() -> configuration.assignWorldToWorldGroup(worldName, worldGroup));
    }

    public boolean clearWorldFromWorldGroups(String worldName) {
        return editWorldPolicy(() -> configuration.clearWorldFromWorldGroups(worldName));
    }

    public boolean setWorldGroupFeature(String worldGroup, String feature, boolean allowed) {
        return editWorldPolicy(() -> configuration.setWorldGroupFeature(worldGroup, feature, allowed));
    }

    public boolean isKnownWorldGroupFeature(String feature) {
        return configuration.isKnownWorldGroupFeature(feature);
    }

    public List<String> getKnownWorldGroupFeatures() {
        return configuration.getKnownWorldGroupFeatures();
    }

    @Override
    public void onDisable() {
        if (nexusGUI != null) nexusGUI.cancelMenuTransfers();
        pendingPackNotices.clear();
        try {
            if (nexusUpgradeListener != null) nexusUpgradeListener.finishPendingUpgrades();
            if (javaNexusPack != null) javaNexusPack.close();
            if (nexusPlacementListener != null) {
                nexusPlacementListener.finishUnspawnedDrops();
                for (Player player : getServer().getOnlinePlayers()) {
                    try {
                        if (nexusModeManager.isPlacementModeEnabled(player.getUniqueId())) disablePlacementMode(player);
                        else nexusPlacementListener.restore(player);
                    } catch (RuntimeException failure) {
                        getLogger().warning("Could not restore the Nexus projection for " + player.getUniqueId()
                            + ": " + failure.getMessage());
                    }
                }
            }
        } finally {
            placementBars.clear();
            clearBarQueue();
            if (bedrockAppearance != null) bedrockAppearance.shutdown();
            BedrockPlayerDetector.clear();
            cancelMenuDisplayUpdates();
            if (bedrockMenuTransitions != null) bedrockMenuTransitions.cancelAll();
            if (this.storageManager != null) {
                this.storageManager.close();
            } else if (transferOutbox != null) {
                try {
                    transferOutbox.close();
                } catch (IOException failure) {
                    getLogger().warning("Could not close the Nexus transfer outbox: " + failure.getMessage());
                }
            }
        }
    }

    boolean isHoldingNexus(Player player) {
        var inventory = player.getInventory();
        return NexusItem.isNexusItem(inventory.getItemInMainHand())
            || NexusItem.isNexusItem(inventory.getItemInOffHand())
            || isHoldingPlacementBlock(player);
    }

    boolean isHoldingPlacementBlock(Player player) {
        return nexusPlacementListener != null && nexusPlacementListener.isHoldingBlock(player);
    }

    public void showPlacementActionBar(Player player) {
        if (player != null && nexusPlacementListener != null) nexusPlacementListener.requestRefresh(player.getUniqueId());
    }

    public void onStorageAmountChanged(UUID playerId, String materialName, int delta) {
        onStorageAmountChanged(playerId, null, materialName, delta);
    }

    synchronized void onStorageAmountChanged(UUID playerId, String worldGroup, String materialName, int delta) {
        if (!isEnabled() || playerId == null || materialName == null || delta <= 0) return;
        Player player = getServer().getPlayer(playerId);
        if (player != null) pendingDeposits.put(playerId, new DepositBar(player, configuredTrackingMode(), worldGroup, materialName));
    }

    public void showCullActionBar(Player player, Material material, int amount) {
        if (player == null || material == null || amount <= 0) return;
        queueBar(player, "\u00A75Nexus \u00A77[\u00A7f" + NexusGUI.prettyName(material) + "\u00A77] \u00A75released " + amount + " excess blocks", true);
    }

    void updatePlacementBar(Player player, NexusModeManager.PlacementState state, int balance, long tick) {
        UUID id = player.getUniqueId();
        if (!isHoldingNexus(player)) {
            if (placementBars.remove(id) != null) queueBar(player, "", false);
            return;
        }
        PlacementBar previous = placementBars.get(id);
        if (previous != null && state.equals(previous.state()) && balance == previous.balance()
            && tick - previous.tick() < BAR_KEEPALIVE_TICKS) return;

        placementBars.put(id, new PlacementBar(state, balance, tick));
        String message = state.gameMode() == GameMode.CREATIVE
            ? placementActionBarPrefix(state.material()) + "\u00A7bUnlimited"
            : buildPlacementActionBarMessage(state.material(), balance);
        queueBar(player, message, false);
    }

    private synchronized void queueBar(Player player, String message, boolean feedback) {
        if (!isEnabled()) return;
        UUID id = player.getUniqueId();
        TextBar current = pendingBars.get(id);
        if (feedback || current == null || !current.feedback()) {
            pendingBars.put(id, new TextBar(player, message, feedback));
        }
    }

    void flushProjectionPresentation(long tick) {
        if (bedrockAppearance != null) bedrockAppearance.flush(tick);

        Map<UUID, TextBar> explicit;
        Map<UUID, DepositBar> deposits;
        synchronized (this) {
            if (pendingBars.isEmpty() && pendingDeposits.isEmpty()) return;
            explicit = new HashMap<>(pendingBars);
            deposits = new HashMap<>(pendingDeposits);
            clearBarQueue();
        }
        explicit.forEach((id, bar) -> {
            if (getServer().getPlayer(id) == bar.player()) sendActionBar(bar.player(), bar.text());
        });
        deposits.forEach((id, deposit) -> {
            if (explicit.containsKey(id)) return;
            Material selected = nexusModeManager.getPlacementMaterial(id);
            if (selected != null && selected.name().equals(deposit.material())) return;
            Player player = getServer().getPlayer(id);
            if (player != deposit.player() || configuredTrackingMode() != deposit.mode()
                || deposit.group() != null && !deposit.group().equals(getWorldGroupName(player))) return;
            Material material = Material.matchMaterial(deposit.material());
            if (material == null) return;
            int total;
            try {
                total = storageManager.getBinAmount(id, material.name());
            } catch (RuntimeException failure) {
                getLogger().warning("Could not read the Nexus balance for " + id + ": " + failure.getClass().getSimpleName());
                return;
            }
            sendActionBar(player, buildPlacementActionBarMessage(material, total));
        });
    }

    private synchronized void clearBarQueue() {
        pendingBars.clear();
        pendingDeposits.clear();
    }

    synchronized void forgetActionBars(UUID id) {
        placementBars.remove(id);
        pendingBars.remove(id);
        pendingDeposits.remove(id);
    }

    public NexusModeManager.PlacementState getValidatedPlacementState(org.bukkit.entity.Player player) {
        if (player == null || nexusModeManager == null) return null;
        java.util.UUID playerId = player.getUniqueId();
        if (playerId == null) return null;

        NexusModeManager.PlacementState state = nexusModeManager.getPlacementState(playerId);
        if (state == null) return null;
        return canArmPlacement(player) && state.equals(resolvePlacementState(player, state.material())) ? state : null;
    }

    private void revalidatePlacement(Player player) {
        if (nexusModeManager.isPlacementModeEnabled(player.getUniqueId()) && !nexusPlacementListener.hasPendingUse(player)
            && getValidatedPlacementState(player) == null) disablePlacementMode(player);
    }

    private boolean canArmPlacement(Player player) {
        return player.getGameMode() != GameMode.SPECTATOR && player.hasPermission("blocknexus.use")
            && player.hasPermission("blocknexus.place") && isWorldGroupPlacementAllowed(player);
    }

    private NexusModeManager.PlacementState resolvePlacementState(Player player, Material material) {
        UUID playerId = player.getUniqueId();
        String group = getWorldGroupName(player);
        var mode = configuredTrackingMode();
        if (!isPlacementNodeTracked(playerId, material, group, mode)) return null;
        return new NexusModeManager.PlacementState(material, player.getWorld().getUID(), player.getGameMode(),
            storageManager.placementLedger(playerId, group, mode, material));
    }

    private boolean isPlacementNodeTracked(UUID player, Material material, String group,
                                           NexusTrackingManager.TrackingMode mode) {
        if (mode == NexusTrackingManager.TrackingMode.SERVER) return isPersonalServerBinMaterial(material);
        return nexusTrackingManager.hasPlayerBinding(group, player, material, unlockedNodes(group, player));
    }

    NexusCapacity nodeCapacity() {
        var settings = activeSettings();
        return settings == null ? NexusCapacity.from(getConfig()) : settings.capacity();
    }

    int unlockedNodes(String group, UUID playerId) {
        return nodeCapacity().unlocked(storageManager == null ? 0 : storageManager.getUpgradedSlots(group, playerId));
    }

    int unlockedNodes(Player player) {
        return unlockedNodes(getWorldGroupName(player), player.getUniqueId());
    }

    public int getPlacementStoredAmount(org.bukkit.entity.Player player, NexusModeManager.PlacementState state) {
        if (player == null || state == null) return 0;
        return Math.max(0, storageManager.placementAmount(player.getUniqueId(), state.ledger()));
    }

    private static String buildPlacementActionBarMessage(Material selected, int stored) {
        return placementActionBarPrefix(selected) + formatBlockCount(stored);
    }

    private static String placementActionBarPrefix(Material selected) {
        return "\u00A7dNexus \u00A77[\u00A7f" + NexusGUI.prettyName(selected) + "\u00A77] ";
    }

    private static String formatBlockCount(int count) {
        return "\u00A7b" + count + (count == 1 ? "\u00A77 block" : "\u00A77 blocks");
    }

    void sendActionBar(Player player, String message) {
        if (player != null) {
            player.spigot().sendMessage(ChatMessageType.ACTION_BAR, TextComponent.fromLegacyText(message == null ? "" : message));
        }
    }

    int worldSaveIntervalTicks() {
        return configuration.settings().worldSaveIntervalTicks();
    }

    int menuTransfersPerTick() {
        return configuration.settings().menuTransfersPerTick();
    }

    int menuTransferBudgetMillis() {
        return configuration.settings().menuTransferBudgetMillis();
    }

    long menuRevision() {
        return menuRevision;
    }

    public boolean reloadGui() {
        menuRevision++;
        if (nexusGUI != null) nexusGUI.cancelMenuTransfers();
        bedrockMenuTransitions.cancelAll();
        for (Player player : getServer().getOnlinePlayers()) {
            var view = player.getOpenInventory();
            if (NexusGUI.hasNodeLayout(view) || NetworkedBinsGUI.ownsView(view)
                || view.getTopInventory().getHolder() instanceof NexusAdminInventoryHolder) {
                try {
                    player.closeInventory();
                } catch (RuntimeException failure) {
                    getLogger().warning("Could not close the outdated Nexus view for " + player.getName()
                        + ": " + failure.getMessage());
                }
            }
        }
        return true;
    }

    public void applyPlacementGlint(Player player, boolean enabled) {
        boolean bedrock = BedrockPlayerDetector.isBedrockPlayer(player);
        var inv = player.getInventory();
        ItemStack[] contents = inv.getContents();
        for (int slot = 0; slot < contents.length; slot++) {
            var book = contents[slot];
            if (!NexusItem.isNexusItem(book)) continue;
            boolean changed = NexusItem.setGlint(book, enabled);
            changed |= BedrockNexusAppearance.setAttunement(book, enabled && bedrock);
            if (!enabled) {
                var meta = book.getItemMeta();
                if (NexusItem.applyCurrentAppearance(meta)) {
                    book.setItemMeta(meta);
                    changed = true;
                }
            }
            if (changed) inv.setItem(slot, book);
        }
    }

    public static NexusPlugin getInstance() {
        return instance;
    }

    public StorageManager getStorageManager() {
        return storageManager;
    }

    public NexusModeManager getNexusModeManager() {
        return nexusModeManager;
    }


    public NexusTrackingManager getNexusTrackingManager() {
        return nexusTrackingManager;
    }

    public boolean isNexusBlockMaterial(Material material) {
        if (material == null) return false;
        if (isNestedStorageItem(material)) return false;
        if (isBlacklistedFromNexusStorage(material)) return false;
        return material != Material.AIR
            && material != Material.CAVE_AIR
            && material != Material.VOID_AIR;
    }

    public boolean isNexusStorableMaterial(Material material) {
        return material != null && NexusConfiguration.isNexusStorableMaterial(material, configuration.settings().blacklist());
    }

    public boolean isNexusStorableItem(ItemStack stack) {
        // Withdrawals reconstruct the default stack for this material. isSimilar compares
        // item state while ignoring the amount, which is the only other value we persist.
        return stack != null && stack.getAmount() > 0 && isNexusStorableMaterial(stack.getType())
            && new ItemStack(stack.getType()).isSimilar(stack);
    }

    boolean canOfferToNexus(Player player, ItemStack stack) {
        if (isNexusStorableItem(stack)) return true;
        Material material = stack == null ? null : stack.getType();
        String reason;
        if (NexusItem.isNexusItem(stack)) {
            reason = "The Nexus will not take the Nexus.";
        } else if (isNestedStorageItem(material) || isBlacklistedFromNexusStorage(material)) {
            reason = getNexusStorageRejectMessage(material);
        } else {
            reason = "Only unmodified blocks can be stored in the Nexus.";
        }
        player.sendMessage("\u00A75" + reason);
        return false;
    }

    public String getNexusStorageRejectMessage(Material material) {
        if (isNestedStorageItem(material)) {
            return "A mystical force prevents the Nexus from swallowing items that carry their own spaces within.";
        }
        if (isBlacklistedFromNexusStorage(material)) {
            return "A mystical force prevents the Nexus from storing this item.";
        }
        return "That item cannot be stored in the Nexus.";
    }

    private boolean isBlacklistedFromNexusStorage(Material material) {
        return configuration.settings().blacklist().contains(material);
    }

    public List<String> getServerBinMaterialNames() {
        return configuration.settings().serverNodes().values().stream().map(Material::name).toList();
    }

    public Map<Integer, Material> getServerBinMaterialMap() {
        return new LinkedHashMap<>(configuration.settings().serverNodes());
    }

    Map<Integer, Material> getPersonalServerBinMaterialMap() {
        return configuration.settings().serverNodes();
    }

    Map<Integer, Material> getPlayerFallbackNodeMaterials() {
        return configuration.settings().playerFallbackNodes();
    }

    boolean isPersonalServerBinMaterial(Material material) {
        return material != null && configuration.settings().serverMaterials().contains(material);
    }

    public Set<Material> getServerBinMaterials() {
        return new LinkedHashSet<>(configuration.settings().serverNodes().values());
    }

    public String getDefaultWorldGroupName() {
        return configuration.worldPolicy().defaultGroup();
    }

    record AdminScope(String worldGroup, NexusTrackingManager.TrackingMode mode) {
        String description() {
            return "world group " + worldGroup + ", " + mode.name().toLowerCase(Locale.ROOT) + " ledger";
        }

        String arguments() {
            return worldGroup + " " + mode.name().toLowerCase(Locale.ROOT);
        }
    }

    String resolveAdminWorldGroup(String name) {
        return configuration.worldPolicy().resolve(name);
    }

    AdminScope activeAdminScope(Player target) {
        return new AdminScope(getWorldGroupName(target), NexusTrackingManager.resolveTrackingMode(this));
    }

    public String getWorldGroupName(UUID playerId) {
        Player player = playerId == null ? null : getServer().getPlayer(playerId);
        return getWorldGroupName(player);
    }

    public String getWorldGroupName(Player player) {
        return getWorldGroup(player == null ? null : player.getWorld());
    }

    String getWorldGroup(World world) {
        return configuration.getWorldGroup(world, configuration.worldPolicy());
    }

    List<String> getLinkedDimensions(String group) {
        return configuration.getLinkedDimensions(group);
    }

    World getEnderChestUnlockWorld(World world) {
        return getEnderChestAnchor(world).loadedWorld();
    }

    NexusConfiguration.EnderChestAnchor getEnderChestAnchor(World world) {
        return configuration.getEnderChestAnchor(world);
    }

    public boolean isWorldGroupUseAllowed(Player player) {
        return worldPermissions(player).getOrDefault("use", false);
    }

    public boolean isWorldGroupPlacementAllowed(Player player) {
        return worldAllows(player, "place");
    }

    public boolean isWorldGroupAutodepositAllowed(Player player) {
        return worldAllows(player, "autodeposit");
    }

    boolean canUseVoidFilter(Player player) {
        var settings = activeSettings();
        boolean enabled = settings == null ? getConfig().getBoolean(VOID_FILTER_ENABLED) : settings.voidFilter();
        return enabled && player.hasPermission("blocknexus.use") && player.hasPermission("blocknexus.void-filter")
            && worldAllows(player, "void-filter");
    }

    static boolean isVoidFilterMaterial(Material material) {
        if (!material.isItem() || material.isAir() || material == Material.ENDER_CHEST
            || org.bukkit.Tag.SHULKER_BOXES.isTagged(material)) return false;
        String name = material.name();
        return !"BUNDLE".equals(name) && !name.endsWith("_BUNDLE");
    }

    public boolean isWorldGroupCullAllowed(Player player) {
        return worldAllows(player, "cull");
    }

    public boolean isWorldGroupLeaderboardAllowed(Player player) {
        return worldPermissions(player).getOrDefault("leaderboard", false);
    }

    public boolean isWorldGroupUpgradeAllowed(Player player) {
        return worldAllows(player, "upgrade");
    }

    public boolean isWorldGroupDiamondUpgradeAllowed(Player player) {
        var permissions = worldPermissions(player);
        return permissions.getOrDefault("use", false) && permissions.getOrDefault("upgrade", false)
            && permissions.getOrDefault("upgrade-diamond", false);
    }

    private boolean worldAllows(Player player, String feature) {
        var permissions = worldPermissions(player);
        return permissions.getOrDefault("use", false) && permissions.getOrDefault(feature, false);
    }

    private Map<String, Boolean> worldPermissions(Player player) {
        return configuration == null ? Map.of() : configuration.worldPermissions(player);
    }

    private NexusConfiguration.Settings activeSettings() {
        return configuration == null ? null : configuration.activeSettings();
    }

    public int getNexusItemMax() {
        var settings = activeSettings();
        if (settings != null) return settings.blocksPerBin();
        int configured = getConfig().getInt("nexus.blocks-per-bin", -1);
        return configured <= 0 ? -1 : configured;
    }

    public int getNexusAcceptedDepositAmount(UUID playerId, Material material, int requestedAmount) {
        if (playerId == null || material == null || requestedAmount <= 0) return 0;

        int stored = 0;
        try {
            if (storageManager != null) {
                stored = storageManager.getAmount(playerId, material.name());
            }
        } catch (Throwable ignored) {
        }

        return acceptedDepositAmount(stored, requestedAmount);
    }

    private int acceptedDepositAmount(int stored, int requestedAmount) {
        int maximum = getNexusItemMax();
        if (maximum <= 0) maximum = Integer.MAX_VALUE;
        long remainingCapacity = Math.max(0, (long) maximum - stored);
        return (int) Math.min(requestedAmount, remainingCapacity);
    }

    public void enablePlacementMode(Player player, Material material) {
        tryEnablePlacementMode(player, material);
    }

    boolean tryEnablePlacementMode(Player player, Material material) {
        if (player == null || !NexusPlacementListener.isPlacementMaterial(material)) return false;

        if (!canArmPlacement(player) || nexusPlacementListener.hasPendingDelivery(player)) return false;
        var state = resolvePlacementState(player, material);
        if (state == null) return false;
        settleBinUse(player, state.ledger().bin());
        if (state.gameMode() != GameMode.CREATIVE) {
            absorbLoosePlacementBlocks(player, state);
            if (getPlacementStoredAmount(player, state) <= 0) return false;
        }
        nexusModeManager.armPlacement(player.getUniqueId(), state);
        applyPlacementGlint(player, true);
        nexusPlacementListener.refresh(player, true);
        if (!state.equals(getValidatedPlacementState(player))) return false;

        return true;
    }

    public void disablePlacementMode(org.bukkit.entity.Player player) {
        disablePlacementMode(player, null);
    }

    void disablePlacementMode(Player player, Material depletedMaterial) {
        if (player == null) return;
        java.util.UUID playerId = player.getUniqueId();
        nexusModeManager.clearPlacementMode(playerId);

        placementBars.remove(playerId);
        nexusPlacementListener.restore(player);
        applyPlacementGlint(player, false);

        queueBar(player, depletedMaterial == null ? "" : buildPlacementActionBarMessage(depletedMaterial, 0), false);
        if (bedrockAppearance != null) bedrockAppearance.request(player);
    }

    /**
     * Optional SmartPack hook. Each slot offers only the newly crafted portion of a
     * plain stack. Packed items are inventory transfers, never ground-item voids.
     */
    public void absorbPackedBlocks(Player player, Material material, int[] produced) {
        if (!Bukkit.isPrimaryThread() || !isEnabled() || !player.isOnline()
            || player.getGameMode() == GameMode.CREATIVE || player.getGameMode() == GameMode.SPECTATOR
            || !isNexusStorableMaterial(material) || !pickupListener.canAutoDeposit(player, material)) return;

        var inventory = player.getInventory();
        if (produced.length != inventory.getStorageContents().length) return;
        int offered = 0;
        for (int amount : produced) {
            if (amount < 0 || amount > material.getMaxStackSize()) return;
            offered += amount;
        }
        UUID uuid = player.getUniqueId();
        int requested = getNexusAcceptedDepositAmount(uuid, material, offered);
        if (requested <= 0) return;
        var transfer = storageManager.transfer(player, material.name(), requested, -1, "SmartPack inventory absorption", accepted -> {
            int remaining = accepted;
            for (int slot = 0; slot < produced.length && remaining > 0; slot++) {
                if (produced[slot] == 0) continue;
                ItemStack stack = inventory.getItem(slot);
                if (stack == null || stack.getType() != material || stack.getAmount() < produced[slot]
                    || !isNexusStorableItem(stack)) continue;
                int take = Math.min(remaining, produced[slot]);
                ItemStack leftover = stack.clone();
                leftover.setAmount(stack.getAmount() - take);
                inventory.setItem(slot, leftover.getAmount() == 0 ? null : leftover);
                remaining -= take;
            }
            return accepted - remaining;
        });
        if (transfer.accepted() > 0) queuePackNotice(player, material, transfer.accepted());
    }

    private void queuePackNotice(Player player, Material material, int accepted) {
        // SmartPack offers one material at a time in the same tick. Report the whole run once.
        UUID id = player.getUniqueId();
        var amounts = pendingPackNotices.computeIfAbsent(id, key -> new LinkedHashMap<>());
        boolean first = amounts.isEmpty();
        amounts.merge(material, accepted, Integer::sum);
        if (!first) return;
        getServer().getScheduler().runTask(this, () -> {
            pendingPackNotices.remove(id);
            if (getServer().getPlayer(id) != player) return;
            int total = amounts.values().stream().mapToInt(Integer::intValue).sum();
            List<String> items = new ArrayList<>();
            amounts.forEach((type, count) -> items.add("\u00A7b" + count + " × \u00A7f" + NexusGUI.prettyName(type)));
            String summary = amounts.size() > 1 ? "\u00A7b" + total + " \u00A77blocks — " : "";
            player.sendMessage("\u00A75The Nexus \u00A77draws in " + summary + String.join("\u00A77, ", items) + "\u00A77.");
        });
    }

    private void absorbLoosePlacementBlocks(Player player, NexusModeManager.PlacementState state) {
        Material material = state.material();
        if (!isNexusStorableMaterial(material)) return;

        UUID playerId = player.getUniqueId();
        var inventory = player.getInventory();
        ItemStack[] contents = inventory.getStorageContents();
        ItemStack offhand = inventory.getItemInOffHand();
        int offered = offhand.getType() == material && isNexusStorableItem(offhand) ? offhand.getAmount() : 0;
        for (ItemStack stack : contents) {
            if (stack != null && stack.getType() == material && isNexusStorableItem(stack)) offered += stack.getAmount();
        }
        var bin = state.ledger().bin();
        int requested = acceptedDepositAmount(storageManager.getAmount(bin.mode(), bin.worldGroup(), playerId, bin.material()), offered);
        storageManager.transfer(player, bin, requested, -1, "placement inventory absorption",
            accepted -> removeLoosePlacementBlocks(inventory, contents, material, accepted));
    }

    private int removeLoosePlacementBlocks(org.bukkit.inventory.PlayerInventory inventory, ItemStack[] contents,
                                           Material material, int accepted) {
        int remaining = accepted;
        // Visit the hotbar and storage first, then the offhand. Leave equipped armor alone.
        for (int slot = 0; slot <= contents.length && remaining > 0; slot++) {
            boolean offhand = slot == contents.length;
            ItemStack stack = offhand ? inventory.getItemInOffHand() : contents[slot];
            if (stack == null || stack.getType() != material || !isNexusStorableItem(stack)) continue;

            int take = Math.min(stack.getAmount(), remaining);
            ItemStack leftover = null;
            if (take < stack.getAmount()) {
                leftover = stack.clone();
                leftover.setAmount(stack.getAmount() - take);
            }
            if (offhand) {
                inventory.setItemInOffHand(leftover);
            } else {
                inventory.setItem(slot, leftover);
            }
            remaining -= take;
        }

        return accepted - remaining;
    }

    boolean scheduleDatabaseReset(boolean schedule) throws IOException, InvalidConfigurationException {
        if (schedule && !storageDatabase.matchesConfiguration(getConfig())) {
            throw new IOException("Restore the active database settings before scheduling a reset.");
        }
        return StorageMigration.scheduleReset(this, storageDatabase, schedule);
    }

    PlayerIdentities playerIdentities() {
        return playerIdentities;
    }

    NetworkedBinsGUI getNetworkedBinsGUI() {
        return networkedBinsGUI;
    }

    void settleBinUse(Player player, Material material) {
        if (material != null) settleBinUse(player, storageManager.networkBin(player.getUniqueId(), material.name()));
    }

    void settleBinUse(Player player, NetworkedBins.Bin bin) {
        UUID id = player.getUniqueId();
        nexusPlacementListener.settleBinUse(player, bin);
        for (UUID member : storageManager.networkedBins().members(id, bin)) {
            if (id.equals(member)) continue;
            Player online = getServer().getPlayer(member);
            if (online != null) nexusPlacementListener.settleBinUse(online, bin);
        }
    }

    synchronized void updateNetworkedBinDisplays(Collection<UUID> members, String material) {
        if (!isEnabled() || members.isEmpty()) return;
        for (UUID member : members) {
            pendingNetworkDisplays.computeIfAbsent(member, ignored -> new HashSet<>()).add(material);
            if (nexusPlacementListener != null) nexusPlacementListener.dirtyBalance(member, material);
        }
        scheduleMenuDisplayUpdate();
    }

    synchronized void queuePersonalMenuRefresh(UUID player, InventoryView source) {
        if (!isEnabled()) return;
        pendingPersonalRefreshes.put(player, source);
        scheduleMenuDisplayUpdate();
    }

    private void scheduleMenuDisplayUpdate() {
        if (networkDisplayTask == null) {
            networkDisplayTask = getServer().getScheduler().runTask(this, this::flushMenuDisplayUpdates);
        }
    }

    private void flushMenuDisplayUpdates() {
        Map<UUID, Set<String>> balances;
        Map<UUID, InventoryView> refreshes;
        synchronized (this) {
            networkDisplayTask = null;
            balances = new HashMap<>(pendingNetworkDisplays);
            refreshes = new HashMap<>(pendingPersonalRefreshes);
            pendingNetworkDisplays.clear();
            pendingPersonalRefreshes.clear();
        }

        var viewers = new HashSet<>(balances.keySet());
        viewers.addAll(refreshes.keySet());
        for (UUID id : viewers) {
            Player player = getServer().getPlayer(id);
            if (player == null) continue;
            var materials = balances.getOrDefault(id, Set.of());
            InventoryView refresh = refreshes.get(id);
            if (refresh != null && player.getOpenInventory() == refresh) {
                nexusGUI.refreshOpenPersonalMenu(player, refresh);
            } else {
                nexusGUI.updateOpenNetworkedBin(player, materials);
            }
            if (!materials.isEmpty()) networkedBinsGUI.updateOpenMemberBalances(player, materials);
        }
    }

    private synchronized void cancelMenuDisplayUpdates() {
        if (networkDisplayTask != null) networkDisplayTask.cancel();
        networkDisplayTask = null;
        pendingNetworkDisplays.clear();
        pendingPersonalRefreshes.clear();
    }

    NexusEnderChest getNexusEnderChest() {
        return nexusEnderChest;
    }

    BedrockMenuTransitions getBedrockMenuTransitions() {
        return bedrockMenuTransitions;
    }

    public NexusGUI getNexusGUI() {
        return nexusGUI;
    }

    ItemStack createNexusItemFor(UUID playerId) {
        ItemStack nexus = NexusItem.create();
        NexusItem.setSlots(nexus, unlockedNodes(getWorldGroupName(playerId), playerId));
        return nexus;
    }

    /**
     * Syncs the player's Nexus item(s) slot-capacity PDC tag to the persisted unlocked slot count.
     * This is needed when admins change slot availability while a player is online.
     */
    public void syncNexusItemsToStoredSlots(java.util.UUID playerId) {
        Player player = playerId == null ? null : Bukkit.getPlayer(playerId);
        if (player != null) syncNexusItemsToStoredSlots(player, getWorldGroupName(player));
    }

    void syncNexusItemsToStoredSlots(UUID playerId, String worldGroup) {
        Player player = Bukkit.getPlayer(playerId);
        if (player != null && worldGroup.equals(getWorldGroupName(player))) {
            syncNexusItemsToStoredSlots(player, worldGroup);
        }
    }

    void syncNexusItemsToStoredSlots(Player player, String worldGroup) {
        UUID id = player.getUniqueId();
        int desired = unlockedNodes(worldGroup, id);

        // Update the real Nexus while the player is holding the placement block.
        nexusPlacementListener.syncCapacity(player, desired);
        syncNexusInventory(player.getInventory(), desired);
        syncNexusInventory(player.getEnderChest(), desired);
        revalidatePlacement(player);
    }

    private void syncOnlineNexusCapacity(NexusConfiguration.WorldPolicy previous) {
        for (Player player : Bukkit.getOnlinePlayers()) {
            try {
                String group = getWorldGroupName(player);
                if (group.equals(configuration.getWorldGroup(player.getWorld(), previous))) {
                    revalidatePlacement(player);
                } else {
                    syncNexusItemsToStoredSlots(player, group);
                }
            } catch (RuntimeException e) {
                getLogger().warning("Could not refresh Nexus capacity for " + player.getName()
                    + ": " + NexusConfiguration.failureDetail(e));
            }
        }
    }

    private static void syncNexusInventory(org.bukkit.inventory.Inventory inventory, int desired) {
        ItemStack[] items = inventory.getContents();
        for (int slot = 0; slot < items.length; slot++) {
            ItemStack item = items[slot];
            if (NexusItem.syncSlots(item, desired)) inventory.setItem(slot, item);
        }
    }
}
