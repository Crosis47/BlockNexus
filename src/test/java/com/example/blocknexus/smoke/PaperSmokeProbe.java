package com.example.blocknexus.smoke;

import com.example.blocknexus.NexusAdminGuiMode;
import com.example.blocknexus.NexusAdminInventoryHolder;
import com.example.blocknexus.NexusAdminSlotToolMode;
import com.example.blocknexus.NexusGUI;
import com.example.blocknexus.NexusItem;
import com.example.blocknexus.NexusTrackingManager.TrackingMode;
import com.example.blocknexus.NexusPlugin;
import org.bukkit.Bukkit;
import org.bukkit.ChatColor;
import org.bukkit.GameMode;
import org.bukkit.GameEvent;
import org.bukkit.GameRule;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.NamespacedKey;
import org.bukkit.Statistic;
import org.bukkit.World;
import org.bukkit.WorldCreator;
import org.bukkit.WorldType;
import org.bukkit.block.Block;
import org.bukkit.block.BlockFace;
import org.bukkit.command.CommandSender;
import org.bukkit.enchantments.Enchantment;
import org.bukkit.entity.ArmorStand;
import org.bukkit.entity.Item;
import org.bukkit.entity.Player;
import org.bukkit.event.Cancellable;
import org.bukkit.event.EventException;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.HandlerList;
import org.bukkit.event.block.Action;
import org.bukkit.event.block.BlockPlaceEvent;
import org.bukkit.event.Listener;
import org.bukkit.event.entity.EntityPickupItemEvent;
import org.bukkit.event.entity.ItemSpawnEvent;
import org.bukkit.event.entity.PlayerDeathEvent;
import org.bukkit.event.inventory.ClickType;
import org.bukkit.event.inventory.CraftItemEvent;
import org.bukkit.event.inventory.InventoryAction;
import org.bukkit.event.inventory.InventoryClickEvent;
import org.bukkit.event.inventory.InventoryCreativeEvent;
import org.bukkit.event.inventory.InventoryDragEvent;
import org.bukkit.event.inventory.InventoryOpenEvent;
import org.bukkit.event.world.GenericGameEvent;
import org.bukkit.event.inventory.InventoryType;
import org.bukkit.event.player.PlayerChangedWorldEvent;
import org.bukkit.event.player.PlayerGameModeChangeEvent;
import org.bukkit.event.player.PlayerDropItemEvent;
import org.bukkit.event.player.PlayerEvent;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.event.player.PlayerInteractEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.event.player.PlayerPickupItemEvent;
import org.bukkit.event.player.PlayerRespawnEvent;
import org.bukkit.event.player.PlayerStatisticIncrementEvent;
import org.bukkit.inventory.CraftingInventory;
import org.bukkit.inventory.EquipmentSlot;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.InventoryView;
import org.bukkit.inventory.RecipeChoice;
import org.bukkit.inventory.ShapedRecipe;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.persistence.PersistentDataType;
import org.bukkit.permissions.PermissionAttachment;
import org.bukkit.plugin.java.JavaPlugin;
import org.bukkit.scheduler.BukkitTask;
import org.bukkit.util.Vector;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.net.URL;
import java.net.URLClassLoader;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Iterator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.Set;
import java.util.function.BooleanSupplier;
import java.util.stream.Collectors;
import java.util.function.IntUnaryOperator;
import java.util.function.Supplier;
import java.util.logging.Level;

public final class PaperSmokeProbe extends JavaPlugin implements Listener {
    private static final NamespacedKey BASE_RECIPE = NamespacedKey.fromString("blocknexus:nexus_craft");
    private static final NamespacedKey UPGRADE_RECIPE = NamespacedKey.fromString("blocknexus:nexus_upgrade_diamond_block");
    private static final String BUILDERS = "builders";
    private static final Material BLOCK = Material.COBBLESTONE;
    private static final NamespacedKey SAVED = NamespacedKey.fromString("blocknexus:placement_nexus");
    private static final NamespacedKey PREVIEW = NamespacedKey.fromString("blocknexus:placement_preview");
    private static final NamespacedKey DEATH_DROP = NamespacedKey.fromString("blocknexus:placement_death_drop");
    private static final NamespacedKey IDENTITY = NamespacedKey.fromString("blocknexussmoke:identity");
    private static final String DEFERRED_FILTER_SAMPLE = "deferred filter custody";

    private static final String UPGRADE_GROUP = "upgrade-craft-probe";
    private record CraftCase(String name, String gesture, String destination, boolean crafted, int sets) {}

    private CraftCase upgradeCase;
    private int upgradeClicks;
    private int upgradeBefore;
    private Item upgradeDrop;

    private record Pickup(int presented, int remaining, boolean cancelled) {}
    private record FilterCheck(String label, ItemStack stack, int expected, Runnable setup) {
        FilterCheck(String label, ItemStack stack, int expected) {
            this(label, stack, expected, () -> {});
        }
    }

    private final List<Pickup> pickups = new ArrayList<>();
    private final List<Pickup> legacyPickups = new ArrayList<>();
    private NexusPlugin nexus;
    private Player player;
    private InventoryView gestureMenu;
    private int menuMiddleClicks;
    private int creativeReplacements;
    private Location arena;
    private Item ground;
    private boolean vetoPickup;
    private boolean vetoLegacyPickup;
    private final NativePickupHooks nativePickupHooks = new NativePickupHooks();
    private Runnable afterPickupObservation;
    private enum DeathCase {
        NORMAL, KEEP, LATE_KEEP, MONITOR_KEEP, CLEARED_KEEP, REPLACED, CURSOR, EXTERNAL, LATE_EXTERNAL, CANCELLED_PLAYER_DROP,
        CANCELLED_DROP, RETRY, FINISHED
    }

    private DeathCase deathCase;
    private ItemStack externalDrop;
    private int cancelledDrops;
    private int cancelledPlayerDrops;
    private int joins;
    private int originalMaxSlots;
    private String disconnectMerge;
    private Object reconnectInvite;
    private PlacementScopeProbe placementScopeProbe;
    private PickerProbe pickerProbe;

    @Override
    public void onEnable() {
        if (Files.exists(Path.of("expect-invalid-policy"))) {
            run("invalid startup policy", () -> {
                var disabled = Bukkit.getPluginManager().getPlugin("BlockNexus");
                check(disabled != null && !disabled.isEnabled(), "BlockNexus enabled despite invalid world policy");
                check(Bukkit.getRecipe(BASE_RECIPE) == null && Bukkit.getRecipe(UPGRADE_RECIPE) == null,
                    "invalid startup registered Nexus recipes");
                getLogger().info("INVALID_POLICY_STARTUP_PASS");
            });
            return;
        }
        nexus = (NexusPlugin) Bukkit.getPluginManager().getPlugin("BlockNexus");
        check(nexus != null && nexus.isEnabled(), "BlockNexus did not start");
        run("legacy startup", () -> {
            check(nexus.getNexusTrackingManager().getTrackingMode() == TrackingMode.PLAYER, "legacy player startup used the server ledger");
            check(nexus.getConfig().getString("tracking.mode").equals("player"), "legacy startup mode was not persisted");
        });
        run("declared SQLite startup", () -> {
            try (var connection = openStorageConnection();
                 var statement = connection.createStatement();
                 var rows = statement.executeQuery("SELECT 1")) {
                check(connection.getMetaData().getDriverVersion().equals("3.46.0.1"),
                    "BlockNexus did not use its declared SQLite JDBC version");
                check(rows.next() && rows.getInt(1) == 1, "SQLite query failed");
                getLogger().info("DECLARED_SQLITE_STARTUP_PASS");
            } catch (ReflectiveOperationException | java.sql.SQLException e) {
                throw new IllegalStateException("Could not verify declared SQLite startup", e);
            }
        });
        if (Files.exists(Path.of("expect-void-filter-restart"))) {
            run("repaired filter restart", this::checkVoidFilterRestart);
        }
        Bukkit.getPluginManager().registerEvents(this, this);
        Bukkit.getPluginManager().registerEvents(nativePickupHooks, this);
        observeNativePickEvents();
    }

    private void observeNativePickEvents() {
        try {
            var type = Class.forName("io.papermc.paper.event.player.PlayerPickItemEvent").asSubclass(PlayerEvent.class);
            Bukkit.getPluginManager().registerEvent(type, this, EventPriority.MONITOR, (listener, event) -> {
                if (pickerProbe == null || !(event instanceof PlayerEvent pick) || !pick.getPlayer().equals(player)) return;
                try {
                    pickerProbe.recordPick(pick);
                } catch (ReflectiveOperationException failure) {
                    throw new EventException(failure);
                }
            }, this, false);
        } catch (ClassNotFoundException failure) {
            throw new IllegalStateException("Paper is missing native Pick Block events", failure);
        }
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void join(PlayerJoinEvent event) {
        if (!event.getPlayer().getName().equals("NexusProbe")) return;
        player = event.getPlayer();
        if (Files.exists(Path.of("expect-multiverse-links"))) {
            later(10, "Multiverse world families", () -> MultiverseWorldProbe.verify(this));
            return;
        }
        joins++;
        if (Files.exists(Path.of("expect-void-filter-restart"))) {
            checkDeferredFilterReturnOnJoin();
            return;
        }
        if (joins == 1) {
            later(20, "configuration transaction", () -> {
                configurationChecks();
                commandIdentityChecks();
                new NodeLayoutProbe().start(() -> {
                    linkedWorldsWithoutMultiverse();
                    capacityAuthorityChecks();
                    new FeedbackProbe().start(() -> beginUpgradeCraftChecks(this::onlineAdminScope));
                });
            });
        } else {
            run("join " + joins, () -> {
                assertInventoryCustody("interrupted join");
                if (joins == 2) {
                    var inventory = player.getInventory();
                    check(inventory.getItem(0).getType() == Material.BREAD && isMarkedNexus(inventory.getItem(2)),
                        "recovery missed the relocated projection after its lore changed");
                }
                getLogger().info("CUSTODY_JOIN_" + joins + "_PASS");
                if (joins == 2) later(1, "reconnected admin view", this::reconnectedAdminScope);
                if (joins == 3) later(1, "leaderboard commands", this::leaderboardCommands);
            });
        }
    }

    @EventHandler
    public void quit(PlayerQuitEvent event) {
        if (joins != 1 || !event.getPlayer().equals(player) || Files.exists(Path.of("expect-void-filter-restart"))) return;
        later(1, "offline admin scope", this::offlineAdminScope);
    }

    private void configurationChecks() {
        Path settings = nexus.getDataFolder().toPath().resolve("config.yml");
        Path policy = nexus.getDataFolder().toPath().resolve("world-groups.yml");
        var storage = nexus.getStorageManager();
        var target = player.getUniqueId();
        String world = player.getWorld().getName();
        try {
            String original = Files.readString(settings);
            String originalPolicy = Files.readString(policy);
            Files.writeString(settings, """
                tracking:
                  player-select:
                    enabled: false
                """);
            Files.writeString(policy, """
                default-world-group: default
                world-groups:
                  default: {}
                  OldLedger:
                    worlds: ["%s"]
                    allow:
                      placement: false
                      upgrade:
                        diamond: false
                """.formatted(world));
            storage.setAmount(TrackingMode.SERVER, "OldLedger", target, Material.STONE.name(), 31);
            storage.setAmount(TrackingMode.PLAYER, "OldLedger", target, Material.STONE.name(), 17);
            check(admin("reload").stream().anyMatch(line -> line.contains("sigils realign")), "legacy server reload failed");
            check(nexus.getConfig().getString("tracking.mode").equals("server")
                    && Files.readString(settings).contains("mode: server")
                    && nexus.getWorldGroupName(player).equals("OldLedger")
                    && storage.getAmount(target, Material.STONE.name()) == 31,
                "migration changed the server ledger identity");
            check(nexus.getServerBinMaterialMap().equals(Map.of(
                0, BLOCK, 1, Material.COBBLED_DEEPSLATE, 2, Material.DIORITE)), "missing materials did not use bundled defaults");
            check(!nexus.isWorldGroupPlacementAllowed(player) && !nexus.isWorldGroupDiamondUpgradeAllowed(player),
                "legacy policy aliases were lost");
            check(nexus.setWorldGroupFeature("oldledger", "upgrade", true) && !nexus.isWorldGroupDiamondUpgradeAllowed(player),
                "editing upgrade discarded the legacy diamond restriction");

            updateConfig(Map.of("tracking.mode", "player", "nexus.bins.base", 2,
                "nexus.crafting-recipe.ingredients.G", "IRON_INGOT"));
            check(storage.getAmount(target, Material.STONE.name()) == 17, "player mode did not use the original ledger");
            check(firstRecipeChoice(BASE_RECIPE).equals(Material.IRON_INGOT) && firstRecipeChoice(UPGRADE_RECIPE).equals(Material.DIAMOND_BLOCK),
                "valid reload did not install both recipes");
            check(NexusItem.getSlots(Bukkit.getRecipe(BASE_RECIPE).getResult()) == 2,
                "recipe output did not use the candidate base Node count");
            String validSettings = Files.readString(settings);
            String validPolicy = Files.readString(policy);

            for (String key : List.of("nexus.crafting-recipe.ingredients.G", "nexus.upgrades.diamond-block-craft.recipe.ingredients.D",
                "tracking.server-bins.materials", "nexus.bins.max", "nexus.ender-chest.vibrations")) {
                var invalid = settingsYaml(validSettings);
                invalid.set(key, List.of("not valid"));
                Files.writeString(settings, invalid.saveToString());
                assertRejectedConfig();
                assertRejectedConfig();
            }
            Files.writeString(settings, validSettings);
            for (String invalid : List.of("world-groups: [", """
                default-world-group: missing
                world-groups:
                  default: {}
                """, """
                default-world-group: default
                world-groups:
                  default:
                    worlds: [one]
                  duplicate:
                    worlds: [ONE]
                """, """
                default-world-group: default
                world-groups:
                  default: {}
                  bad.id: {}
                """, """
                default-world-group: default
                world-groups:
                  default: {}
                  OLD: {}
                  old: {}
                """, """
                default-world-group: default
                world-groups:
                  default:
                    allow:
                      use: "false"
                """, """
                default-world-group: default
                world-groups:
                  default:
                    allow:
                      place: null
                """)) {
                Files.writeString(policy, invalid);
                assertRejectedConfig();
                assertRejectedConfig();
            }

            Files.delete(policy);
            Files.createDirectory(policy);
            try {
                check(admin("world-group create bad.id").stream().anyMatch(line -> line.contains("Invalid world group ID")),
                    "admin accepted an invalid group ID");
                check(admin("world-group default missing").stream().anyMatch(line -> line.contains("Unknown Multidimensional Nexus")),
                    "admin default did not identify an unknown group");
                check(admin("world-group setgroup " + world + " missing").stream().anyMatch(line -> line.contains("Unknown Multidimensional Nexus")),
                    "admin assignment did not identify an unknown group");
                check(admin("world-group allow OldLedger use false").stream().anyMatch(line -> line.contains("Failed to update")),
                    "admin did not report the failed policy write");
                check(nexus.isWorldGroupUseAllowed(player) && !nexus.createWorldGroup("Unsaved")
                        && !nexus.hasWorldGroup("Unsaved") && !nexus.clearWorldFromWorldGroups(world)
                        && nexus.getWorldGroupName(player).equals("OldLedger"),
                    "a failed policy write leaked a candidate into live state");
                assertRejectedConfig();
            } finally {
                Files.delete(policy);
                Files.writeString(policy, validPolicy);
            }
            check(nexus.setWorldGroupFeature("oldledger", "autodeposit", false), "valid policy edit did not persist");
            check(Files.readString(policy).contains("autodeposit: false") && nexus.reloadAll()
                && !nexus.isWorldGroupAutodepositAllowed(player) && nexus.getWorldGroupName(player).equals("OldLedger"),
                "saved policy did not survive reload with the same ledger identity");

            Files.writeString(settings, original);
            Files.writeString(policy, originalPolicy);
            check(nexus.reloadAll(), "could not restore the configuration fixture");
            getLogger().info("CONFIG_TRANSACTION_PASS");
        } catch (Exception failure) {
            throw new IllegalStateException("configuration fixture failed", failure);
        }
    }

    private void assertRejectedConfig() {
        check(admin("reload").stream().anyMatch(line -> line.contains("Failed to reload")), "invalid reload reported success");
        check(nexus.getNexusTrackingManager().getTrackingMode() == TrackingMode.PLAYER
                && nexus.getConfig().getInt("nexus.bins.base") == 2 && nexus.getWorldGroupName(player).equals("OldLedger")
                && nexus.isWorldGroupUseAllowed(player) && !nexus.isWorldGroupPlacementAllowed(player)
                && !nexus.isWorldGroupDiamondUpgradeAllowed(player)
                && firstRecipeChoice(BASE_RECIPE).equals(Material.IRON_INGOT)
                && firstRecipeChoice(UPGRADE_RECIPE).equals(Material.DIAMOND_BLOCK),
            "failed reload replaced active settings, policy or recipes");
    }

    private Material firstRecipeChoice(NamespacedKey key) {
        var recipe = (ShapedRecipe) Bukkit.getRecipe(key);
        char symbol = recipe.getShape()[0].charAt(0);
        return ((RecipeChoice.MaterialChoice) recipe.getChoiceMap().get(symbol)).getChoices().getFirst();
    }

    private YamlConfiguration settingsYaml(String content) throws org.bukkit.configuration.InvalidConfigurationException {
        var yaml = new YamlConfiguration();
        yaml.loadFromString(content);
        return yaml;
    }

    private void updateConfig(Map<String, ?> changes) {
        Path path = nexus.getDataFolder().toPath().resolve("config.yml");
        try {
            var config = settingsYaml(Files.readString(path));
            changes.forEach(config::set);
            Files.writeString(path, config.saveToString());
        } catch (IOException | org.bukkit.configuration.InvalidConfigurationException failure) {
            throw new IllegalStateException("could not write test settings " + changes.keySet(), failure);
        }
        check(nexus.reloadAll(), "could not apply test settings " + changes.keySet());
    }

    private void updateTracking(String value) {
        updateConfig(Map.of("tracking.mode", value));
    }

    private void linkedWorldsWithoutMultiverse() {
        for (String name : List.of("Multiverse-Core", "Multiverse-NetherPortals", "Multiverse-Inventories")) {
            check(Bukkit.getPluginManager().getPlugin(name) == null, "absence probe loaded " + name);
        }
        World home = vanillaDimension("overworld");
        World nether = vanillaDimension("the_nether");
        World end = vanillaDimension("the_end");
        String group = "p110-vanilla";
        check(nexus.createWorldGroup(group) && nexus.assignWorldToWorldGroup(home.getName(), group), "assign vanilla anchor");
        check(storageGroup(nether).equals(group) && storageGroup(end).equals(group), "vanilla dimensions did not adopt the group");
        check(anchor(nether) == home && anchor(end) == home, "vanilla Ender Chest family failed without Multiverse");
        check(reported(group, nether) && reported(group, end), "admin reporting omitted a vanilla link");
        check(nexus.clearWorldFromWorldGroups(home.getName()) && nexus.deleteWorldGroup(group), "clear vanilla fixture");

        var permission = player.addAttachment(this, "blocknexus.enderchest", true);
        Location returnTo = player.getLocation();
        World first = createPlainWorld("p110_recreated");
        UUID original = first.getUID();
        Path folder = first.getWorldFolder().toPath();
        check(player.teleport(first.getSpawnLocation()), "could not enter the first anchor");
        check(!canUseShortcut(), "new anchor inherited an unlock");
        assertShortcutButton("Ender Chest Locked", "Craft an Ender Chest");
        assertShortcutDenied("uncrafted chest");
        simulateEnderChestCraft();
        check(canUseShortcut(), "first anchor did not record its own craft");
        verifyShortcutAccess(first, permission);
        check(player.teleport(returnTo), "could not leave the first anchor");
        check(Bukkit.unloadWorld(first, true), "could not unload the first anchor");
        try {
            Path worldFolder = folder.toRealPath();
            check(worldFolder.startsWith(Path.of("").toRealPath()), "recreated fixture is outside the isolated server");
            Files.move(worldFolder, worldFolder.resolveSibling(worldFolder.getFileName() + "-previous"));
        } catch (IOException failure) {
            throw new IllegalStateException("could not move the unloaded disposable world", failure);
        }
        World recreated = createPlainWorld(first.getName());
        check(!original.equals(recreated.getUID()) && player.teleport(recreated.getSpawnLocation()),
            "world recreation did not produce a fresh anchor");
        check(!canUseShortcut(), "same-name replacement inherited the old anchor's unlock");
        assertShortcutDenied("recreated world");
        getLogger().info("P3_02_SHORTCUT_ACCESS_PASS");
        check(player.teleport(returnTo), "could not leave the recreated anchor");
        check(Bukkit.unloadWorld(recreated, false), "could not unload the replacement fixture");
        player.removeAttachment(permission);
        getLogger().info("P1_10_WORLD_LINKS_WITHOUT_MULTIVERSE_PASS");
    }

    private static World vanillaDimension(String name) {
        NamespacedKey key = NamespacedKey.minecraft(name);
        return Bukkit.getWorlds().stream().filter(world -> world.getKey().equals(key)).findFirst().orElseThrow();
    }

    private static World createPlainWorld(String name) {
        World world = new WorldCreator(name).type(WorldType.FLAT).generateStructures(false).createWorld();
        check(world != null, "could not create " + name);
        return world;
    }

    private String storageGroup(World world) {
        return (String) networkCall(nexus, "getWorldGroup", new Class<?>[]{World.class}, world);
    }

    private World anchor(World world) {
        return (World) networkCall(nexus, "getEnderChestUnlockWorld", new Class<?>[]{World.class}, world);
    }

    private boolean reported(String group, World dimension) {
        return admin("world-group show " + group).stream()
            .anyMatch(line -> line.contains("Linked dimensions:") && line.contains(dimension.getName()));
    }

    private Object enderChest() {
        return networkCall(nexus, "getNexusEnderChest", new Class<?>[0]);
    }

    private boolean canUseShortcut() {
        return (boolean) networkCall(enderChest(), "canAccess", new Class<?>[]{Player.class}, player);
    }

    private int shortcutOpens;
    private final List<GameEvent> shortcutVibrations = new ArrayList<>();
    private boolean watchShortcutVibrations;

    @EventHandler
    public void observeShortcutOpen(InventoryOpenEvent event) {
        if (event.getPlayer().equals(player) && event.getView().getTopInventory().getType() == InventoryType.ENDER_CHEST) {
            shortcutOpens++;
        }
    }

    @EventHandler
    public void observeShortcutVibration(GenericGameEvent event) {
        if (watchShortcutVibrations && player.equals(event.getEntity())
            && (event.getEvent() == GameEvent.CONTAINER_OPEN || event.getEvent() == GameEvent.CONTAINER_CLOSE)) {
            shortcutVibrations.add(event.getEvent());
        }
    }

    private void assertShortcutButton(String title, String reason) {
        var button = (ItemStack) networkCall(enderChest(), "menuButton", new Class<?>[]{Player.class}, player);
        check(button != null && title.equals(ChatColor.stripColor(button.getItemMeta().getDisplayName()))
            && button.getItemMeta().getLore().stream().anyMatch(line -> line.contains(reason)),
            "shortcut did not display " + title + " and its reason");
    }

    private void assertShortcutDenied(String reason) {
        int before = shortcutOpens;
        InventoryView parent = player.getOpenInventory();
        check(!canUseShortcut(), reason + " passed the access check");
        networkCall(enderChest(), "open", new Class<?>[]{Player.class}, player);
        check(shortcutOpens == before && player.getOpenInventory() == parent, reason + " attempted to open the shortcut");
    }

    private void verifyShortcutAccess(World world, PermissionAttachment permission) {
        var use = player.addAttachment(this, "blocknexus.use", true);
        GameMode mode = player.getGameMode();
        boolean configured = nexus.getConfig().getBoolean("nexus.ender-chest.vibrations", true);
        String group = "p302-anchor";
        try {
            permission.setPermission("blocknexus.enderchest", false);
            assertShortcutDenied("revoked shortcut permission");
            permission.setPermission("blocknexus.enderchest", true);
            use.setPermission("blocknexus.use", false);
            assertShortcutDenied("revoked Nexus permission");
            use.setPermission("blocknexus.use", true);

            player.setGameMode(GameMode.SPECTATOR);
            assertShortcutButton("Ender Chest Unavailable", "Spectator");
            assertShortcutDenied("spectator");
            player.setGameMode(GameMode.SURVIVAL);

            String missing = "p302_missing_anchor";
            check(nexus.createWorldGroup(group) && nexus.assignWorldToWorldGroup(missing, group)
                && nexus.assignWorldToWorldGroup(world.getName(), group), "could not set up a missing anchor");
            assertShortcutButton("Ender Chest Unavailable", missing);
            assertShortcutDenied("missing anchor");
            check(nexus.clearWorldFromWorldGroups(missing), "could not restore the live anchor");
            check(nexus.setWorldGroupFeature(group, "use", false), "could not deny world-group use");
            assertShortcutDenied("denied world group");
            check(nexus.setWorldGroupFeature(group, "use", true), "could not restore world-group use");

            for (boolean enabled : List.of(false, true)) {
                updateConfig(Map.of("nexus.ender-chest.vibrations", enabled));
                shortcutVibrations.clear();
                int before = shortcutOpens;
                watchShortcutVibrations = true;
                networkCall(enderChest(), "open", new Class<?>[]{Player.class}, player);
                check(shortcutOpens == before + 1 && player.getOpenInventory().getTopInventory().getType() == InventoryType.ENDER_CHEST,
                    "eligible shortcut did not open an Ender Chest");
                ItemStack item = player.getEnderChest().getItem(0);
                try {
                    player.getOpenInventory().getTopInventory().setItem(0, new ItemStack(Material.DIAMOND));
                    check(player.getEnderChest().getItem(0).getType() == Material.DIAMOND, "shortcut did not use the player's real chest");
                } finally {
                    player.getEnderChest().setItem(0, item);
                    player.closeInventory();
                    watchShortcutVibrations = false;
                }
                check(shortcutVibrations.equals(enabled ? List.of(GameEvent.CONTAINER_OPEN, GameEvent.CONTAINER_CLOSE) : List.of()),
                    "unexpected configured container vibrations " + shortcutVibrations);
            }
        } finally {
            player.setGameMode(mode);
            player.removeAttachment(use);
            check(nexus.deleteWorldGroup(group), "could not remove the shortcut fixture world group");
            updateConfig(Map.of("nexus.ender-chest.vibrations", configured));
        }
    }

    private void simulateEnderChestCraft() {
        Bukkit.getPluginManager().callEvent(
            new PlayerStatisticIncrementEvent(player, Statistic.CRAFT_ITEM, 0, 1, Material.ENDER_CHEST));
    }

    private final class FeedbackProbe {
        private final org.bukkit.inventory.PlayerInventory inventory = player.getInventory();
        private final ItemStack[] original = inventory.getContents();
        private final Location origin = player.getLocation();
        private final UUID id = player.getUniqueId();
        private final com.example.blocknexus.StorageManager storage = nexus.getStorageManager();
        private final boolean previousSounds = storage.isSoundEffectsEnabled(id);
        private final boolean previousCull = storage.isCullOverflowEnabled(id);
        private final int previousLimit = nexus.getConfig().getInt("nexus.blocks-per-bin");
        private final String group = "feedback-probe";

        void start(Runnable done) {
            var use = player.addAttachment(PaperSmokeProbe.this, "blocknexus.use", true);
            var shortcut = player.addAttachment(PaperSmokeProbe.this, "blocknexus.enderchest", true);
            var first = createPlainWorld("p301_sound_enabled");
            var second = createPlainWorld("p301_sound_muted");
            check(nexus.createWorldGroup(group) && nexus.assignWorldToWorldGroup(second.getName(), group),
                "could not set up the feedback ledger");
            check(player.teleport(first.getSpawnLocation()), "could not enter first feedback world");
            check(player.performCommand("nexus sound on") && storage.isSoundEffectsEnabled(id), "sound on failed");

            player.sendMessage("Nexus feedback begins");
            simulateEnderChestCraft();
            simulateEnderChestCraft();
            check(canUseShortcut(), "first craft did not unlock the shortcut");
            later(2, "mute scheduled unlock layers", () -> {
                check(player.performCommand("nexus sound off") && !storage.isSoundEffectsEnabled(id), "sound off failed");
                later(43, "muted unlock and withdrawal feedback", () -> {
                    check(player.teleport(second.getSpawnLocation()) && !canUseShortcut(),
                        "second feedback world inherited an unlock");
                    simulateEnderChestCraft();
                    simulateEnderChestCraft();
                    check(canUseShortcut(), "muted craft did not unlock the shortcut");
                    networkCall(enderChest(), "open", new Class<?>[]{Player.class}, player);
                    check(player.getOpenInventory().getTopInventory().getType() == InventoryType.ENDER_CHEST,
                        "muting sounds changed the real shortcut");
                    player.closeInventory();
                    verifyWithdrawals();
                    verifyCull(() -> {
                        player.sendMessage("Nexus feedback ends");
                        storage.setAmount(TrackingMode.SERVER, group, id, BLOCK.name(), 0);
                        storage.setSoundEffectsEnabled(id, previousSounds);
                        storage.setCullOverflowEnabled(id, previousCull);
                        inventory.setContents(original);
                        check(player.teleport(origin), "could not return from feedback worlds");
                        check(nexus.clearWorldFromWorldGroups(second.getName()) && nexus.deleteWorldGroup(group),
                            "could not remove feedback policy");
                        updateConfig(Map.of("tracking.mode", "player", "nexus.blocks-per-bin", previousLimit));
                        player.removeAttachment(use);
                        player.removeAttachment(shortcut);
                        getLogger().info("P3_01_FEEDBACK_PASS");
                        done.run();
                    });
                });
            });
        }

        private void verifyWithdrawals() {
            updateConfig(Map.of("tracking.mode", "server", "nexus.blocks-per-bin", 11));
            storage.setAmount(TrackingMode.SERVER, group, id, BLOCK.name(), 11);
            inventory.clear();
            var full = inventory.getStorageContents();
            Arrays.setAll(full, slot -> new ItemStack(Material.PAPER, 64));
            full[0] = NexusItem.create();
            inventory.setStorageContents(full);
            nexus.getNexusGUI().openPersonalNexus(player);
            var javaMenu = player.getOpenInventory();
            check(menuClick(javaMenu, 0, ClickType.RIGHT, InventoryAction.PICKUP_HALF, false)
                && menuClick(javaMenu, 0, ClickType.SHIFT_RIGHT, InventoryAction.MOVE_TO_OTHER_INVENTORY, false),
                "Java full-inventory withdrawals escaped the menu");
            try {
                openBedrockFixture(true);
            } catch (ReflectiveOperationException failure) {
                throw new IllegalStateException("Could not open the Bedrock withdrawal fixture", failure);
            }
            check(menuClick(player.getOpenInventory(), 0, ClickType.LEFT, InventoryAction.PICKUP_ALL, false),
                "Bedrock full-inventory withdrawal escaped the menu");
            check(invCount(BLOCK) == 0 && storage.getAmount(id, BLOCK.name()) == 11,
                "a full-inventory withdrawal changed custody");
            player.closeInventory();
        }

        private void verifyCull(Runnable done) {
            check(player.performCommand("nexus cull on") && storage.isCullOverflowEnabled(id), "cull fixture could not enable culling");
            arena = player.getLocation();
            pickup(62, () -> {
                var nativePickup = List.of(new Pickup(11, 0, false));
                check(pickups.equals(nativePickup) && legacyPickups.equals(nativePickup) && invCount(BLOCK) == 62
                    && !ground.isValid() && storage.getAmount(id, BLOCK.name()) == 11,
                    "muted cull changed a full-node pickup result");
                ground = null;
                done.run();
            });
        }
    }

    // This mode runs in a separate Paper process with all three optional plugins installed.
    private static final class MultiverseWorldProbe {
        static void verify(PaperSmokeProbe probe) {
            var nexus = probe.nexus;
            var player = probe.player;
            var permission = player.addAttachment(probe, "blocknexus.enderchest", true);
            for (String name : List.of("Multiverse-Core", "Multiverse-NetherPortals", "Multiverse-Inventories")) {
                check(Bukkit.getPluginManager().isPluginEnabled(name), "fixture requires " + name);
            }

            var worlds = org.mvplugins.multiverse.core.MultiverseCoreApi.get().getWorldManager();
            World home = create(worlds, "p110_home", World.Environment.NORMAL);
            World other = create(worlds, "p110_other", World.Environment.NORMAL);
            World hot = create(worlds, "hot_p110_home", World.Environment.NETHER);
            World voidWorld = create(worlds, "p110_void", World.Environment.THE_END);
            World vanilla = vanillaDimension("overworld");
            String homeGroup = "p110-home";
            String otherGroup = "p110-other";
            check(nexus.createWorldGroup(homeGroup) && nexus.assignWorldToWorldGroup(home.getName(), homeGroup)
                && nexus.createWorldGroup(otherGroup) && nexus.assignWorldToWorldGroup(other.getName(), otherGroup),
                "could not assign custom home groups");
            var portals = org.mvplugins.multiverse.netherportals.MultiverseNetherPortalsApi.get();
            check(portals.getNetherPortalsConfig().setNetherPrefix("hot_").isSuccess()
                && portals.getNetherPortalsConfig().setNetherSuffix("").isSuccess(), "could not set custom automatic naming");
            check(probe.storageGroup(hot).equals(homeGroup) && probe.anchor(hot) == home
                && probe.reported(homeGroup, hot), "custom automatic naming resolved differently for grouping, reporting and unlocks");

            var links = portals.getLinksManager();
            var nether = org.mvplugins.multiverse.netherportals.links.WorldLinkType.NETHER;
            var end = org.mvplugins.multiverse.netherportals.links.WorldLinkType.END;
            check(links.addWorldLink(other.getName(), hot.getName(), nether), "link custom Nether from the alternate Overworld");
            check(probe.storageGroup(hot).equals(otherGroup) && probe.anchor(hot) == other
                && probe.reported(otherGroup, hot) && !probe.reported(homeGroup, hot), "explicit portal did not override naming");
            check(links.addWorldLink(home.getName(), voidWorld.getName(), end), "link a custom End");
            check(probe.storageGroup(voidWorld).equals(homeGroup) && probe.anchor(voidWorld) == home
                && probe.reported(homeGroup, voidWorld), "custom End link did not use the common resolver");
            check(links.addWorldLink(home.getName(), hot.getName(), nether), "add conflicting incoming Nether link");
            check(probe.storageGroup(hot).equals(nexus.getDefaultWorldGroupName()) && probe.anchor(hot) == hot
                && !probe.reported(homeGroup, hot) && !probe.reported(otherGroup, hot),
                "ambiguous portals fell through to automatic naming");
            check(links.addWorldLink(hot.getName(), home.getName(), nether), "link explicit Nether return");
            check(probe.storageGroup(hot).equals(homeGroup) && probe.anchor(hot) == home
                && probe.reported(homeGroup, hot), "explicit return failed to resolve ambiguous incoming links");

            check(nexus.assignWorldToWorldGroup(hot.getName(), otherGroup), "assign explicit dimension override");
            check(probe.storageGroup(hot).equals(otherGroup) && probe.anchor(hot) == other
                && !probe.reported(otherGroup, hot), "Block Nexus assignment did not take precedence over portal links");
            check(nexus.clearWorldFromWorldGroups(hot.getName()), "clear dimension override");

            check(player.teleport(hot.getSpawnLocation()) && !probe.canUseShortcut(), "custom Nether began with a shortcut");
            probe.simulateEnderChestCraft();
            check(probe.canUseShortcut(), "custom Nether craft did not unlock the Overworld anchor");
            var loaded = worlds.getLoadedWorld(home).get();
            var options = org.mvplugins.multiverse.core.world.options.UnloadWorldOptions.world(loaded).saveBukkitWorld(true);
            var unloaded = worlds.unloadWorld(options);
            check(unloaded.isSuccess() && Bukkit.getWorld(home.getName()) == null, "unload shared anchor");
            check(probe.storageGroup(hot).equals(homeGroup) && probe.reported(homeGroup, hot)
                && probe.anchor(hot) == null && !probe.canUseShortcut(), "unloading the anchor changed the selected group or unlocked locally");
            ItemStack menu = (ItemStack) networkCall(probe.enderChest(), "menuButton", new Class<?>[]{Player.class}, player);
            check(menu != null && menu.getItemMeta().getLore().stream().anyMatch(line -> line.contains(home.getName())),
                "unavailable shortcut did not identify its anchor");
            probe.assertShortcutDenied("unloaded linked anchor");
            probe.getLogger().info("P3_02_UNLOADED_ANCHOR_PASS");
            String savedKey = "blocknexus:ender_chest_crafted/" + player.getUniqueId();
            probe.simulateEnderChestCraft();
            check(!hot.getPersistentDataContainer().has(NamespacedKey.fromString(savedKey)), "unloaded anchor craft wrote to the dimension");
            var reloaded = worlds.loadWorld(org.mvplugins.multiverse.core.world.options.LoadWorldOptions.world(unloaded.get()));
            check(reloaded.isSuccess() && probe.anchor(hot) == reloaded.get().getBukkitWorld().get()
                && probe.canUseShortcut(), "reloaded anchor lost its unlock");

            check(nexus.clearWorldFromWorldGroups(other.getName()), "remove alternate explicit group membership");
            var inventories = org.mvplugins.multiverse.inventories.MultiverseInventoriesApi.get().getWorldGroupManager();
            var shared = inventories.newEmptyGroup("p110_chest_shares");
            shared.addWorld(home.getName());
            shared.addWorld(other.getName());
            shared.getShares().add(org.mvplugins.multiverse.inventories.share.Sharables.ENDER_CHEST);
            inventories.updateGroup(shared);
            var separate = inventories.newEmptyGroup("p110_health_only");
            separate.addWorld(other.getName());
            separate.addWorld(vanilla.getName());
            separate.getShares().add(org.mvplugins.multiverse.inventories.share.Sharables.HEALTH);
            inventories.updateGroup(separate);
            check(probe.anchor(other) == probe.anchor(hot) && probe.storageGroup(other).equals(nexus.getDefaultWorldGroupName())
                && probe.anchor(vanilla) != probe.anchor(hot), "inventory shares did not remain separate from storage groups");
            check(player.teleport(other.getSpawnLocation()) && probe.canUseShortcut(), "Ender Chest share did not carry the unlock");
            player.removeAttachment(permission);
            probe.getLogger().info("P1_10_MULTIVERSE_WORLD_LINKS_PASS");
        }

        private static World create(org.mvplugins.multiverse.core.world.WorldManager worlds, String name, World.Environment environment) {
            var options = org.mvplugins.multiverse.core.world.options.CreateWorldOptions.worldName(name)
                .environment(environment).worldType(WorldType.FLAT).generateStructures(false).useSpawnAdjust(false);
            var result = worlds.createWorld(options);
            check(result.isSuccess(), "Multiverse could not create " + name + ": " + result);
            return result.get().getBukkitWorld().get();
        }
    }

    private void capacityAuthorityChecks() {
        String primary = "capacity-primary";
        String other = "capacity-other";
        String legacy = "capacity-legacy";
        String world = player.getWorld().getName();
        UUID id = player.getUniqueId();
        var storage = nexus.getStorageManager();
        var tracking = nexus.getNexusTrackingManager();
        var inventory = player.getInventory();
        int oldBase = nexus.getConfig().getInt("nexus.bins.base");
        int oldMax = nexus.getConfig().getInt("nexus.bins.max");
        var use = player.addAttachment(this, "blocknexus.use", true);
        var upgrade = player.addAttachment(this, "blocknexus.upgrade", true);
        var diamond = player.addAttachment(this, "blocknexus.upgrade.diamond", true);
        var place = player.addAttachment(this, "blocknexus.place", true);
        var inspect = player.addAttachment(this, "blocknexus.admin.inspect", true);
        var mode = player.getGameMode();
        try {
            for (String group : List.of(primary, other, legacy)) {
                check(nexus.createWorldGroup(group), "could not create capacity fixture " + group);
            }
            check(nexus.assignWorldToWorldGroup(world, primary), "could not enter first capacity group");
            storage.setUpgradedSlotsExact(primary, id, 1);
            storage.setUpgradedSlotsExact(other, id, 5);
            tracking.setSlotMaterial(primary, id, 2, Material.GRANITE);
            storage.setAmount(TrackingMode.PLAYER, primary, id, "GRANITE", 6);
            updateConfig(Map.of("nexus.bins.base", 3, "nexus.bins.max", 8));

            ItemStack stale = NexusItem.create();
            NexusItem.setSlots(stale, 8);
            inventory.clear();
            inventory.setHeldItemSlot(0);
            inventory.setItem(0, stale.clone());
            check(nextCapacityUpgrade(stale, 4) && storage.getUpgradedSlots(primary, id) == 1,
                "advisory upgrade used the portable tag or wrote to the ledger");
            nexus.getNexusGUI().openPersonalNexus(player);
            check(player.getOpenInventory().getTopInventory().getItem(2).getType() == Material.GRANITE,
                "raised base did not make the existing node visible");
            player.closeInventory();
            Object scope = networkCall(nexus, "activeAdminScope", new Class<?>[]{Player.class}, player);
            var capacityAdmin = new com.example.blocknexus.NexusAdminGUI(nexus);
            networkCall(capacityAdmin, "open", new Class<?>[]{Player.class, UUID.class, scope.getClass()}, player, id, scope);
            check(player.getOpenInventory().getTopInventory().getHolder() instanceof NexusAdminInventoryHolder holder
                && holder.getWorldGroup().equals(primary) && holder.getSlotCount() == 3,
                "admin used the old stored capacity below the new base");
            player.closeInventory();

            player.setGameMode(GameMode.SURVIVAL);
            nexus.enablePlacementMode(player, Material.GRANITE);
            check(isPreview(inventory.getItem(0)) && nexus.getValidatedPlacementState(player) != null,
                "raised base did not make the bound node eligible for placement");
            storage.setUpgradedSlotsExact(primary, id, 4);
            nexus.syncNexusItemsToStoredSlots(id);
            check(isPreview(inventory.getItem(0)) && NexusItem.getSlots(nexus.getPlacementNexusSnapshot(id)) == 4,
                "updating capacity replaced the projection or missed the held Nexus");
            try {
                var packed = settingsYaml(player.getPersistentDataContainer().get(SAVED, PersistentDataType.STRING));
                check(NexusItem.getSlots(packed.getItemStack("nexus")) == 4, "saved placement custody retained stale capacity");
            } catch (org.bukkit.configuration.InvalidConfigurationException failure) {
                throw new IllegalStateException("could not read saved placement custody", failure);
            }
            updateConfig(Map.of("nexus.bins.base", 1, "nexus.bins.max", 2));
            check(nexus.getValidatedPlacementState(player) == null && NexusItem.getSlots(inventory.getItem(0)) == 2,
                "lowered cap left an inaccessible node active or restored a stale item");
            check(player.performCommand("nexus recover")
                && storage.getAmount(TrackingMode.PLAYER, primary, id, "GRANITE") == 6,
                "lowered cap must leave stock available for recovery");
            updateConfig(Map.of("nexus.bins.base", 3, "nexus.bins.max", 8));

            check(nexus.assignWorldToWorldGroup(world, other), "could not enter second capacity group");
            check(NexusItem.getSlots(inventory.getItem(0)) == 5 && nextCapacityUpgrade(stale, 6),
                "second group reused the portable or first-group capacity");
            admin("reset " + id + " " + primary + " player");
            admin("reset " + id + " " + primary + " player confirm");
            check(storage.getUpgradedSlots(primary, id) == 3 && storage.getUpgradedSlots(other, id) == 5
                && NexusItem.getSlots(inventory.getItem(0)) == 5, "scoped reset changed the active group's presentation");
            check(nexus.assignWorldToWorldGroup(world, primary), "could not return to first capacity group");
            inventory.setItem(0, stale);
            normalizeCapacityItems();
            check(NexusItem.getSlots(inventory.getItem(0)) == 3 && nextCapacityUpgrade(stale, 4),
                "reset was reversed by an old presentation tag");
            inventory.clear();
            ItemStack replacement = (ItemStack) networkCall(nexus, "createNexusItemFor",
                new Class<?>[]{UUID.class}, id);
            check(NexusItem.getSlots(replacement) == 3, "replacement did not show the active ledger capacity");

            check(nexus.assignWorldToWorldGroup(world, legacy), "could not enter legacy capacity group");
            inventory.setItem(0, legacyNexus(4));
            player.getEnderChest().setItem(0, legacyNexus(7));
            normalizeCapacityItems();
            check(storage.getUpgradedSlots(legacy, id) == 7 && NexusItem.getSlots(inventory.getItem(0)) == 7
                && NexusItem.getSlots(player.getEnderChest().getItem(0)) == 7,
                "legacy items were rewritten before the largest count was imported");
            check(!inventory.getItem(0).getItemMeta().getPersistentDataContainer()
                .has(NamespacedKey.fromString("tomeofechoes:pocket_slots")), "migration left the historical capacity key");
            admin("reset " + id + " " + legacy + " player");
            admin("reset " + id + " " + legacy + " player confirm");
            inventory.setItem(0, legacyNexus(8));
            normalizeCapacityItems();
            check(storage.getUpgradedSlots(legacy, id) == 3 && NexusItem.getSlots(inventory.getItem(0)) == 3
                && nextCapacityUpgrade(inventory.getItem(0), 4), "reset allowed a retained historical copy to reimport capacity");
            getLogger().info("P1_15_CAPACITY_AUTHORITY_PASS");
        } finally {
            nexus.disablePlacementMode(player);
            player.closeInventory();
            inventory.clear();
            player.getEnderChest().setItem(0, null);
            player.setGameMode(mode);
            for (var permission : List.of(use, upgrade, diamond, place, inspect)) player.removeAttachment(permission);
            check(nexus.clearWorldFromWorldGroups(world), "could not restore the default capacity group");
            for (String group : List.of(primary, other, legacy)) {
                check(nexus.deleteWorldGroup(group), "could not remove capacity fixture " + group);
            }
            updateConfig(Map.of("nexus.bins.base", oldBase, "nexus.bins.max", oldMax));
        }
    }

    private boolean nextCapacityUpgrade(ItemStack input, int expected) {
        var listener = new com.example.blocknexus.NexusUpgradeListener(nexus);
        ItemStack result = (ItemStack) networkCall(listener, "getUpgradeResult",
            new Class<?>[]{Player.class, ItemStack[].class}, player, (Object) new ItemStack[]{input});
        return result != null && NexusItem.getSlots(result) == expected;
    }

    private void normalizeCapacityItems() {
        var listener = new com.example.blocknexus.NexusItemNormalizeListener(nexus);
        networkCall(listener, "normalizePlayerItems", new Class<?>[]{Player.class}, player);
    }

    private static ItemStack legacyNexus(int slots) {
        var item = new ItemStack(Material.KNOWLEDGE_BOOK);
        var meta = item.getItemMeta();
        meta.getPersistentDataContainer().set(NamespacedKey.fromString("tomeofechoes:pocket_item"),
            PersistentDataType.BYTE, (byte) 1);
        meta.getPersistentDataContainer().set(NamespacedKey.fromString("tomeofechoes:pocket_slots"),
            PersistentDataType.INTEGER, slots);
        item.setItemMeta(meta);
        return item;
    }

    private void beginUpgradeCraftChecks(Runnable complete) {
        String world = player.getWorld().getName();
        var mode = player.getGameMode();
        var use = player.addAttachment(this, "blocknexus.use", true);
        var upgrade = player.addAttachment(this, "blocknexus.upgrade", true);
        var diamond = player.addAttachment(this, "blocknexus.upgrade.diamond", true);
        check(nexus.createWorldGroup(UPGRADE_GROUP) && nexus.assignWorldToWorldGroup(world, UPGRADE_GROUP),
            "could not activate upgrade craft test ledger");
        player.setGameMode(GameMode.SURVIVAL);

        // An automated result is denied independently of a player's upgrade permissions.
        var recipe = (ShapedRecipe) Bukkit.getRecipe(UPGRADE_RECIPE);
        Bukkit.getWorlds().getFirst().getBlockAt(7, 155, 7).setType(Material.CRAFTER);
        var automated = new org.bukkit.event.block.CrafterCraftEvent(
            Bukkit.getWorlds().getFirst().getBlockAt(7, 155, 7), recipe, recipe.getResult());
        Bukkit.getPluginManager().callEvent(automated);
        check(automated.isCancelled(), "an automated upgrade was allowed");

        checkUpgradeCrafts(List.of(
            new CraftCase("normal", "left", "cursor", true, 1),
            new CraftCase("shift", "shift", "inventory", true, 2),
            new CraftCase("full-inventory", "shift", "none", false, 1),
            new CraftCase("blocked-cursor", "left", "none", false, 1),
            new CraftCase("number-key", "number", "hotbar", true, 1),
            new CraftCase("blocked-number-key", "number", "none", false, 1),
            new CraftCase("drop", "drop", "drop", true, 1),
            new CraftCase("control-drop", "control-drop", "drop", true, 2),
            new CraftCase("cancelled", "left", "none", false, 1)
        ).iterator(), () -> {
            player.removeAttachment(diamond);
            player.removeAttachment(upgrade);
            player.removeAttachment(use);
            player.setGameMode(mode);
            check(nexus.clearWorldFromWorldGroups(world) && nexus.deleteWorldGroup(UPGRADE_GROUP),
                "could not restore the original craft test scope");
            getLogger().info("P1_14_NATIVE_CRAFT_UPGRADES_PASS");
            complete.run();
        });
    }

    private void checkUpgradeCrafts(Iterator<CraftCase> cases, Runnable complete) {
        if (!cases.hasNext()) {
            complete.run();
            return;
        }
        upgradeCase = cases.next();
        upgradeClicks = 0;
        upgradeDrop = null;
        UUID id = player.getUniqueId();
        var storage = nexus.getStorageManager();
        upgradeBefore = storage.getUpgradedSlots(UPGRADE_GROUP, id);
        int expected = Math.max(1, upgradeBefore) + 1;
        var inv = player.getInventory();
        inv.clear();
        var table = player.getLocation().getBlock().getRelative(1, 0, 0);
        table.setType(Material.CRAFTING_TABLE);
        var view = player.openWorkbench(table.getLocation(), false);
        check(view != null && view.getTopInventory() instanceof CraftingInventory, "failed to open native workbench");
        var grid = (CraftingInventory) view.getTopInventory();
        if (upgradeCase.name().equals("full-inventory") || upgradeCase.name().equals("blocked-number-key")) {
            for (int slot = 0; slot < inv.getStorageContents().length; slot++) inv.setItem(slot, new ItemStack(Material.STONE, 64));
        }
        if (upgradeCase.name().equals("blocked-cursor")) {
            view.setCursor(new ItemStack(Material.STONE, 64));
            // A pre-existing Nexus with the same presentation count can't prove delivery.
            ItemStack stale = NexusItem.create();
            NexusItem.setSlots(stale, expected);
            inv.setItem(1, stale);
        }
        ItemStack[] ingredients = new ItemStack[9];
        Arrays.setAll(ingredients, i -> new ItemStack(Material.DIAMOND_BLOCK, upgradeCase.sets()));
        ingredients[4] = NexusItem.create();
        ingredients[4].setAmount(upgradeCase.sets());
        grid.setMatrix(ingredients);
        later(3, "prepare upgrade " + upgradeCase.name(), () -> {
            check(NexusItem.getSlots(grid.getResult()) == expected, "incorrect advisory result for " + upgradeCase.name());
            check(storage.getUpgradedSlots(UPGRADE_GROUP, id) == upgradeBefore,
                "recipe preparation wrote capacity for " + upgradeCase.name());
            player.sendMessage("Nexus craft probe " + upgradeCase.name() + " " + upgradeCase.gesture());
            check(grid.getRecipe() instanceof ShapedRecipe matched && matched.getKey().equals(UPGRADE_RECIPE),
                "native workbench did not match the upgrade recipe");
            later(20, "native upgrade " + upgradeCase.name(), () -> verifyUpgradeCraft(cases, complete, view, grid, expected));
        });
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void traceUpgradeClick(InventoryClickEvent event) {
        if (upgradeCase == null || !player.equals(event.getWhoClicked())) return;
        getLogger().info("Native click " + event.getClass().getSimpleName() + " " + event.getRawSlot()
            + " " + event.getAction() + " cancelled=" + event.isCancelled());
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void observeUpgradeCraft(CraftItemEvent event) {
        if (upgradeCase == null || !event.getWhoClicked().equals(player)
            || !(event.getRecipe() instanceof ShapedRecipe recipe) || !recipe.getKey().equals(UPGRADE_RECIPE)) return;
        run("pre-effect upgrade " + upgradeCase.name(), () -> {
            upgradeClicks++;
            check(nexus.getStorageManager().getUpgradedSlots(UPGRADE_GROUP, player.getUniqueId()) == upgradeBefore,
                "capacity was granted during the click");
            if (upgradeCase.name().equals("cancelled")) event.setCancelled(true);
        });
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void observeUpgradeDrop(PlayerDropItemEvent event) {
        if (upgradeCase != null && event.getPlayer().equals(player) && NexusItem.isNexusItem(event.getItemDrop().getItemStack())) {
            upgradeDrop = event.getItemDrop();
        }
    }

    private void verifyUpgradeCraft(Iterator<CraftCase> cases, Runnable complete, InventoryView view,
                                    CraftingInventory grid, int expected) {
        var attempt = upgradeCase;
        check(upgradeClicks == 1, "did not observe exactly one native result click for " + attempt.name());
        var storage = nexus.getStorageManager();
        int resultSlots = attempt.crafted() ? expected : upgradeBefore;
        check(storage.getUpgradedSlots(UPGRADE_GROUP, player.getUniqueId()) == resultSlots,
            "wrong scoped capacity after " + attempt.name() + ": " + storage.getUpgradedSlots(UPGRADE_GROUP, player.getUniqueId()));
        check(storage.getUpgradedSlots("default", player.getUniqueId()) == 0, "craft modified a different world group");

        int left = attempt.sets() - (attempt.crafted() ? 1 : 0);
        var matrix = grid.getMatrix();
        for (int i = 0; i < matrix.length; i++) {
            var stack = matrix[i];
            check(left == 0 ? stack == null || stack.getType().isAir()
                : stack != null && stack.getAmount() == left
                    && (i == 4 ? NexusItem.isNexusItem(stack) : stack.getType() == Material.DIAMOND_BLOCK),
                "wrong ingredient count after " + attempt.name() + " in slot " + i);
        }
        var inv = player.getInventory();
        ItemStack delivered = switch (attempt.destination()) {
            case "cursor" -> view.getCursor();
            case "inventory" -> Arrays.stream(inv.getContents()).filter(NexusItem::isNexusItem).findFirst().orElse(null);
            case "hotbar" -> inv.getItem(8);
            case "drop" -> upgradeDrop != null && upgradeDrop.isValid() ? upgradeDrop.getItemStack() : null;
            default -> null;
        };
        if (attempt.crafted()) {
            check(delivered != null && delivered.getAmount() == 1 && NexusItem.getSlots(delivered) == expected
                && !delivered.getItemMeta().getPersistentDataContainer().has(NamespacedKey.fromString("blocknexus:upgrade_craft_attempt")),
                "missing or invalid output after " + attempt.name());
        } else {
            check(upgradeDrop == null && !NexusItem.isNexusItem(view.getCursor()), "blocked craft delivered a Nexus");
            if (attempt.name().equals("blocked-cursor")) check(view.getCursor().getType() == Material.STONE,
                "blocked craft replaced the cursor");
        }

        try (var conn = openStorageConnection(); var sql = conn.prepareStatement(
            "SELECT slots FROM nexus_upgrades WHERE world_group = ? AND uuid = ?")) {
            sql.setString(1, UPGRADE_GROUP);
            sql.setString(2, player.getUniqueId().toString());
            try (var rows = sql.executeQuery()) {
                check((rows.next() ? rows.getInt(1) : 0) == resultSlots, "wrong durable capacity after " + attempt.name());
            }
        } catch (Exception failure) {
            throw new IllegalStateException("Could not verify persisted craft for " + attempt.name(), failure);
        }
        player.sendMessage("Nexus craft verified " + attempt.name());
        getLogger().info("P1_14_CRAFT_PASS " + attempt.name());
        upgradeCase = null;
        if (upgradeDrop != null) upgradeDrop.remove();
        // Release the fixture's contents before another case starts. A full inventory must not prevent its cleanup.
        grid.setMatrix(new ItemStack[9]);
        view.setCursor(null);
        player.closeInventory();
        inv.clear();
        later(2, "next native upgrade", () -> checkUpgradeCrafts(cases, complete));
    }

    private boolean observeGiveDrop;
    private boolean vetoGiveDrop;
    private Item commandGiveDrop;

    @EventHandler(ignoreCancelled = true)
    public void onCommandGiveDrop(ItemSpawnEvent event) {
        if (!observeGiveDrop || !NexusItem.isNexusItem(event.getEntity().getItemStack())) return;
        commandGiveDrop = event.getEntity();
        if (vetoGiveDrop) event.setCancelled(true);
    }

    private void commandIdentityChecks() {
        var inventory = player.getInventory();
        ItemStack[] original = inventory.getContents();
        Locale originalLocale = Locale.getDefault();
        var use = player.addAttachment(this, "blocknexus.use", true);
        var adjust = player.addAttachment(this, "blocknexus.admin.adjust", true);
        String name = player.getName();
        var id = player.getUniqueId();
        var storage = nexus.getStorageManager();
        String group = nexus.getWorldGroupName(player);
        int originalBalance = storage.getAmount(TrackingMode.SERVER, group, id, "DIRT");
        try {
            inventory.clear();
            Locale.setDefault(Locale.forLanguageTag("tr-TR"));
            check(command("nexus", "GIVE " + name.substring(0, name.length() - 1)).stream()
                    .anyMatch(line -> line.contains("exact name or UUID"))
                && !hasDeliveredNexus(), "partial give targeted a real player");
            check(command("nexus", "GIVE " + name.toUpperCase(Locale.ROOT)).stream()
                    .anyMatch(line -> line.contains("Gave a Nexus"))
                && hasDeliveredNexus(), "exact give failed under a Turkish server locale");
            check(nexus.getCommand("nexus").tabComplete(player, "nexus", new String[]{"SOUNDS", "DIS"}).contains("disable"),
                "sound aliases are missing from completion");
            check(player.performCommand("nexus SOUNDS STATUS"), "the sounds alias did not dispatch");
            check(admin("WORLD-GROUPS SHOW unknown-command-probe").stream()
                    .anyMatch(line -> line.contains("Unknown Multidimensional Nexus")),
                "world-group show accepted an unknown group");

            inventory.clear();
            ItemStack[] full = inventory.getStorageContents();
            Arrays.setAll(full, ignored -> new ItemStack(Material.STONE, 64));
            inventory.setStorageContents(full);
            observeGiveDrop = true;
            vetoGiveDrop = true;
            var denied = command("nexus", "give " + id);
            check(commandGiveDrop != null && !commandGiveDrop.isValid() && !hasDeliveredNexus()
                    && denied.stream().anyMatch(line -> line.contains("Could not deliver"))
                    && denied.stream().noneMatch(line -> line.contains("Gave a Nexus") || line.contains("Dropped a Nexus")),
                "cancelled full-inventory drop reported success");
            vetoGiveDrop = false;
            commandGiveDrop = null;
            var dropped = command("nexus", "give " + id);
            check(commandGiveDrop != null && commandGiveDrop.isValid() && !hasDeliveredNexus()
                && dropped.stream().anyMatch(line -> line.contains("Dropped a Nexus")),
                "full inventory did not use a confirmed drop");

            storage.setAmount(TrackingMode.SERVER, group, id, "DIRT", 3);
            String set = "nexusadmin SET " + name + " DIRT 2 " + group + " SERVER";
            check(player.performCommand(set), "could not prepare a scoped command preview");
            adjust.setPermission("blocknexus.admin.adjust", false);
            check(nexus.getCommand("nexusadmin").tabComplete(player, "nexusadmin", new String[]{"SE"}).isEmpty()
                && player.performCommand(set + " CONFIRM")
                && storage.getAmount(TrackingMode.SERVER, group, id, "DIRT") == 3,
                "command completion or confirmation ignored revoked permission");
            adjust.setPermission("blocknexus.admin.adjust", true);
            check(player.performCommand(set + " CONFIRM")
                    && storage.getAmount(TrackingMode.SERVER, group, id, "DIRT") == 2,
                "re-authorized confirmation did not use the same UUID and scope");
            getLogger().info("COMMAND_IDENTITIES_AND_DELIVERY_PASS");
        } finally {
            Locale.setDefault(originalLocale);
            observeGiveDrop = false;
            vetoGiveDrop = false;
            if (commandGiveDrop != null) commandGiveDrop.remove();
            commandGiveDrop = null;
            inventory.setContents(original);
            storage.setAmount(TrackingMode.SERVER, group, id, "DIRT", originalBalance);
            player.removeAttachment(use);
            player.removeAttachment(adjust);
        }
    }

    private boolean hasDeliveredNexus() {
        return Arrays.stream(player.getInventory().getContents()).anyMatch(NexusItem::isNexusItem);
    }

    private void onlineAdminScope() {
        var storage = nexus.getStorageManager();
        var target = player.getUniqueId();
        String defaultGroup = nexus.getDefaultWorldGroupName();
        admin("set NexusProbe STONE 11");
        check(storage.getAmount(TrackingMode.PLAYER, defaultGroup, target, "STONE") == 11, "online scope did not use the active ledger");

        check(nexus.createWorldGroup(BUILDERS), "could not create builders group");
        String world = player.getWorld().getName();
        check(nexus.assignWorldToWorldGroup(world, BUILDERS), "could not assign the test world");
        check(nexus.getWorldGroupName(player).equals(BUILDERS), "player is outside builders");
        admin("set NexusProbe STONE 7 BUILDERS player");
        admin("set NexusProbe STONE 19 builders server");
        admin("add NexusProbe STONE 99");
        admin("add NexusProbe STONE 99 builderz player");
        admin("add NexusProbe STONE 99 builders unknown");
        admin("add 1-1-1-1-1 STONE 99 builders player");
        check(storage.getAmount(TrackingMode.PLAYER, BUILDERS, target, "STONE") == 7, "ambiguous or invalid scope accepted");
        check(storage.getAmount(TrackingMode.SERVER, BUILDERS, target, "STONE") == 19, "server ledger selected incorrectly");
        admin("set NexusProbe STONE 3 builders player");
        check(storage.getAmount(TrackingMode.PLAYER, BUILDERS, target, "STONE") == 7, "lowered balance before confirmation");
        admin("set " + target + " STONE 3 builders server confirm");
        check(storage.getAmount(TrackingMode.SERVER, BUILDERS, target, "STONE") == 19, "mismatched confirmation changed a ledger");
        admin("set " + target + " STONE 3 builders player confirm");
        check(storage.getAmount(TrackingMode.PLAYER, BUILDERS, target, "STONE") == 3, "exact reduction confirmation failed");
        admin("add NexusProbe STONE -1 builders player");
        check(storage.getAmount(TrackingMode.PLAYER, BUILDERS, target, "STONE") == 3, "negative add ran before confirmation");
        admin("add " + target + " STONE -1 builders player confirm");
        check(storage.getAmount(TrackingMode.PLAYER, BUILDERS, target, "STONE") == 2, "negative add did not apply to the selected ledger");
        check(admin("merge NexusProbe builderz").stream().anyMatch(line -> line.contains("Unknown or ambiguous")),
            "unknown group was accepted");
        check(admin("merge NexusProbe " + defaultGroup).stream().anyMatch(line -> line.contains("no eligible blocks")),
            "empty source could replace a player ledger");
        String first = confirmation(admin("merge NexusProbe builders"));
        admin("add NexusProbe STONE 4 builders server");
        String afterDeposit = confirmation(admin(first));
        check(!first.equals(afterDeposit), "server deposit reused a stale code");
        admin(first);
        check(storage.getAmount(TrackingMode.PLAYER, BUILDERS, target, "STONE") == 2,
            "replayed stale confirmation changed the destination");

        admin("add NexusProbe STONE -1 builders player");
        admin("add " + target + " STONE -1 builders player confirm");
        String afterWithdrawal = confirmation(admin(afterDeposit));
        check(!afterDeposit.equals(afterWithdrawal), "player withdrawal reused a stale code");
        check(storage.getAmount(TrackingMode.PLAYER, BUILDERS, target, "STONE") == 1,
            "stale confirmation overwrote a withdrawal");
        check(admin(afterWithdrawal).stream().anyMatch(line -> line.contains("Cloned the server ledger")),
            "fresh confirmation did not commit the merge");
        check(storage.getAmount(TrackingMode.PLAYER, BUILDERS, target, "STONE") == 23, "merge missed the selected scope");
        admin("add NexusProbe STONE 1 builders player");
        admin(afterWithdrawal);
        check(storage.getAmount(TrackingMode.PLAYER, BUILDERS, target, "STONE") == 24,
            "repeated confirmation rewrote a committed merge");
        getLogger().info("ADMIN_MERGE_STALE_AND_REPLAY_PASS");
        admin("reset " + target + " builders player");
        admin("reset " + target + " builders player confirm");
        check(storage.getAmount(TrackingMode.PLAYER, BUILDERS, target, "STONE") == 0, "player reset missed the selected ledger");
        check(storage.getAmount(TrackingMode.SERVER, BUILDERS, target, "STONE") == 23, "player reset changed the server ledger");
        check(nexus.getNexusTrackingManager().getSlotMaterial(BUILDERS, target, 0, Material.AIR) == Material.AIR,
            "player reset did not clear the bound node");
        admin("set NexusProbe STONE 3 builders player");
        check(nexus.createWorldGroup("merge-probe"), "could not create merge-probe group");
        admin("set NexusProbe STONE 15 merge-probe server");
        check(nexus.clearWorldFromWorldGroups(world), "could not restore the default world group");

        originalMaxSlots = nexus.getConfig().getInt("nexus.bins.max");
        updateConfig(Map.of("nexus.bins.max", 46));
        disconnectMerge = confirmation(admin("merge NexusProbe merge-probe"));
        storage.setUpgradedSlotsExact(BUILDERS, target, 46);
        nexus.getNexusTrackingManager().setSlotMaterial(BUILDERS, target, 0, Material.STONE);
        nexus.getNexusTrackingManager().setSlotMaterial(BUILDERS, target, 45, Material.ANDESITE);
        player.addAttachment(this, "blocknexus.admin.inspect", true);
        player.addAttachment(this, "blocknexus.admin.adjust", true);
        check(player.performCommand("nexusadmin inspect " + target + " builders player"), "could not open the scoped admin view");
        check(selectedAdminView().getSize() == 54, "expected a full first page");
        clickAdminView(53);
        later(2, "scoped admin pagination", () -> {
            var page = selectedAdminView();
            check(page.getSize() == 18 && page.getItem(0).getType() == Material.ANDESITE
                && ((NexusAdminInventoryHolder) page.getHolder()).getSlotCount() == 45,
                "page two did not expose the legacy binding beyond the playable cap");
            check(page.getItem(0).getItemMeta().getLore().stream().anyMatch(line -> line.contains("world group builders, player ledger")),
                "the node did not show its selected scope");
            clickAdminView(page.getSize() - 6);
            later(2, "return to unlocked admin nodes", () -> {
                player.closeInventory();
                getLogger().info("ADMIN_ONLINE_SCOPE_PASS");
                menuValueRefreshChecks(this::menuInteractionChecks);
            });
        });
    }

    private void offlineAdminScope() {
        var target = player.getUniqueId();
        check(Bukkit.getPlayer(target) == null, "target remained online");
        var storage = nexus.getStorageManager();
        check(admin(disconnectMerge).stream().anyMatch(line -> line.contains("Cloned the server ledger")),
            "target disconnect invalidated a valid merge");
        check(storage.getAmount(TrackingMode.PLAYER, "merge-probe", target, "STONE") == 15,
            "offline merge did not keep its selected group");
        getLogger().info("ADMIN_MERGE_DISCONNECT_PASS");
        admin("add NexusProbe STONE 200");
        admin("reset " + target);
        admin("add NexusProbe STONE 4 builders player");
        check(storage.getAmount(TrackingMode.PLAYER, BUILDERS, target, "STONE") == 7, "offline name or explicit scope failed");
        check(storage.getAmount(TrackingMode.PLAYER, nexus.getDefaultWorldGroupName(), target, "STONE") == 11,
            "offline edit used the default ledger");
        admin("reset NexusProbe builders server");
        check(storage.getAmount(TrackingMode.SERVER, BUILDERS, target, "STONE") == 23, "reset did not wait for confirmation");
        getLogger().info("ADMIN_OFFLINE_SCOPE_PASS");
    }

    private void reconnectedAdminScope() {
        Object bins = networkCall(nexus.getStorageManager(), "networkedBins", new Class<?>[0]);
        check(networkOffers(bins, player.getUniqueId()).equals(List.of(reconnectInvite)),
            "reconnect replaced or removed the pending invitation");
        Object networking = networkCall(nexus, "getNetworkedBinsGUI", new Class<?>[0]);
        networkCall(networking, "checkPendingInvitations", new Class<?>[0]);
        UUID inviteId = (UUID) networkCall(reconnectInvite, "id", new Class<?>[0]);
        check((boolean) networkCall(bins, "dismissInvitation", new Class<?>[]{UUID.class, UUID.class},
            player.getUniqueId(), inviteId), "could not clear the reconnected invitation");
        getLogger().info("NETWORK_INVITE_RECONNECT_PASS");

        var storage = nexus.getStorageManager();
        var target = player.getUniqueId();
        updateTracking("server");
        player.addAttachment(this, "blocknexus.admin.inspect", true);
        player.addAttachment(this, "blocknexus.admin.adjust", true);
        admin("reset " + target + " builders server confirm");
        check(storage.getAmount(TrackingMode.SERVER, BUILDERS, target, "STONE") == 0, "scoped reset after reconnect failed");
        check(storage.getUpgradedSlots(BUILDERS, target) == 46, "server reset cleared player upgrades");
        check(player.performCommand("nexusadmin inspect " + target), "could not resume the admin view");
        var hiddenPage = selectedAdminView();
        check(hiddenPage.getSize() == 18 && hiddenPage.getItem(0).getType() == Material.ANDESITE
            && hiddenPage.getItem(0).getItemMeta().getLore().stream().anyMatch(line -> line.contains("Outside unlocked capacity")),
            "reconnect lost the selected page, group or mode");
        clickAdminView(hiddenPage.getSize() - 6);
        later(2, "open delete mode on unlocked nodes", () -> {
            clickAdminView(selectedAdminView().getSize() - 8);
            later(2, "scoped delete", this::checkScopedAdminDelete);
        });
    }

    private void checkScopedAdminDelete() {
        var storage = nexus.getStorageManager();
        var target = player.getUniqueId();
        check(selectedAdminView().getItem(0).getItemMeta().getLore().stream().anyMatch(line -> line.contains("click to delete")),
            "delete mode did not preview the action");
        clickAdminView(0);
        check(storage.getAmount(TrackingMode.PLAYER, BUILDERS, target, "STONE") == 0, "GUI delete did not use the held scope");
        check(storage.getAmount(TrackingMode.PLAYER, nexus.getDefaultWorldGroupName(), target, "STONE") == 11,
            "GUI delete changed the default group");
        player.closeInventory();
        updateConfig(Map.of("tracking.mode", "player", "nexus.bins.max", originalMaxSlots));
        getLogger().info("ADMIN_RECONNECT_SCOPE_PASS");
        reconnect();
    }

    private org.bukkit.inventory.Inventory selectedAdminView() {
        var top = player.getOpenInventory().getTopInventory();
        check(top.getHolder() instanceof NexusAdminInventoryHolder holder && holder.getWorldGroup().equals(BUILDERS)
            && holder.getStorageMode() == TrackingMode.PLAYER, "unexpected admin scope");
        return top;
    }

    private void clickAdminView(int slot) {
        var click = new InventoryClickEvent(player.getOpenInventory(), InventoryType.SlotType.CONTAINER, slot,
            ClickType.LEFT, InventoryAction.PICKUP_ALL);
        Bukkit.getPluginManager().callEvent(click);
        check(click.isCancelled(), "admin click was not handled");
    }

    private void menuValueRefreshChecks(Runnable done) {
        UUID id = player.getUniqueId();
        var storage = nexus.getStorageManager();
        var tracking = nexus.getNexusTrackingManager();
        String group = nexus.getWorldGroupName(player);
        Material material = Material.STONE;
        int before = storage.getAmount(TrackingMode.PLAYER, group, id, material.name());
        Material originalBinding = tracking.getSlotMaterial(group, id, 0, Material.AIR);
        ItemStack[] originalContents = Arrays.stream(player.getInventory().getStorageContents())
            .map(stack -> stack == null ? null : stack.clone()).toArray(ItemStack[]::new);
        tracking.setSlotMaterial(group, id, 0, material);
        player.getInventory().setItem(0, NexusItem.create());
        player.getInventory().setItem(1, new ItemStack(material, 4));

        nexus.getNexusGUI().openPersonalNexus(player);
        var personal = player.getOpenInventory();
        check(menuClick(personal, menuHotbar(personal, 1), ClickType.SHIFT_LEFT, InventoryAction.MOVE_TO_OTHER_INVENTORY, false)
            && storage.getAmount(TrackingMode.PLAYER, group, id, material.name()) == before + 4,
            "personal deposit did not apply");
        later(2, "personal balance update in place", () -> {
            check(player.getOpenInventory() == personal && personal.getTopInventory().getItem(0).getItemMeta().getLore()
                .contains("Stored: " + (before + 4)), "personal balance replaced or failed to update the active menu");

            check(player.performCommand("nexusadmin inspect " + id + " " + group + " player"), "could not open balance test view");
            var admin = player.getOpenInventory();
            int remaining = Math.max(0, before + 4 - material.getMaxStackSize());
            check(menuClick(admin, 0, ClickType.LEFT, InventoryAction.PICKUP_ALL, false)
                && storage.getAmount(TrackingMode.PLAYER, group, id, material.name()) == remaining,
                "admin withdrawal did not apply");
            later(2, "admin balance update in place", () -> {
                check(player.getOpenInventory() == admin && admin.getTopInventory().getItem(0).getItemMeta().getLore()
                    .contains("\u00A77Blocks stored: \u00A7b" + remaining), "admin balance replaced or failed to update the active menu");

                int footer = admin.getTopInventory().getSize() - 9;
                check(menuClick(admin, footer + 6, ClickType.LEFT, InventoryAction.PICKUP_ALL, false),
                    "admin navigation click was not protected");
                var chest = Bukkit.createInventory(null, 27);
                var replacement = player.openInventory(chest);
                later(2, "stale admin navigation", () -> {
                    check(player.getOpenInventory() == replacement, "stale admin transition replaced a newer inventory");
                    player.closeInventory();
                    player.getInventory().setStorageContents(originalContents);
                    storage.setAmount(TrackingMode.PLAYER, group, id, material.name(), before);
                    tracking.setSlotMaterial(group, id, 0, originalBinding == Material.AIR ? null : originalBinding);
                    getLogger().info("MENU_VALUES_IN_PLACE_PASS");
                    done.run();
                });
            });
        });
    }

    private void menuInteractionChecks() {
        var storage = nexus.getStorageManager();
        var tracking = nexus.getNexusTrackingManager();
        var target = player.getUniqueId();
        String group = nexus.getDefaultWorldGroupName();
        String world = player.getWorld().getName();
        var use = player.addAttachment(this, "blocknexus.use", true);
        var inspect = player.addAttachment(this, "blocknexus.admin.inspect", true);
        var adjust = player.addAttachment(this, "blocknexus.admin.adjust", true);
        var bins = player.addAttachment(this, "blocknexus.admin.bins", true);

        player.getInventory().setItem(0, NexusItem.create());
        player.getInventory().setItem(1, new ItemStack(Material.STONE, 4));
        tracking.setSlotMaterial(group, target, 0, Material.STONE);
        nexus.getNexusGUI().openPersonalNexus(player);
        var personal = player.getOpenInventory();
        check(personal.getTopInventory().getItem(0).getType() == Material.STONE, "personal control node did not open");
        use.setPermission("blocknexus.use", false);
        assertBlockedMenuActions(personal, "personal use revoked", group, true);
        use.setPermission("blocknexus.use", true);

        check(nexus.setWorldGroupFeature(group, "use", false), "could not disable Nexus use in the active group");
        assertBlockedMenuActions(personal, "personal world group use disabled", group, true);
        check(nexus.setWorldGroupFeature(group, "use", true), "could not restore Nexus use in the active group");
        check(nexus.assignWorldToWorldGroup(world, BUILDERS), "could not change the viewer's world group");
        assertBlockedMenuActions(personal, "personal group changed", BUILDERS, true);
        check(nexus.clearWorldFromWorldGroups(world), "could not restore the default world group");

        updateTracking("server");
        assertBlockedMenuActions(personal, "personal tracking mode changed", group, true);
        updateTracking("player");
        nexus.getNexusGUI().openPersonalNexus(player);
        personal = player.getOpenInventory();
        assertVetoedMenuActions(personal, group);
        assertInertMenuClicks(personal, group);
        int personalBefore = storage.getAmount(TrackingMode.PLAYER, group, target, "STONE");
        check(menuClick(personal, menuHotbar(personal, 1), ClickType.SHIFT_LEFT,
            InventoryAction.MOVE_TO_OTHER_INVENTORY, false), "personal offer was not cancelled for manual transfer");
        check(storage.getAmount(TrackingMode.PLAYER, group, target, "STONE") == personalBefore + 4
            && invCount(Material.STONE) == 0, "authorized personal shift offer did not transfer exactly four");
        check(menuClick(personal, 0, ClickType.RIGHT, InventoryAction.PICKUP_HALF, false),
            "personal withdrawal was not cancelled for manual transfer");
        check(storage.getAmount(TrackingMode.PLAYER, group, target, "STONE") == 0
            && invCount(Material.STONE) == personalBefore + 4, "authorized personal withdrawal failed");
        storage.addAmount(TrackingMode.PLAYER, group, target, "STONE", personalBefore);
        player.getInventory().remove(Material.STONE);
        player.getInventory().setItem(1, new ItemStack(Material.STONE, 4));
        assertBedrockWithdrawalMode(group);

        String command = "nexusadmin inspect " + target + " builders player";
        check(player.performCommand(command), "could not open admin dispatch test view");
        var admin = player.getOpenInventory();
        check(admin.getTopInventory().getHolder() instanceof NexusAdminInventoryHolder, "admin dispatch test view did not open");
        assertBlockedMenuActions(personal, "closed personal session", group, true);
        inspect.setPermission("blocknexus.admin.inspect", false);
        assertBlockedMenuActions(admin, "admin inspect revoked", BUILDERS, true);
        inspect.setPermission("blocknexus.admin.inspect", true);
        adjust.setPermission("blocknexus.admin.adjust", false);
        assertBlockedMenuActions(admin, "admin adjust revoked", BUILDERS, true);
        adjust.setPermission("blocknexus.admin.adjust", true);
        check(nexus.assignWorldToWorldGroup(world, BUILDERS), "could not change the admin viewer's group");
        assertBlockedMenuActions(admin, "admin viewer group changed", BUILDERS, true);
        check(nexus.clearWorldFromWorldGroups(world), "could not restore the admin viewer's group");
        assertVetoedMenuActions(admin, BUILDERS);
        assertInertMenuClicks(admin, BUILDERS);
        int adminBefore = storage.getAmount(TrackingMode.PLAYER, BUILDERS, target, "STONE");
        check(menuClick(admin, menuHotbar(admin, 1), ClickType.SHIFT_LEFT, InventoryAction.MOVE_TO_OTHER_INVENTORY, false)
            && storage.getAmount(TrackingMode.PLAYER, BUILDERS, target, "STONE") == adminBefore + 4,
            "authorized admin shift offer did not reach its selected group");
        check(menuClick(admin, 0, ClickType.LEFT, InventoryAction.PICKUP_ALL, false)
            && storage.getAmount(TrackingMode.PLAYER, BUILDERS, target, "STONE") == 0
            && invCount(Material.STONE) == adminBefore + 4, "authorized admin withdrawal failed");
        storage.addAmount(TrackingMode.PLAYER, BUILDERS, target, "STONE", adminBefore);
        player.getInventory().remove(Material.STONE);
        player.getInventory().setItem(1, new ItemStack(Material.STONE, 4));

        check(nexus.createWorldGroup("menu-probe"), "could not create the temporary admin scope");
        check(player.performCommand("nexusadmin inspect " + target + " menu-probe player"), "could not open temporary scope");
        var removedScope = player.getOpenInventory();
        check(nexus.deleteWorldGroup("menu-probe"), "could not remove the open admin scope");
        assertBlockedMenuActions(removedScope, "admin scope removed", "menu-probe", true);

        for (String title : List.of(personal.getTitle(), admin.getTitle())) {
            var unrelated = Bukkit.createInventory(null, 18, title);
            unrelated.setItem(0, new ItemStack(Material.STONE));
            player.openInventory(unrelated);
            assertBlockedMenuActions(player.getOpenInventory(), "unrelated inventory with matching title", group, false);
        }
        getLogger().info("PERSONAL_MENU_DISPATCH_PASS");

        check(player.performCommand(command), "could not reopen the scoped admin view");
        var editable = player.getOpenInventory();
        int toolRow = editable.getTopInventory().getSize() - 9;
        check(menuClick(editable, toolRow, ClickType.LEFT, InventoryAction.PICKUP_ALL, false), "unlock tool was not protected");
        later(2, "admin menu modes", () -> {
            var slotView = player.getOpenInventory();
            check(slotView.getTopInventory().getHolder() instanceof NexusAdminInventoryHolder holder
                && holder.getSlotToolMode().name().equals("UNLOCK"), "unlock tool did not activate");
            int slots = storage.getUpgradedSlots(BUILDERS, target);
            bins.setPermission("blocknexus.admin.bins", false);
            assertBlockedMenuActions(slotView, "admin slot tool permission revoked", BUILDERS, true);
            check(storage.getUpgradedSlots(BUILDERS, target) == slots, "revoked slot tool changed the slot count");
            bins.setPermission("blocknexus.admin.bins", true);
            check(menuClick(slotView, slotView.getTopInventory().getSize() - 8, ClickType.LEFT,
                InventoryAction.PICKUP_ALL, false), "delete tool was not protected");
            later(2, "admin delete mode dispatch", () -> {
                var deleteView = player.getOpenInventory();
                check(deleteView.getTopInventory().getHolder() instanceof NexusAdminInventoryHolder holder
                    && holder.getMode().name().equals("DELETE"), "delete tool did not activate");
                assertInertMenuClicks(deleteView, BUILDERS);
                assertNoMenuOffer(deleteView, BUILDERS);
                int balance = storage.getAmount(TrackingMode.PLAYER, BUILDERS, target, "STONE");
                deleteView.setCursor(new ItemStack(Material.STONE, 3));
                check(menuClick(deleteView, 0, ClickType.LEFT, InventoryAction.SWAP_WITH_CURSOR, false)
                    && deleteView.getCursor().getAmount() == 3
                    && storage.getAmount(TrackingMode.PLAYER, BUILDERS, target, "STONE") == balance,
                    "a cursor offer triggered delete mode");
                deleteView.setCursor(null);
                player.closeInventory();
                player.getInventory().clear();
                player.removeAttachment(use);
                player.removeAttachment(inspect);
                player.removeAttachment(adjust);
                player.removeAttachment(bins);
                getLogger().info("ADMIN_MENU_DISPATCH_PASS");
                try {
                    adminTransferChecks();
                    bindingEditionChecks();
                    bindingCapacityChecks(command);
                } catch (Exception failure) {
                    throw new IllegalStateException("Could not complete the admin transfer checks", failure);
                }
            });
        });
    }

    private void beginCreativeGestures() {
        player.setGameMode(GameMode.CREATIVE);
        var inventory = player.getInventory();
        inventory.setItem(0, NexusItem.create());
        inventory.setItem(1, new ItemStack(Material.DIAMOND, 4));
        inventory.setItem(2, new ItemStack(Material.EMERALD, 6));
        var ordinaryCreative = new InventoryCreativeEvent(player.getOpenInventory(), InventoryType.SlotType.QUICKBAR,
            37, new ItemStack(Material.DIRT));
        Bukkit.getPluginManager().callEvent(ordinaryCreative);
        check(!ordinaryCreative.isCancelled(), "Creative replacement outside the Nexus menu was blocked");

        nexus.getNexusGUI().openPersonalNexus(player);
        var view = player.getOpenInventory();
        check(view.getTopInventory().getItem(0) != null, "creative probe did not open a real Nexus menu with an icon");
        var cursor = new ItemStack(Material.PAPER, 7);
        view.setCursor(cursor.clone());
        var topBefore = snapshot(view.getTopInventory().getContents());
        var inventoryBefore = snapshot(inventory.getContents());

        check(menuClick(view, 0, ClickType.MIDDLE, InventoryAction.CLONE_STACK, false),
            "middle-click was not cancelled");
        var replacement = new InventoryCreativeEvent(view, InventoryType.SlotType.CONTAINER, 0, new ItemStack(Material.DIRT, 3));
        Bukkit.getPluginManager().callEvent(replacement);
        check(replacement.isCancelled() && replacement.getCursor().equals(new ItemStack(Material.DIRT, 3)),
            "the Creative replacement payload was accepted or overwritten");
        check(cursor.equals(view.getCursor()) && Arrays.equals(topBefore, view.getTopInventory().getContents())
            && Arrays.equals(inventoryBefore, inventory.getContents()), "a rejected gesture altered the cursor or inventory");

        gestureMenu = view;
        player.updateInventory();
        player.sendMessage("Nexus creative gesture probe");
        awaitCreativeGestures(cursor, topBefore, inventoryBefore, 50);
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void observeCreativeGestures(InventoryClickEvent event) {
        if (gestureMenu == null || !player.equals(event.getWhoClicked())) return;
        run("creative gesture packet", () -> {
            if (event.getView() == gestureMenu && event.getClick() == ClickType.MIDDLE) {
                check(event.isCancelled(), "the middle-click packet was accepted");
                menuMiddleClicks++;
            } else if (event instanceof InventoryCreativeEvent creative && (event.getRawSlot() == 37 || event.getRawSlot() == 38)) {
                check(event.getView() != gestureMenu, "the Creative packet did not use the underlying player inventory view");
                check(event.isCancelled(), "the Creative replacement packet was accepted");
                var replacement = creative.getCursor();
                if (event.getRawSlot() == 37) {
                    check(replacement == null || replacement.getType().isAir(), "the clear proposal was overwritten");
                } else {
                    check(gestureMenu.getTopInventory().getItem(0).equals(replacement), "the icon proposal was overwritten");
                }
                creativeReplacements++;
            }
        });
    }

    private void awaitCreativeGestures(ItemStack cursor, ItemStack[] top, ItemStack[] inventory, int remainingChecks) {
        if (menuMiddleClicks < 1 || creativeReplacements < 2) {
            check(remainingChecks > 0, "the packet probe did not see all three gestures");
            later(2, "await creative gestures", () -> awaitCreativeGestures(cursor, top, inventory, remainingChecks - 1));
            return;
        }
        later(3, "creative gesture inventory custody", () -> {
            check(menuClick(gestureMenu, menuHotbar(gestureMenu, 1), ClickType.MIDDLE, InventoryAction.NOTHING, false),
                "middle-click with an occupied cursor was not cancelled");
            check(cursor.equals(gestureMenu.getCursor()), "rejected packets changed the server cursor");
            check(Arrays.equals(top, gestureMenu.getTopInventory().getContents()), "a display item was copied or removed");
            check(Arrays.equals(inventory, player.getInventory().getContents()), "a player item was copied or removed");
            gestureMenu.setCursor(null);
            gestureMenu = null;
            player.closeInventory();
            getLogger().info("NEXUS_CREATIVE_GESTURES_PASS");
            placementScopeProbe = new PlacementScopeProbe(this);
            placementScopeProbe.start();
        });
    }

    @EventHandler(priority = EventPriority.HIGHEST)
    public void changeScopeDuringPlacement(BlockPlaceEvent event) {
        if (!event.getPlayer().equals(player) || !isPreview(event.getItemInHand())) return;
        if (placementScopeProbe != null) run("boundary inside BlockPlaceEvent", placementScopeProbe::afterBlockAuthorization);
        if (reloadProbe != null) run("reload inside BlockPlaceEvent", () -> reloadProbe.duringPlacement(event));
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void changeScopeDuringNativeDrop(PlayerDropItemEvent event) {
        var scope = placementScopeProbe;
        if (scope == null || !event.getPlayer().equals(player) || !isPreview(event.getItemDrop().getItemStack())) return;
        run("boundary inside PlayerDropItemEvent", () -> scope.afterDropAuthorization(event));
    }

    @EventHandler(priority = EventPriority.LOWEST)
    public void checkPlacementWorldInventory(PlayerChangedWorldEvent event) {
        var scope = placementScopeProbe;
        if (scope == null || !event.getPlayer().equals(player) || !player.getWorld().equals(scope.destinationWorld)) return;
        run("Nexus custody before world inventory switching", () -> scope.assertRestored("world inventory boundary"));
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void switchModeInventory(PlayerGameModeChangeEvent event) {
        var scope = placementScopeProbe;
        if (scope == null || scope.otherProfile == null || !event.getPlayer().equals(player)) return;
        var inventory = player.getInventory();
        var outgoing = inventory.getContents();
        inventory.setContents(scope.otherProfile);
        scope.otherProfile = outgoing;
    }

    private static final class PlacementScopeProbe {
        private static final String ORIGIN = "placement-origin";
        private static final String DESTINATION = "placement-next";
        private final PaperSmokeProbe probe;
        private final Player player;
        private final NexusPlugin nexus;
        private final World originalWorld;
        private final World destinationWorld;
        private final Location station;
        private final Block support;
        private final UUID playerId;
        private PermissionAttachment use;
        private PermissionAttachment place;
        private Runnable blockBoundary;
        private ItemStack[] otherProfile;
        private Item dropped;
        private boolean dropCancelled;

        PlacementScopeProbe(PaperSmokeProbe probe) {
            this.probe = probe;
            this.player = probe.player;
            this.nexus = probe.nexus;
            originalWorld = player.getWorld();
            destinationWorld = vanillaDimension("the_nether");
            station = new Location(originalWorld, 9.5, 150, 8.5);
            support = originalWorld.getBlockAt(11, 149, 8);
            playerId = player.getUniqueId();
        }

        void start() {
            use = player.addAttachment(probe, "blocknexus.use", true);
            place = player.addAttachment(probe, "blocknexus.place", true);
            player.setGameMode(GameMode.SURVIVAL);
            originalWorld.getBlockAt(9, 149, 8).setType(Material.STONE, false);
            support.setType(Material.STONE, false);
            check(player.teleport(station), "could not enter placement fixture");
            check(nexus.createWorldGroup(ORIGIN) && nexus.createWorldGroup(DESTINATION)
                && nexus.assignWorldToWorldGroup(originalWorld.getName(), ORIGIN)
                && nexus.assignWorldToWorldGroup(destinationWorld.getName(), DESTINATION), "could not create placement scopes");
            var storage = nexus.getStorageManager();
            for (String group : List.of(ORIGIN, DESTINATION)) {
                nexus.getNexusTrackingManager().setSlotMaterial(group, playerId, 0, BLOCK);
                storage.setAmount(TrackingMode.PLAYER, group, playerId, BLOCK.name(), 10);
                storage.setAmount(TrackingMode.SERVER, group, playerId, BLOCK.name(), 30);
            }
            probe.later(8, "game mode inventory switch", this::switchProfiles);
        }

        private void switchProfiles() {
            probe.equipProjection();
            otherProfile = new ItemStack[player.getInventory().getSize()];
            player.setGameMode(GameMode.CREATIVE);
            check(player.getGameMode() == GameMode.CREATIVE && isDeliveredNexus(otherProfile[0]),
                "game mode switch saved a projection instead of the original Nexus");
            probe.later(3, "return to Survival inventory", () -> {
                check(probe.countInventoryNexus() == 0, "Nexus leaked into Creative");
                player.setGameMode(GameMode.SURVIVAL);
                otherProfile = null;
                check(player.getGameMode() == GameMode.SURVIVAL, "could not return to Survival");
                assertRestored("game mode inventory switch");
                nativeBlock(false, this::fallbackBlock);
            });
        }

        private int owned(TrackingMode mode, String group) {
            return nexus.getStorageManager().getAmount(mode, group, playerId, BLOCK.name());
        }

        private int origin() {
            return owned(TrackingMode.PLAYER, ORIGIN);
        }

        private void assertAlternateLedgers() {
            check(owned(TrackingMode.PLAYER, DESTINATION) == 10
                && owned(TrackingMode.SERVER, DESTINATION) == 30 && owned(TrackingMode.SERVER, ORIGIN) == 30,
                "a placement debited a later world group or tracking mode");
        }

        private void nativeBlock(boolean creative, Runnable complete) {
            player.setGameMode(creative ? GameMode.CREATIVE : GameMode.SURVIVAL);
            Block target = support.getRelative(BlockFace.UP);
            target.setType(Material.AIR, false);
            probe.equipProjection();
            int before = origin();
            blockBoundary = creative ? () -> player.setGameMode(GameMode.SURVIVAL) : () -> {
                check(nexus.assignWorldToWorldGroup(originalWorld.getName(), DESTINATION), "could not switch world group during placement");
                probe.updateTracking("server");
            };
            player.sendMessage("Nexus placement probe place " + support.getX() + " " + support.getY() + " " + support.getZ());
            probe.later(14, "native placement scope", () -> {
                check(blockBoundary == null && target.getType() == BLOCK, "the real placement packet did not place the selected block");
                check(origin() == before - (creative ? 0 : 1), "placement used the later group or charged the later game mode");
                assertAlternateLedgers();
                assertRestored("block boundary");
                if (!creative) {
                    check(nexus.assignWorldToWorldGroup(originalWorld.getName(), ORIGIN), "could not restore placement group");
                    probe.updateTracking("player");
                }
                complete.run();
            });
        }

        void afterBlockAuthorization() {
            var change = blockBoundary;
            check(change != null, "unsolicited block placement during scope probe");
            blockBoundary = null;
            change.run();
        }

        private void fallbackBlock() {
            Block target = support.getRelative(BlockFace.UP);
            target.setType(Material.AIR, false);
            var replaced = target.getState();
            probe.equipProjection();
            int before = origin();
            blockBoundary = () -> check(nexus.assignWorldToWorldGroup(originalWorld.getName(), DESTINATION),
                "could not switch scope during a block event without prior interaction");
            target.setType(BLOCK, false);
            var event = new BlockPlaceEvent(target, replaced, support, player.getInventory().getItemInMainHand().clone(),
                player, true, EquipmentSlot.HAND);
            Bukkit.getPluginManager().callEvent(event);
            check(!event.isCancelled() && blockBoundary == null && origin() == before - 1, "fallback block debit used the later scope");
            player.getInventory().setItem(0, null);
            probe.later(3, "restore custody after fallback placement", () -> {
                assertAlternateLedgers();
                assertRestored("fallback block boundary");
                check(nexus.assignWorldToWorldGroup(originalWorld.getName(), ORIGIN), "could not restore fallback placement scope");
                pendingAcrossWorld();
            });
        }

        private void pendingAcrossWorld() {
            probe.equipProjection();
            reserveNativeUse();
            int before = origin();
            // Model an item interaction whose native effect consumes the preview without firing BlockPlaceEvent.
            player.getInventory().setItem(0, null);
            check(player.teleport(destinationWorld.getSpawnLocation()), "could not change worlds with pending use");
            probe.later(3, "settle a consumed use across a world change", () -> {
                check(origin() == before - 1, "pending use was discarded or charged in the destination");
                assertAlternateLedgers();
                assertRestored("world boundary");
                check(player.teleport(station), "could not return from the destination");
                probe.later(5, "exercise Creative placement", () -> nativeBlock(true, this::permissionAndNodeBoundaries));
            });
        }

        private void reserveNativeUse() {
            var event = new PlayerInteractEvent(player, Action.RIGHT_CLICK_BLOCK,
                player.getInventory().getItemInMainHand(), support, BlockFace.UP, EquipmentSlot.HAND);
            Bukkit.getPluginManager().callEvent(event);
            check(event.useItemInHand() != org.bukkit.event.Event.Result.DENY, "placement use was not accepted");
        }

        private void permissionAndNodeBoundaries() {
            probe.equipProjection();
            reserveNativeUse();
            int before = origin();
            place.setPermission("blocknexus.place", false);
            probe.later(3, "discard an unconsumed use on permission change", () -> {
                check(origin() == before, "permission change charged an unconsumed use");
                assertRestored("permission boundary");
                place.setPermission("blocknexus.place", true);
                probe.equipProjection();
                nexus.getNexusTrackingManager().setSlotMaterial(ORIGIN, playerId, 0, null);
                probe.later(3, "end placement after unbinding a stocked node", () -> {
                    check(origin() == before, "unbinding changed stocked placement balance");
                    assertRestored("node boundary");
                    removeConfiguredServerNode();
                    linkForDrops();
                });
            });
        }

        private void removeConfiguredServerNode() {
            String materials = "tracking.server-bins.materials";
            Object original = nexus.getConfig().get(materials);
            probe.updateConfig(Map.of("tracking.mode", "server", materials, List.of(BLOCK.name())));
            probe.equipProjection();
            probe.updateConfig(Map.of(materials, List.of("STONE")));
            assertRestored("server node configuration boundary");
            assertAlternateLedgers();
            probe.updateConfig(Map.of("tracking.mode", "player", materials, original));
        }

        private void linkForDrops() {
            var storage = nexus.getStorageManager();
            var tracking = nexus.getNexusTrackingManager();
            var peer = UUID.randomUUID();
            tracking.setSlotMaterial(ORIGIN, playerId, 0, BLOCK);
            tracking.setSlotMaterial(ORIGIN, peer, 0, BLOCK);
            storage.setAmount(TrackingMode.PLAYER, ORIGIN, playerId, BLOCK.name(), 0);
            storage.setAmount(TrackingMode.PLAYER, ORIGIN, peer, BLOCK.name(), 12);

            Object bins = networkCall(storage, "networkedBins", new Class<?>[0]);
            Object bin = networkCall(bins, "bin", new Class<?>[]{UUID.class, Material.class}, playerId, BLOCK);
            var types = new Class<?>[]{UUID.class, bin.getClass()};
            check((boolean) networkCall(bins, "invite", new Class<?>[]{UUID.class, UUID.class, bin.getClass()}, peer, playerId, bin),
                "could not invite the placement fixture to a network");
            Object invite = networkOffers(bins, playerId).getFirst();
            Object gui = networkCall(nexus, "getNetworkedBinsGUI", new Class<?>[0]);
            probe.openFixtureInvitation(gui, BLOCK, invite);
            check(probe.menuClick(player.getOpenInventory(), 21, ClickType.LEFT, InventoryAction.PICKUP_ALL, false),
                "could not accept the placement network invitation");
            probe.awaitNetworkState(() -> (boolean) networkCall(bins, "linked", types, playerId, bin), 60, () -> {
                player.closeInventory();
                nativeDrop(false, false, () -> nativeDrop(true, false, () -> nativeDrop(false, true, () -> {
                    check(storage.getAmount(TrackingMode.PLAYER, ORIGIN, peer, BLOCK.name()) == 12 && origin() == -2,
                        "native drops did not debit exactly two blocks against the connected ledger");
                    check((long) networkCall(bins, "total", types, playerId, bin) == 10, "linked pool lost the wrong amount");
                    finish();
                })));
            });
        }

        private void nativeDrop(boolean creative, boolean cancelled, Runnable complete) {
            player.setGameMode(creative ? GameMode.CREATIVE : GameMode.SURVIVAL);
            probe.equipProjection();
            int before = origin();
            dropCancelled = cancelled;
            dropped = null;
            player.sendMessage("Nexus placement probe " + (creative ? "drop-stack" : "drop"));
            probe.later(14, "native drop scope", () -> {
                check(dropped != null && dropped.isValid() != cancelled, "native drop spawn did not match its outcome");
                if (!cancelled) {
                    check(dropped.getItemStack().equals(new ItemStack(BLOCK)), "drop did not deliver one plain block");
                    dropped.remove();
                }
                check(origin() == before - (cancelled ? 0 : 1), "native drop charged the wrong scoped amount");
                assertAlternateLedgers();
                assertRestored("drop boundary");
                check(nexus.assignWorldToWorldGroup(originalWorld.getName(), ORIGIN), "could not restore the drop's original scope");
                complete.run();
            });
        }

        void afterDropAuthorization(PlayerDropItemEvent event) {
            dropped = event.getItemDrop();
            check(nexus.assignWorldToWorldGroup(originalWorld.getName(), DESTINATION), "could not switch group between drop and spawn");
            if (dropCancelled) event.setCancelled(true);
        }

        private void assertRestored(String action) {
            check(!nexus.getNexusModeManager().isPlacementModeEnabled(playerId),
                action + " left the stale placement armed");
            probe.assertInventoryCustody(action);
        }

        private void finish() {
            check(nexus.assignWorldToWorldGroup(originalWorld.getName(), nexus.getDefaultWorldGroupName())
                && nexus.clearWorldFromWorldGroups(destinationWorld.getName())
                && nexus.deleteWorldGroup(ORIGIN) && nexus.deleteWorldGroup(DESTINATION), "could not restore the placement fixture scope");
            place.remove();
            use.remove();
            player.getInventory().clear();
            probe.placementScopeProbe = null;
            probe.getLogger().info("P1_16_PLACEMENT_SCOPE_PASS");
            probe.pickerProbe = new PickerProbe(probe);
            probe.pickerProbe.start();
        }
    }

    private record PickCase(String name, int stock, int loose, boolean bound, boolean allowed, boolean attunes) {}

    private static final class PickerProbe {
        private static final String GROUP = "picker-probe";
        private static final Material SELECTED = Material.GRANITE;
        private static final Material DECOY = Material.DIORITE;
        private static final int LOOSE_SLOT = 3;

        private final PaperSmokeProbe probe;
        private final Player player;
        private final NexusPlugin nexus;
        private final UUID owner;
        private final World world;
        private final String previousGroup;
        private final Block selected;
        private final Block decoy;
        private PermissionAttachment use;
        private PermissionAttachment place;
        private int picks;
        private Block pickedBlock;
        private boolean cancelled;
        private boolean pickedEntity;

        PickerProbe(PaperSmokeProbe probe) {
            this.probe = probe;
            player = probe.player;
            nexus = probe.nexus;
            owner = player.getUniqueId();
            world = player.getWorld();
            previousGroup = nexus.getWorldGroupName(player);
            selected = world.getBlockAt(11, 151, 8);
            decoy = world.getBlockAt(9, 151, 10);
        }

        void start() {
            use = player.addAttachment(probe, "blocknexus.use", true);
            place = player.addAttachment(probe, "blocknexus.place", true);
            player.setGameMode(GameMode.SURVIVAL);
            check(nexus.createWorldGroup(GROUP) && nexus.assignWorldToWorldGroup(world.getName(), GROUP),
                "could not configure the Pick Block ledger");
            var storage = nexus.getStorageManager();
            storage.setUpgradedSlotsExact(GROUP, owner, 2);
            storage.setAmount(TrackingMode.PLAYER, GROUP, owner, DECOY.name(), 12);
            nexus.getNexusTrackingManager().setSlotMaterial(GROUP, owner, 1, DECOY);
            selected.setType(SELECTED, false);
            decoy.setType(DECOY, false);
            var standing = new Location(world, 9.5, 150, 8.5, 0, 0);
            check(player.teleport(standing), "could not position the Pick Block client");
            var cases = List.of(
                new PickCase("STOCKED", 5, 0, true, true, true),
                new PickCase("EMPTY", 0, 0, true, true, false),
                new PickCase("LOOSE", 0, 4, true, true, true),
                new PickCase("DENIED", 6, 3, true, false, false),
                new PickCase("UNBOUND", 7, 3, false, true, false)
            ).iterator();
            probe.later(5, "Pick Block controls", () -> pickNext(cases));
        }

        void recordPick(PlayerEvent event) throws ReflectiveOperationException {
            picks++;
            cancelled = ((Cancellable) event).isCancelled();
            pickedEntity = event.getClass().getSimpleName().equals("PlayerPickEntityEvent");
            if (!pickedEntity) pickedBlock = (Block) event.getClass().getMethod("getBlock").invoke(event);
        }

        private void resetHeldItem() {
            nexus.disablePlacementMode(player);
            var inventory = player.getInventory();
            inventory.clear();
            inventory.setHeldItemSlot(0);
            inventory.setItem(0, NexusItem.create());
            picks = 0;
            pickedBlock = null;
            cancelled = false;
            pickedEntity = false;
        }

        private int balance(Material material) {
            return nexus.getStorageManager().getAmount(TrackingMode.PLAYER, GROUP, owner, material.name());
        }

        private void pickNext(Iterator<PickCase> cases) {
            if (!cases.hasNext()) {
                pickEntity();
                return;
            }
            var scenario = cases.next();
            resetHeldItem();
            place.setPermission("blocknexus.place", scenario.allowed());
            var inventory = player.getInventory();
            if (scenario.loose() > 0) inventory.setItem(LOOSE_SLOT, new ItemStack(SELECTED, scenario.loose()));
            nexus.getNexusTrackingManager().setSlotMaterial(GROUP, owner, 0, scenario.bound() ? SELECTED : null);
            nexus.getStorageManager().setAmount(TrackingMode.PLAYER, GROUP, owner, SELECTED.name(), scenario.stock());
            var aimed = player.getTargetBlockExact(5);
            check(decoy.equals(aimed), "the crosshair decoy was not in the player's ray");
            player.sendMessage("Nexus pick probe block " + selected.getX() + " " + selected.getY() + " " + selected.getZ());
            probe.later(14, "native Pick Block " + scenario.name(), () -> {
                check(picks == 1 && selected.equals(pickedBlock), "Paper did not dispatch the selected block for " + scenario.name());
                check(cancelled == scenario.attunes(), "wrong cancellation for " + scenario.name());
                check(balance(DECOY) == 12, "Pick Block used the crosshair instead of the selected block");
                if (scenario.attunes()) {
                    var state = nexus.getValidatedPlacementState(player);
                    check(state != null && state.material() == SELECTED, "Nexus did not attune to the selected block");
                    check(inventory.getHeldItemSlot() == 0 && isPreview(inventory.getItemInMainHand())
                        && inventory.getItemInMainHand().getType() == SELECTED,
                        "native pick replaced the Nexus projection or left it out of hand");
                    check(balance(SELECTED) == scenario.stock() + scenario.loose()
                        && (scenario.loose() == 0 || inventory.getItem(LOOSE_SLOT) == null),
                        "Nexus did not absorb the loose inventory blocks through normal activation");
                } else {
                    check(!nexus.getNexusModeManager().isPlacementModeEnabled(owner) && balance(SELECTED) == scenario.stock()
                        && NexusItem.isNexusItem(inventory.getItem(0)), "failed pick changed the Nexus");
                    if (scenario.loose() > 0) {
                        check(inventory.getHeldItemSlot() == LOOSE_SLOT && inventory.getItemInMainHand().getType() == SELECTED
                            && inventory.getItemInMainHand().getAmount() == scenario.loose(),
                            "vanilla did not select the player's existing blocks");
                    } else {
                        check(inventory.getHeldItemSlot() == 0 && NexusItem.isNexusItem(inventory.getItemInMainHand()),
                            "an empty Survival pick changed the player's selected item");
                    }
                }
                probe.getLogger().info("P1_17_PICK_" + scenario.name() + "_PASS");
                pickNext(cases);
            });
        }

        private void pickEntity() {
            resetHeldItem();
            place.setPermission("blocknexus.place", true);
            var inventory = player.getInventory();
            inventory.setItem(LOOSE_SLOT, new ItemStack(Material.ARMOR_STAND));
            var stand = world.spawn(new Location(world, 8.5, 150, 8.5), ArmorStand.class,
                entity -> entity.setGravity(false));
            player.sendMessage("Nexus pick probe entity " + stand.getEntityId());
            probe.later(14, "native entity pick beside a stocked block", () -> {
                check(picks == 1 && pickedEntity && !cancelled, "the block handler intercepted a native entity pick");
                check(!nexus.getNexusModeManager().isPlacementModeEnabled(owner)
                    && inventory.getHeldItemSlot() == LOOSE_SLOT && inventory.getItemInMainHand().getType() == Material.ARMOR_STAND,
                    "vanilla did not select the player's existing armor stand");
                stand.remove();
                probe.getLogger().info("P1_17_PICK_ENTITY_PASS");
                finish();
            });
        }

        private void finish() {
            nexus.disablePlacementMode(player);
            player.getInventory().clear();
            check(nexus.assignWorldToWorldGroup(world.getName(), previousGroup) && nexus.deleteWorldGroup(GROUP),
                "could not restore the Pick Block fixture scope");
            place.remove();
            use.remove();
            probe.pickerProbe = null;
            probe.reloadProbe = new ReloadProbe(probe);
            probe.reloadProbe.begin();
        }
    }

    private ReloadProbe reloadProbe;

    private static final class ReloadProbe {
        private static final String GROUP = "reload-probe";
        private static final String MATERIALS = "tracking.server-bins.materials";

        private final PaperSmokeProbe probe;
        private final NexusPlugin nexus;
        private final Player player;
        private final UUID owner;
        private final UUID adminTarget = UUID.randomUUID();
        private final World world;
        private final String originalGroup;
        private final Path settings;
        private final Path policy;
        private final String originalSettings;
        private final List<PermissionAttachment> permissions;
        private Block target;
        private boolean placed;

        ReloadProbe(PaperSmokeProbe probe) {
            this.probe = probe;
            this.nexus = probe.nexus;
            this.player = probe.player;
            this.owner = player.getUniqueId();
            this.world = player.getWorld();
            this.originalGroup = nexus.getWorldGroupName(player);
            this.settings = nexus.getDataFolder().toPath().resolve("config.yml");
            this.policy = nexus.getDataFolder().toPath().resolve("world-groups.yml");
            this.originalSettings = read(settings);
            this.permissions = List.of("blocknexus.use", "blocknexus.place", "blocknexus.admin.inspect", "blocknexus.admin.adjust")
                .stream().map(permission -> player.addAttachment(probe, permission, true)).toList();
        }

        void begin() {
            check(nexus.createWorldGroup(GROUP) && nexus.assignWorldToWorldGroup(world.getName(), GROUP), "could not set reload scope");
            probe.updateConfig(Map.of("tracking.mode", "server", MATERIALS, List.of(BLOCK.name(), "GRANITE")));
            var storage = nexus.getStorageManager();
            storage.setAmount(TrackingMode.SERVER, GROUP, owner, BLOCK.name(), 8);
            storage.setAmount(TrackingMode.SERVER, GROUP, adminTarget, BLOCK.name(), 12);
            storage.setAmount(TrackingMode.PLAYER, GROUP, owner, BLOCK.name(), 13);
            nexus.getNexusTrackingManager().setSlotMaterial(GROUP, owner, 0, BLOCK);
            probe.equipProjection();

            probe.later(3, "coalesce projection updates", this::coalescedProjection);
        }

        private void coalescedProjection() {
            Object listener = field(nexus, "nexusPlacementListener");
            Object held = ((Map<?, ?>) field(listener, "equipped")).get(owner);
            // Exercise the server's Bedrock lore path with the existing Java protocol fixture.
            setProjectionEdition(held, true);
            networkCall(listener, "refresh", new Class<?>[]{Player.class, boolean.class}, player, false);
            String parked = player.getPersistentDataContainer().get(SAVED, PersistentDataType.STRING);
            check(parked != null, "Bedrock projection was installed before parking the Nexus");

            var storage = nexus.getStorageManager();
            storage.setAmount(TrackingMode.SERVER, GROUP, owner, BLOCK.name(), 10);
            storage.setAmount(TrackingMode.SERVER, GROUP, owner, BLOCK.name(), 11);
            storage.setAmount(TrackingMode.SERVER, GROUP, owner, BLOCK.name(), 13);
            probe.later(2, "render the final balance without resaving custody", () -> {
                ItemStack preview = player.getInventory().getItemInMainHand();
                check(isPreview(preview) && preview.getItemMeta().getLore().stream().map(ChatColor::stripColor)
                    .anyMatch(line -> line.equals("Blocks stored: 13")), "Bedrock projection did not show the last balance");
                check(parked.equals(player.getPersistentDataContainer().get(SAVED, PersistentDataType.STRING)),
                    "a balance-only refresh serialized parked custody");
                check((int) networkCall(placementBar(), "balance", new Class<?>[0]) == 13,
                    "placement action bar did not resolve the last balance");

                storage.setAmount(TrackingMode.SERVER, GROUP, owner, BLOCK.name(), 8);
                setProjectionEdition(held, false);
                networkCall(listener, "refresh", new Class<?>[]{Player.class, boolean.class}, player, false);
                probe.getLogger().info("PROJECTION_COALESCED_CUSTODY_PASS");
                menusAndInvites();
            });
        }

        private static void setProjectionEdition(Object held, boolean bedrock) {
            try {
                Class<?> type = held.getClass();
                var edition = type.getDeclaredField("bedrock");
                edition.setAccessible(true);
                edition.setBoolean(held, bedrock);
                var displayed = type.getDeclaredField("displayed");
                displayed.setAccessible(true);
                displayed.set(held, null);
            } catch (ReflectiveOperationException failure) {
                throw new IllegalStateException("Could not set projection fixture edition", failure);
            }
        }

        private void menusAndInvites() {
            var scope = nexus.getValidatedPlacementState(player);
            var jobs = recurringJobs();
            Object actionBar = placementBar();
            check(actionBar != null && jobs.size() >= 2, "expected the placement and invitation jobs to be running");

            nexus.getNexusGUI().openPersonalNexus(player);
            var oldPersonal = player.getOpenInventory();
            check(oldPersonal.getTopInventory().getItem(1).getType() == Material.GRANITE, "initial personal server layout missing");
            rejectFile(settings, read(settings) + "\ntracking: [invalid]\n", oldPersonal);
            probe.updateConfig(Map.of(MATERIALS, List.of(BLOCK.name(), "DIORITE")));
            assertClosed(oldPersonal, "personal menu");
            nexus.getNexusGUI().openPersonalNexus(player);
            check(player.getOpenInventory().getTopInventory().getItem(1).getType() == Material.DIORITE,
                "personal menu reopened with old server materials");

            var oldAdmin = openAdmin();
            check(oldAdmin.getTopInventory().getItem(1).getType() == Material.DIORITE, "initial admin server layout missing");
            rejectFile(policy, "world-groups: [invalid]\n", oldAdmin);
            probe.updateConfig(Map.of(MATERIALS, List.of(BLOCK.name(), "ANDESITE")));
            assertClosed(oldAdmin, "admin menu");
            player.openInventory(oldAdmin.getTopInventory());
            check(probe.menuClick(player.getOpenInventory(), 0, ClickType.LEFT, InventoryAction.PICKUP_ALL, false)
                && nexus.getStorageManager().getAmount(TrackingMode.SERVER, GROUP, adminTarget, BLOCK.name()) == 12,
                "a reopened stale admin menu changed the ledger");
            var freshAdmin = openAdmin();
            check(freshAdmin.getTopInventory().getItem(1).getType() == Material.ANDESITE,
                "admin menu reopened with old server materials");

            var unrelated = Bukkit.createInventory(null, 9, "Reload fixture chest");
            unrelated.setItem(0, new ItemStack(Material.DIAMOND, 3));
            player.openInventory(unrelated);
            var chest = player.getOpenInventory();
            check(nexus.reloadAll() && player.getOpenInventory() == chest && unrelated.getItem(0).getAmount() == 3,
                "reload touched an unrelated inventory");

            Object bins = networkCall(nexus.getStorageManager(), "networkedBins", new Class<?>[0]);
            Object bin = networkCall(bins, "bin", new Class<?>[]{UUID.class, Material.class}, owner, BLOCK);
            Object gui = networkCall(nexus, "getNetworkedBinsGUI", new Class<?>[0]);
            check((boolean) networkCall(bins, "invite", new Class<?>[]{UUID.class, UUID.class, bin.getClass()},
                UUID.randomUUID(), owner, bin), "could not queue an invitation");
            Object invite = probe.networkOffers(bins, owner).getFirst();
            probe.openFixtureInvitation(gui, BLOCK, invite);
            var oldInvite = player.getOpenInventory();
            Object transitions = networkCall(nexus, "getBedrockMenuTransitions", new Class<?>[0]);
            @SuppressWarnings("unchecked")
            var pendingTransitions = (Map<UUID, BukkitTask>) field(transitions, "pending");
            var bedrockTransition = Bukkit.getScheduler().runTaskLater(nexus,
                () -> check(false, "a stale Bedrock transition ran after reload"), 5);
            pendingTransitions.put(owner, bedrockTransition);
            rejectFile(policy, "world-groups: [invalid]\n", oldInvite);
            check(pendingTransitions.get(owner) == bedrockTransition && !bedrockTransition.isCancelled()
                && probe.networkOffers(bins, owner).equals(List.of(invite)), "invalid reload changed a pending transition or invitation");
            check(probe.menuClick(oldInvite, 23, ClickType.LEFT, InventoryAction.PICKUP_ALL, false),
                "invitation decline was not queued from the menu");
            queueNetworkDisplay();
            BukkitTask display = (BukkitTask) field(nexus, "networkDisplayTask");
            check(display != null && nexus.reloadAll() && nexus.reloadAll(), "repeated valid reload failed");
            assertClosed(oldInvite, "invitation menu");
            check(bedrockTransition.isCancelled() && pendingTransitions.isEmpty(),
                "valid reload left a pending Bedrock transition");
            check(field(nexus, "networkDisplayTask") == display && !display.isCancelled(),
                "reload cancelled or duplicated a queued network display");
            player.openInventory(oldInvite.getTopInventory());
            check(probe.menuClick(player.getOpenInventory(), 23, ClickType.LEFT, InventoryAction.PICKUP_ALL, false),
                "reopened stale invitation menu did not protect the click");
            player.closeInventory();

            probe.later(24, "reload recurring jobs and invitation delivery", () -> {
                check(scope.equals(nexus.getValidatedPlacementState(player))
                    && isPreview(player.getInventory().getItemInMainHand()) && probe.hasSavedNexus()
                    && probe.countInventoryNexus() == 0 && isMarkedNexus(nexus.getPlacementNexusSnapshot(owner))
                    && owned(TrackingMode.SERVER) == 8, "valid or invalid reload damaged active custody or stock");
                check(recurringJobs().equals(jobs) && placementBar() != null
                    && (long) networkCall(placementBar(), "tick", new Class<?>[0])
                        > (long) networkCall(actionBar, "tick", new Class<?>[0]),
                    "reload stopped the shared action bar or changed recurring jobs");
                check(probe.networkOffers(bins, owner).equals(List.of(invite)), "a stale menu action changed the pending invitation");
                check(((List<?>) networkCall(bins, "takeUnreadInvitations", new Class<?>[]{UUID.class}, owner)).isEmpty(),
                    "the invitation job stopped notifying online recipients");
                check(field(nexus, "networkDisplayTask") == null && ((Map<?, ?>) field(nexus, "pendingNetworkDisplays")).isEmpty(),
                    "the queued network display did not clear");
                queueNetworkDisplay();
                check(field(nexus, "networkDisplayTask") instanceof BukkitTask next && next != display,
                    "network display would not schedule again");

                ((Map<?, ?>) field(nexus, "placementBars")).remove(owner);
                check(nexus.reloadAll(), "reload after clearing an action bar failed");
                check(placementBar() != null && recurringJobs().equals(jobs),
                    "reload did not restore the bar through the shared tick");
                probe.getLogger().info("P1_02_RELOAD_MENUS_AND_TASKS_PASS");
                startPlacement();
            });
        }

        private InventoryView openAdmin() {
            check(player.performCommand("nexusadmin inspect " + adminTarget + " " + GROUP + " server"),
                "could not open admin reload view");
            var view = player.getOpenInventory();
            check(view.getTopInventory().getHolder() instanceof NexusAdminInventoryHolder, "admin inspect did not open a menu");
            return view;
        }

        private void rejectFile(Path file, String invalid, InventoryView view) {
            String valid = read(file);
            write(file, invalid);
            try {
                var state = nexus.getValidatedPlacementState(player);
                check(!nexus.reloadAll() && player.getOpenInventory() == view
                    && state.equals(nexus.getValidatedPlacementState(player)), "invalid reload changed an active view or placement");
            } finally {
                write(file, valid);
            }
        }

        private void queueNetworkDisplay() {
            networkCall(nexus, "updateNetworkedBinDisplays", new Class<?>[]{java.util.Collection.class, String.class}, List.of(owner), BLOCK.name());
        }

        private Set<Integer> recurringJobs() {
            return Bukkit.getScheduler().getPendingTasks().stream().filter(task -> task.getOwner() == nexus)
                .filter(task -> (long) networkCall(task, "getPeriod", new Class<?>[0]) > 0)
                .map(BukkitTask::getTaskId).collect(Collectors.toSet());
        }

        private Object placementBar() {
            return ((Map<?, ?>) field(nexus, "placementBars")).get(owner);
        }

        private static void assertClosed(InventoryView old, String menu) {
            check(old.getPlayer().getOpenInventory().getTopInventory() != old.getTopInventory(), "valid reload left an outdated " + menu);
        }

        private void startPlacement() {
            Block support = world.getBlockAt(11, 149, 9);
            support.setType(Material.STONE, false);
            target = support.getRelative(BlockFace.UP);
            target.setType(Material.AIR, false);
            player.sendMessage("Nexus placement probe place " + support.getX() + " " + support.getY() + " " + support.getZ());
            probe.later(14, "scope and item custody across reload during native placement", () -> {
                check(placed && target.getType() == BLOCK && owned(TrackingMode.SERVER) == 7 && owned(TrackingMode.PLAYER) == 13,
                    "native placement failed or debited a different ledger during reload");
                probe.assertInventoryCustody("reload during native placement");
                check(placementBar() == null, "ending placement left stale action bar state");
                probe.getLogger().info("P1_02_RELOAD_PLACEMENT_PASS");
                finish();
            });
        }

        void duringPlacement(BlockPlaceEvent event) {
            check(!event.isCancelled() && event.getBlockPlaced().equals(target) && !placed, "reload probe got an unexpected placement");
            placed = true;
            check(nexus.reloadAll() && isPreview(player.getInventory().getItemInMainHand()),
                "unchanged reload interrupted an accepted placement");
            probe.updateTracking("player");
            check(isPreview(player.getInventory().getItemInMainHand()) && probe.hasSavedNexus(),
                "reload restored custody before the native placement completed");
        }

        private int owned(TrackingMode mode) {
            return nexus.getStorageManager().getAmount(mode, GROUP, owner, BLOCK.name());
        }

        private void finish() {
            Object bins = networkCall(nexus.getStorageManager(), "networkedBins", new Class<?>[0]);
            for (Object invite : probe.networkOffers(bins, owner)) {
                UUID id = (UUID) networkCall(invite, "id", new Class<?>[0]);
                networkCall(bins, "dismissInvitation", new Class<?>[]{UUID.class, UUID.class}, owner, id);
            }
            var storage = nexus.getStorageManager();
            storage.setAmount(TrackingMode.PLAYER, GROUP, owner, BLOCK.name(), 0);
            storage.setAmount(TrackingMode.SERVER, GROUP, owner, BLOCK.name(), 0);
            storage.setAmount(TrackingMode.SERVER, GROUP, adminTarget, BLOCK.name(), 0);
            check(nexus.assignWorldToWorldGroup(world.getName(), originalGroup) && nexus.deleteWorldGroup(GROUP),
                "could not restore the reload fixture scope");
            write(settings, originalSettings);
            check(nexus.reloadAll(), "could not restore the initial reload settings");
            permissions.forEach(PermissionAttachment::remove);
            player.getInventory().clear();
            probe.reloadProbe = null;
            probe.beginPickup();
        }

        private static Object field(Object target, String name) {
            try {
                var field = target.getClass().getDeclaredField(name);
                field.setAccessible(true);
                return field.get(target);
            } catch (ReflectiveOperationException failure) {
                throw new IllegalStateException("Could not read reload fixture field " + name, failure);
            }
        }

        private static String read(Path file) {
            try {
                return Files.readString(file);
            } catch (IOException failure) {
                throw new IllegalStateException("Could not read " + file, failure);
            }
        }

        private static void write(Path file, String content) {
            try {
                Files.writeString(file, content);
            } catch (IOException failure) {
                throw new IllegalStateException("Could not write " + file, failure);
            }
        }
    }

    private static ItemStack[] snapshot(ItemStack[] items) {
        return Arrays.stream(items).map(item -> item == null ? null : item.clone()).toArray(ItemStack[]::new);
    }

    private void adminTransferChecks() throws Exception {
        String group = "menu-transfers";
        var storage = nexus.getStorageManager();
        var tracking = nexus.getNexusTrackingManager();
        var target = player.getUniqueId();
        var signs = Material.OAK_SIGN;
        var other = Material.SPRUCE_SIGN;
        int limit = signs.getMaxStackSize();
        check(limit > 4 && limit < 64 && nexus.isNexusStorableMaterial(signs), "expected a storable block with a small stack limit");
        check(nexus.createWorldGroup(group), "could not create a distinct transfer scope");
        storage.setUpgradedSlotsExact(group, target, 3);
        tracking.setSlotMaterial(group, target, 0, signs);
        storage.setAmount(TrackingMode.PLAYER, group, target, signs.name(), 40);
        check(player.performCommand("nexusadmin inspect " + target + " " + group + " player"), "could not open transfer scope");
        var view = player.getOpenInventory();
        check(view.getTopInventory().getHolder() instanceof NexusAdminInventoryHolder holder
            && holder.getWorldGroup().equals(group), "expected a scoped admin menu");

        var inventory = player.getInventory();
        for (int slot = 0; slot < inventory.getStorageContents().length; slot++) {
            inventory.setItem(slot, new ItemStack(Material.PAPER, 64));
        }
        inventory.setItem(1, new ItemStack(signs, limit - 4));
        var named = new ItemStack(signs, limit - 2);
        var meta = named.getItemMeta();
        meta.setDisplayName("Reserved sign");
        named.setItemMeta(meta);
        inventory.setItem(2, named);
        clickAdminView(0);
        check(inventory.getItem(1).getAmount() == limit && named.equals(inventory.getItem(2))
            && storage.getAmount(TrackingMode.PLAYER, group, target, signs.name()) == 36,
            "withdrawal did not top up only the four matching spaces in an otherwise full inventory");
        clickAdminView(0);
        check(inventory.getItem(1).getAmount() == limit
            && storage.getAmount(TrackingMode.PLAYER, group, target, signs.name()) == 36, "a full inventory changed the ledger");

        inventory.clear();
        clickAdminView(0);
        check(invCount(signs) == limit && storage.getAmount(TrackingMode.PLAYER, group, target, signs.name()) == 36 - limit,
            "withdrawal exceeded the material stack limit");
        storage.setAmount(TrackingMode.PLAYER, group, target, signs.name(), 2);
        clickAdminView(0);
        check(invCount(signs) == limit + 2 && storage.getAmount(TrackingMode.PLAYER, group, target, signs.name()) == 0,
            "withdrawal did not stop at the remaining stock");
        clickAdminView(0);
        check(invCount(signs) == limit + 2 && storage.getAmount(TrackingMode.PLAYER, group, target, signs.name()) == 0,
            "a zero-stock withdrawal delivered or debited items");

        tracking.setSlotMaterial(group, target, 0, signs);
        storage.setAmount(TrackingMode.PLAYER, group, target, signs.name(), Integer.MAX_VALUE - 2);
        inventory.setItem(1, new ItemStack(signs, 5));
        int rawHotbar = menuHotbar(view, 1);
        check(menuClick(view, rawHotbar, ClickType.SHIFT_LEFT, InventoryAction.MOVE_TO_OTHER_INVENTORY, false)
            && inventory.getItem(1).getAmount() == 3
            && storage.getAmount(TrackingMode.PLAYER, group, target, signs.name()) == Integer.MAX_VALUE,
            "shift offer consumed more than the ledger could credit");
        menuClick(view, rawHotbar, ClickType.SHIFT_LEFT, InventoryAction.MOVE_TO_OTHER_INVENTORY, false);
        check(inventory.getItem(1).getAmount() == 3, "a saturated ledger consumed inventory items");

        storage.setAmount(TrackingMode.PLAYER, group, target, other.name(), Integer.MAX_VALUE - 1);
        view.setCursor(new ItemStack(other, 3));
        check(menuClick(view, 1, ClickType.LEFT, InventoryAction.SWAP_WITH_CURSOR, false)
            && view.getCursor().getAmount() == 2
            && tracking.getSlotMaterial(group, target, 1, Material.AIR) == other
            && storage.getAmount(TrackingMode.PLAYER, group, target, other.name()) == Integer.MAX_VALUE,
            "cursor offer and bind did not accept exactly one block");
        menuClick(view, 2, ClickType.LEFT, InventoryAction.SWAP_WITH_CURSOR, false);
        check(view.getCursor().getAmount() == 2 && tracking.getSlotMaterial(group, target, 2, Material.AIR) == Material.AIR,
            "binding to a saturated material consumed items or created a duplicate");
        check(menuDrag(view, 2, new ItemStack(other, 2), false)
            && tracking.getSlotMaterial(group, target, 2, Material.AIR) == Material.AIR, "admin drag duplicated a binding");
        check(menuDrag(view, 1, new ItemStack(Material.GRANITE, 2), false)
            && tracking.getSlotMaterial(group, target, 1, Material.AIR) == other, "admin drag hid stocked material");
        view.setCursor(new ItemStack(Material.DIORITE));
        check(menuClick(view, 1, ClickType.LEFT, InventoryAction.SWAP_WITH_CURSOR, false)
            && view.getCursor().getType() == Material.DIORITE
            && tracking.getSlotMaterial(group, target, 1, Material.AIR) == other, "admin click hid stocked material");
        view.setCursor(null);

        storage.setAmount(TrackingMode.PLAYER, group, target, signs.name(), 4);
        int before = invCount(signs);
        failNextTransfer(() -> clickAdminView(0));
        check(invCount(signs) == before && storage.getAmount(TrackingMode.PLAYER, group, target, signs.name()) == 4,
            "withdrawal changed inventory or balance after the outbox rejected it");
        failNextTransfer(() -> menuClick(view, rawHotbar, ClickType.SHIFT_LEFT, InventoryAction.MOVE_TO_OTHER_INVENTORY, false));
        check(invCount(signs) == before && storage.getAmount(TrackingMode.PLAYER, group, target, signs.name()) == 4,
            "deposit consumed items or changed balance after the outbox rejected it");

        var writerMethod = storage.getClass().getDeclaredMethod("databaseWriter");
        writerMethod.setAccessible(true);
        ((ExecutorService) writerMethod.invoke(storage)).submit(() -> {}).get(3, TimeUnit.SECONDS);
        var audited = new ArrayList<String>();
        try (var connection = openStorageConnection();
             var query = connection.prepareStatement("""
                 SELECT action, material, delta, actor_name FROM nexus_admin_audit
                 WHERE world_group=? AND mode='player' AND actor_uuid=? AND target_uuid=?
                   AND action IN ('GUI_OFFER', 'GUI_WITHDRAW') ORDER BY id
                 """)) {
            query.setString(1, group);
            query.setString(2, target.toString());
            query.setString(3, target.toString());
            try (var rows = query.executeQuery()) {
                while (rows.next()) {
                    check(rows.getString("actor_name").equals(player.getName()), "audit lost the actor name");
                    audited.add(rows.getString("action") + ":" + rows.getString("material") + ":" + rows.getInt("delta"));
                }
            }
            try (var clearAudit = connection.prepareStatement("""
                SELECT material FROM nexus_admin_audit WHERE world_group=? AND action='GUI_CLEAR_NODE'
                """)) {
                clearAudit.setString(1, group);
                try (var rows = clearAudit.executeQuery()) {
                    check(rows.next() && rows.getString(1).equals(signs.name()),
                        "clearing a binding lost the material in the audit");
                }
            }
        }
        check(audited.equals(List.of("GUI_WITHDRAW:OAK_SIGN:-4", "GUI_WITHDRAW:OAK_SIGN:" + -limit,
            "GUI_WITHDRAW:OAK_SIGN:-2", "GUI_OFFER:OAK_SIGN:2", "GUI_OFFER:SPRUCE_SIGN:1")), "unexpected transfer audit " + audited);
        player.closeInventory();
        inventory.clear();
        getLogger().info("ADMIN_TRANSFER_QUANTITIES_PASS");
    }

    private Connection openStorageConnection() throws ReflectiveOperationException {
        var storageField = NexusPlugin.class.getDeclaredField("storageDatabase");
        storageField.setAccessible(true);
        var storage = storageField.get(nexus);
        var open = storage.getClass().getDeclaredMethod("openConnection");
        open.setAccessible(true);
        return (Connection) open.invoke(storage);
    }

    private void failNextTransfer(Runnable action) throws Exception {
        try (var blocker = blockNextTransfer()) {
            action.run();
        }
    }

    private AutoCloseable blockNextTransfer() throws Exception {
        var storage = nexus.getStorageManager();
        var outboxField = storage.getClass().getDeclaredField("transferOutbox");
        outboxField.setAccessible(true);
        var outbox = outboxField.get(storage);
        var sequence = outbox.getClass().getDeclaredField("sequence");
        var writer = outbox.getClass().getDeclaredField("writer");
        sequence.setAccessible(true);
        writer.setAccessible(true);
        Path path = nexus.getDataFolder().toPath().resolve("transfer-outbox")
            .resolve("%020d-%s.intent".formatted(sequence.getLong(outbox) + 1, writer.get(outbox)));
        Files.createDirectory(path);
        Path blocker = Files.createFile(path.resolve("block"));
        return () -> {
            Files.delete(blocker);
            Files.delete(path);
        };
    }

    private void bindingEditionChecks() throws ReflectiveOperationException {
        String group = "binding-editions";
        String world = player.getWorld().getName();
        check(nexus.createWorldGroup(group) && nexus.assignWorldToWorldGroup(world, group), "could not set binding test scope");
        var storage = nexus.getStorageManager();
        var tracking = nexus.getNexusTrackingManager();
        var target = player.getUniqueId();
        var config = nexus.getConfig();
        Object oldMaterials = config.get("tracking.server-bins.materials");
        player.getInventory().setItem(0, NexusItem.create());
        storage.setUpgradedSlotsExact(group, target, 4);
        try {
            for (boolean bedrock : List.of(false, true)) {
                Material material = bedrock ? Material.DIORITE : Material.ANDESITE;
                int slot = bedrock ? 1 : 0;
                var view = openBindingEdition(bedrock);
                view.setCursor(new ItemStack(material, 3));
                check(menuClick(view, slot, ClickType.RIGHT, InventoryAction.SWAP_WITH_CURSOR, false)
                    && tracking.getSlotMaterial(group, target, slot, null) == material
                    && view.getCursor().getAmount() == 2
                    && storage.getAmount(TrackingMode.PLAYER, group, target, material.name()) == 1,
                    "player click did not bind and deposit exactly one in " + view.getTopInventory().getHolder().getClass());
                check(menuClick(view, 3, ClickType.LEFT, InventoryAction.SWAP_WITH_CURSOR, false)
                    && tracking.getSlotMaterial(group, target, 3, null) == null && view.getCursor().getAmount() == 2,
                    "player click duplicated a node");
                check(menuDrag(view, 3, new ItemStack(material, 2), false)
                    && tracking.getSlotMaterial(group, target, 3, null) == null, "player drag duplicated a node");
                check(menuDrag(view, slot, new ItemStack(Material.GRANITE, 2), false)
                    && tracking.getSlotMaterial(group, target, slot, null) == material, "player drag hid stocked material");
                var custom = new ItemStack(Material.GRANITE, 2);
                var meta = custom.getItemMeta();
                meta.setDisplayName("Keep this block");
                custom.setItemMeta(meta);
                view.setCursor(custom);
                check(menuDrag(view, 3, custom, false) && tracking.getSlotMaterial(group, target, 3, null) == null
                    && custom.isSimilar(view.getCursor()), "player drag accepted custom item state");
                view.setCursor(null);
                check(menuDrag(view, 3, new ItemStack(Material.GRANITE), false)
                    && tracking.getSlotMaterial(group, target, 3, null) == Material.GRANITE, "plain drag did not bind an empty node");
                // Prepare an empty slot for the other edition without affecting either stocked node.
                tracking.setSlotMaterial(group, target, 3, null);
                player.closeInventory();
                getLogger().info(bedrock ? "BEDROCK_PLAYER_BINDINGS_PASS" : "JAVA_PLAYER_BINDINGS_PASS");
            }

            updateConfig(Map.of("tracking.mode", "server", "tracking.server-bins.materials",
                List.of("COBBLESTONE", "minecraft:cobblestone", "STONE")));
            var fixed = nexus.getServerBinMaterialMap();
            check(fixed.equals(Map.of(0, Material.COBBLESTONE, 2, Material.STONE)), "server config duplicated or shifted fixed nodes");
            storage.setAmount(TrackingMode.SERVER, group, target, "POLISHED_GRANITE", 6);
            for (boolean bedrock : List.of(false, true)) {
                var view = openBindingEdition(bedrock);
                view.getTopInventory().setItem(0, new ItemStack(BLOCK));
                view.setCursor(new ItemStack(Material.GRANITE, 2));
                check(menuClick(view, 0, ClickType.LEFT, InventoryAction.SWAP_WITH_CURSOR, false)
                    && view.getCursor().getAmount() == 2, "server click rewrote a fixed node");
                check(menuDrag(view, 0, new ItemStack(Material.GRANITE), false)
                    && tracking.getSlotMaterial(group, target, 0, null) == Material.ANDESITE,
                    "server drag wrote a player binding");
                view.setCursor(null);
                player.closeInventory();
                getLogger().info(bedrock ? "BEDROCK_SERVER_BINDINGS_PASS" : "JAVA_SERVER_BINDINGS_PASS");
            }
            check(player.performCommand("nexus recover"), "server orphan recovery list command was not handled");
            check(player.performCommand("nexus recover polished_granite") && invCount(Material.POLISHED_GRANITE) == 6
                && storage.getAmount(TrackingMode.SERVER, group, target, "POLISHED_GRANITE") == 0,
                "server orphan recovery did not withdraw exactly the hidden stock");
            storage.setAmount(TrackingMode.PLAYER, group, target, "POLISHED_GRANITE", 4);
            updateTracking("player");
            check(player.performCommand("nexus recover"), "player orphan recovery list command was not handled");
            check(player.performCommand("nexus recover polished_granite") && invCount(Material.POLISHED_GRANITE) == 10
                && storage.getAmount(TrackingMode.PLAYER, group, target, "POLISHED_GRANITE") == 0,
                "player orphan recovery did not withdraw exactly the hidden stock");
            getLogger().info("ORPHAN_BINDING_RECOVERY_PASS");
        } finally {
            updateConfig(Map.of("tracking.mode", "player", "tracking.server-bins.materials", oldMaterials));
            nexus.clearWorldFromWorldGroups(world);
            player.closeInventory();
            player.getInventory().clear();
        }
    }

    private void bindingCapacityChecks(String originalCommand) throws Exception {
        String group = "binding-editions";
        var target = player.getUniqueId();
        var storage = nexus.getStorageManager();
        var tracking = nexus.getNexusTrackingManager();
        tracking.setSlotMaterial(group, target, 5, Material.ANDESITE);
        tracking.setSlotMaterial(group, target, 3, Material.GRANITE);
        storage.setAmount(TrackingMode.PLAYER, group, target, "GRANITE", 5);
        var writerMethod = storage.getClass().getDeclaredMethod("databaseWriter");
        writerMethod.setAccessible(true);
        ((ExecutorService) writerMethod.invoke(storage)).submit(() -> {}).get(3, TimeUnit.SECONDS);

        var permission = player.addAttachment(this, "blocknexus.admin.bins", true);
        check(player.performCommand("nexusadmin inspect " + target + " " + group + " player"), "could not open the binding repair view");
        var view = player.getOpenInventory();
        var holder = (NexusAdminInventoryHolder) view.getTopInventory().getHolder();
        clickAdminView(holder.getToolRowStart() + 4);
        check(tracking.getSlotMaterial(group, target, 5, null) == null
            && tracking.getSlotMaterial(group, target, 0, null) == Material.ANDESITE,
            "Repair Nodes did not remove the hidden duplicate and keep the visible binding");

        later(2, "switch to the lock tool", () -> {
            var repaired = (NexusAdminInventoryHolder) player.getOpenInventory().getTopInventory().getHolder();
            clickAdminView(repaired.getToolRowStart() + 2);
            later(2, "lock nodes with existing stock", () -> {
                clickAdminView(2);
                check(storage.getUpgradedSlots(group, target) == 4 && tracking.getSlotMaterial(group, target, 3, null) == Material.GRANITE,
                    "lock tool hid stocked material when the remaining nodes were full");
                clickAdminView(3);
                check(storage.getUpgradedSlots(group, target) == 3 && tracking.getSlotMaterial(group, target, 2, null) == Material.GRANITE
                    && tracking.getSlotMaterial(group, target, 3, null) == null
                    && storage.getAmount(TrackingMode.PLAYER, group, target, "GRANITE") == 5,
                    "lock tool did not move stock access to a free retained node");
                player.removeAttachment(permission);
                getLogger().info("BINDING_REPAIR_AND_CAPACITY_PASS");
                check(player.performCommand(originalCommand), "could not restore the remembered admin scope");
                clickAdminView(53);
                later(2, "restore remembered admin page", () -> {
                    player.closeInventory();
                    networkCommitChecks();
                });
            });
        });
    }

    private void networkCommitChecks() {
        String group = "network-commit";
        String originalGroup = nexus.getWorldGroupName(player.getUniqueId());
        String world = player.getWorld().getName();
        var storage = nexus.getStorageManager();
        var tracking = nexus.getNexusTrackingManager();
        UUID recipient = player.getUniqueId();
        UUID sender = UUID.randomUUID();
        Material material = Material.STONE;
        check(nexus.createWorldGroup(group) && nexus.assignWorldToWorldGroup(world, group), "could not set network test scope");
        player.getInventory().setItem(0, NexusItem.create());
        var use = player.addAttachment(this, "blocknexus.use", true);
        tracking.setSlotMaterial(group, sender, 0, material);

        Object bins = networkCall(storage, "networkedBins", new Class<?>[0]);
        Object bin = networkCall(bins, "bin", new Class<?>[]{UUID.class, Material.class}, recipient, material);
        Object gui = networkCall(nexus, "getNetworkedBinsGUI", new Class<?>[0]);
        check((boolean) networkCall(bins, "invite", new Class<?>[]{UUID.class, UUID.class, bin.getClass()},
            sender, recipient, bin), "could not create network test invitation");
        BooleanSupplier linked = () -> (boolean) networkCall(bins, "linked", new Class<?>[]{UUID.class, bin.getClass()},
            recipient, bin);
        Runnable accept = () -> {
            Object offer = networkOffers(bins, recipient).getFirst();
            openFixtureInvitation(gui, material, offer);
            check(menuClick(player.getOpenInventory(), 21, ClickType.LEFT, InventoryAction.PICKUP_ALL, false),
                "accept click was not protected");
        };
        Runnable leave = () -> {
            openFixtureMembers(gui, material);
            int footer = player.getOpenInventory().getTopInventory().getSize() - 1;
            check(menuClick(player.getOpenInventory(), footer, ClickType.LEFT, InventoryAction.PICKUP_ALL, false),
                "disconnect click was not protected");
        };

        Runnable leaveDuringOutage = () -> withLockedNetworkDatabase(125, leave, () -> {
            check(linked.getAsBoolean(), "disconnect published during the database outage");
        }, () -> {
            check(linked.getAsBoolean(), "timed-out disconnect removed membership");
            getLogger().info("NETWORK_UNAVAILABLE_LEAVE_TICKS_PASS");
            leave.run();
            awaitNetworkState(() -> !linked.getAsBoolean(), 60, () -> {
                check(tracking.getSlotMaterial(group, recipient, 0, null) == material,
                    "disconnect discarded the node binding");
                check(nexus.assignWorldToWorldGroup(world, originalGroup), "could not restore the prior network scope");
                player.removeAttachment(use);
                player.closeInventory();
                getLogger().info("NETWORK_LEAVE_RETRY_PASS");
                beginCreativeGestures();
            });
        });
        Runnable slowJoin = () -> withLockedNetworkDatabase(15, accept, () -> {
            check(!linked.getAsBoolean() && tracking.getSlotMaterial(group, recipient, 0, null) == null,
                "slow join published before SQL commit");
        }, () -> {
            check(linked.getAsBoolean() && tracking.getSlotMaterial(group, recipient, 0, null) == material,
                "committed join did not publish its membership and binding");
            tracking.setSlotMaterial(group, recipient, 0, null);
            int outsideCapacity = nexus.getConfig().getInt("nexus.bins.base");
            tracking.setSlotMaterial(group, recipient, outsideCapacity, material);
            nexus.getNexusGUI().openPersonalNexus(player);
            var personal = player.getOpenInventory();
            check(menuClick(personal, personal.getTopInventory().getSize() - 1,
                ClickType.LEFT, InventoryAction.PICKUP_ALL, false), "Node Networking click was not protected");
            later(2, "linked node in Node Networking", () -> {
                var networks = player.getOpenInventory();
                check(networks.getTitle().equals("Node Networking") && linked.getAsBoolean()
                    && Arrays.stream(networks.getTopInventory().getContents())
                        .anyMatch(item -> item != null && item.getType() == material),
                    "Node Networking lost access to a linked node outside the unlocked capacity");
                player.closeInventory();
                tracking.setSlotMaterial(group, recipient, outsideCapacity, null);
                tracking.setSlotMaterial(group, recipient, 0, material);
                getLogger().info("P1_15_LINKED_NODE_ACCESS_PASS");
                getLogger().info("NETWORK_SLOW_JOIN_TICKS_PASS");
                networkActivityCheck(group, material, bins, bin, gui, accept, leaveDuringOutage);
            });
        });
        openFixtureInvitations(gui);
        var invitationList = player.getOpenInventory();
        check(menuClick(invitationList, 0, ClickType.SHIFT_LEFT, InventoryAction.MOVE_TO_OTHER_INVENTORY, false),
            "network shift click was not protected");
        later(2, "network only acts on taps", () -> {
            check(player.getOpenInventory() == invitationList, "a network shift click dispatched a tap action");
            check(menuClick(invitationList, 0, ClickType.RIGHT, InventoryAction.PICKUP_HALF, false),
                "network right tap was not protected");
            var replacement = player.openInventory(Bukkit.createInventory(null, 27));
            later(2, "stale network navigation", () -> {
                check(player.getOpenInventory() == replacement, "stale network transition replaced a newer inventory");
                getLogger().info("NETWORK_MENU_GESTURES_PASS");
                openFixtureInvitations(gui);
                check(menuClick(player.getOpenInventory(), 0, ClickType.LEFT, InventoryAction.PICKUP_ALL, false),
                    "invitation details click was not protected");
                later(2, "decline network invitation", () -> {
                    check(player.getOpenInventory().getTitle().equals("Node Network Invitation"), "invitation details did not open");
                    check(menuClick(player.getOpenInventory(), 23, ClickType.LEFT, InventoryAction.PICKUP_ALL, false),
                        "decline click was not protected");
                    later(2, "verify network invitation decline", () -> {
                        check(networkOffers(bins, recipient).isEmpty() && !linked.getAsBoolean()
                            && tracking.getSlotMaterial(group, recipient, 0, null) == null,
                            "decline left an offer, membership or binding");
                        getLogger().info("NETWORK_INVITE_DECLINE_PASS");
                        check((boolean) networkCall(bins, "invite", new Class<?>[]{UUID.class, UUID.class, bin.getClass()},
                            sender, recipient, bin), "could not invite again after decline");
                        withLockedNetworkDatabase(15, accept, () -> {
                            check(nexus.assignWorldToWorldGroup(world, originalGroup), "could not change the pending invite's scope");
                        }, () -> {
                            check(!linked.getAsBoolean() && tracking.getSlotMaterial(group, recipient, 0, null) == null,
                                "join committed after the player left the invitation's scope");
                            getLogger().info("NETWORK_CHANGED_GROUP_PASS");
                            check(nexus.assignWorldToWorldGroup(world, group), "could not return to the invitation's scope");
                            slowJoin.run();
                        });
                    });
                });
            });
        });
    }

    private void openFixtureInvitations(Object gui) {
        Runnable back = () -> nexus.getNexusGUI().openPersonalNexus(player);
        networkCall(gui, "openInvitations", new Class<?>[]{Player.class, int.class, Runnable.class}, player, 0, back);
    }

    private void openFixtureInvitation(Object gui, Material material, Object invite) {
        Runnable back = () -> openFixtureInvitations(gui);
        networkCall(gui, "openInvitation", new Class<?>[]{Player.class, Material.class, invite.getClass(), Runnable.class},
            player, material, invite, back);
    }

    private void openFixtureMembers(Object gui, Material material) {
        Runnable back = () -> nexus.getNexusGUI().openPersonalNexus(player);
        networkCall(gui, "openBin", new Class<?>[]{Player.class, Material.class, int.class, Runnable.class},
            player, material, 0, back);
    }

    private static List<?> networkOffers(Object bins, UUID recipient) {
        return (List<?>) networkCall(bins, "invitations", new Class<?>[]{UUID.class}, recipient);
    }

    private void networkActivityCheck(String group, Material material, Object bins, Object bin, Object gui,
                                      Runnable accept, Runnable complete) {
        var storage = nexus.getStorageManager();
        var tracking = nexus.getNexusTrackingManager();
        UUID recipient = player.getUniqueId();
        UUID lender = UUID.randomUUID();
        UUID borrower = UUID.randomUUID();
        tracking.setSlotMaterial(group, lender, 0, material);
        tracking.setSlotMaterial(group, borrower, 0, material);
        Object scope = networkCall(nexus, "activeAdminScope", new Class<?>[]{Player.class}, player);
        Object binding = networkCall(tracking, "networkBinding",
            new Class<?>[]{storage.getClass(), scope.getClass(), UUID.class, Material.class}, storage, scope, borrower, material);
        check(binding != null, "could not bind the second network");
        Class<?>[] inviteTypes = { UUID.class, UUID.class, bin.getClass() };
        check((boolean) networkCall(bins, "invite", inviteTypes, lender, borrower, bin),
            "could not invite the second network's member");
        var invites = (List<?>) networkCall(bins, "invitations", new Class<?>[]{UUID.class}, borrower);
        Object invite = invites.getFirst();
        Class<?>[] membershipTypes = { UUID.class, bin.getClass() };
        networkCall(bins, "accept", new Class<?>[]{UUID.class, invite.getClass(), UUID.class,
            BooleanSupplier.class, BooleanSupplier.class, Supplier.class, Executor.class}, borrower, invite, null,
            (BooleanSupplier) () -> true, (BooleanSupplier) () -> true, (Supplier<?>) () -> binding,
            (Executor) task -> Bukkit.getScheduler().runTask(this, task));
        awaitNetworkState(() -> (boolean) networkCall(bins, "linked", membershipTypes, borrower, bin), 60, () -> {
            networkTransfer(recipient, bin, 10);
            networkTransfer(recipient, bin, -3);
            networkTransfer(lender, bin, 15);
            networkTransfer(borrower, bin, -4);
            check((boolean) networkCall(bins, "invite", inviteTypes, lender, recipient, bin), "could not invite network to merge");
            accept.run();
            awaitNetworkState(() -> ((List<?>) networkCall(bins, "members", membershipTypes, recipient, bin)).size() == 4, 60, () -> {
                openFixtureMembers(gui, material);
                List<List<String>> lore = Arrays.stream(player.getOpenInventory().getTopInventory().getContents())
                    .filter(item -> item != null && item.getType() == Material.PLAYER_HEAD)
                    .map(item -> item.getItemMeta().getLore().stream().map(ChatColor::stripColor).toList()).toList();
                String history = "Network history (includes merges)";
                check(lore.contains(List.of(history, "Deposited: 10", "Withdrawn: 3", "Adjustments: 0", "Balance: 7"))
                    && lore.contains(List.of(history, "Deposited: 15", "Withdrawn: 0", "Adjustments: 0", "Balance: 15"))
                    && lore.contains(List.of(history, "Deposited: 0", "Withdrawn: 4", "Adjustments: 0", "Balance: -4")),
                    "merged member tooltips lost activity or changed signed balances: " + lore);
                getLogger().info("NETWORK_MERGED_ACTIVITY_PASS");
                assertAsyncMenuBalances(group, material, lender, complete);
            });
        });
    }

    private void assertAsyncMenuBalances(String group, Material material, UUID lender, Runnable complete) {
        var storage = nexus.getStorageManager();
        var memberView = player.getOpenInventory();
        var untouched = Arrays.stream(memberView.getTopInventory().getContents())
            .filter(item -> item != null && item.getType() == Material.PLAYER_HEAD
                && item.getItemMeta().getLore().stream().anyMatch(line -> ChatColor.stripColor(line).equals("Balance: -4")))
            .findFirst().orElseThrow().clone();

        Bukkit.getScheduler().runTaskAsynchronously(this, () -> {
            storage.setAmount(TrackingMode.PLAYER, group, lender, material.name(), 16);
            storage.setAmount(TrackingMode.PLAYER, group, lender, material.name(), 19);
        });
        awaitNetworkState(() -> viewHasLore(memberView, "Balance: 19"), 12, () -> {
            check(player.getOpenInventory() == memberView && Arrays.asList(memberView.getTopInventory().getContents()).contains(untouched),
                "async member balance replaced the view or changed an untouched head");
            nexus.getNexusGUI().openPersonalNexus(player);
            var personal = player.getOpenInventory();
            long total = Arrays.stream(personal.getTopInventory().getContents())
                .filter(item -> item != null && item.getType() == material && item.hasItemMeta())
                .flatMap(item -> item.getItemMeta().getLore().stream())
                .filter(line -> line.startsWith("Network balance: ")).mapToLong(line -> Long.parseLong(line.substring(17)))
                .findFirst().orElseThrow();
            Bukkit.getScheduler().runTaskAsynchronously(this,
                () -> storage.setAmount(TrackingMode.PLAYER, group, lender, material.name(), 21));
            awaitNetworkState(() -> viewHasLore(personal, "Network balance: " + (total + 2)), 12, () -> {
                check(player.getOpenInventory() == personal, "async balance replaced the personal menu");
                storage.setAmount(TrackingMode.PLAYER, group, lender, material.name(), 15);
                var replacement = player.openInventory(Bukkit.createInventory(null, 9, "Unrelated chest"));
                later(2, "ignore stale menu redraw", () -> {
                    check(player.getOpenInventory() == replacement && replacement.getTopInventory().isEmpty(),
                        "queued redraw altered an unrelated inventory");
                    getLogger().info("MENU_ASYNC_DIRTY_CELLS_PASS");
                    complete.run();
                });
            });
        });
    }

    private static boolean viewHasLore(InventoryView view, String expected) {
        return Arrays.stream(view.getTopInventory().getContents())
            .filter(item -> item != null && item.hasItemMeta() && item.getItemMeta().hasLore())
            .flatMap(item -> item.getItemMeta().getLore().stream())
            .anyMatch(line -> expected.equals(ChatColor.stripColor(line)));
    }

    private void networkTransfer(UUID member, Object bin, int delta) {
        Object result = networkCall(nexus.getStorageManager(), "transfer",
            new Class<?>[]{UUID.class, bin.getClass(), int.class, int.class, String.class, IntUnaryOperator.class},
            member, bin, delta, -1, "network smoke activity", (IntUnaryOperator) amount -> amount);
        check((int) networkCall(result, "accepted", new Class<?>[0]) == Math.abs(delta),
            "network smoke transfer was not applied");
    }

    private void withLockedNetworkDatabase(int holdTicks, Runnable action, Runnable pending, Runnable released) {
        withLockedDatabase("network", holdTicks, action, pending, released);
    }

    private void withLockedDatabase(String label, int holdTicks, Runnable action, Runnable pending, Runnable released) {
        var release = new CountDownLatch(1);
        var storage = nexus.getStorageManager();
        var writer = (ExecutorService) networkCall(storage, "databaseWriter", new Class<?>[0]);
        Bukkit.getScheduler().runTaskAsynchronously(this, () -> {
            try {
                writer.submit(() -> {}).get(5, TimeUnit.SECONDS);
                try (var connection = openStorageConnection(); var sql = connection.createStatement()) {
                    sql.execute("BEGIN IMMEDIATE");
                    Bukkit.getScheduler().runTask(this, () -> run(label + " click while SQLite is locked", () -> {
                        long started = System.nanoTime();
                        action.run();
                        later(12, label + " tick heartbeat", () -> {
                            check(System.nanoTime() - started < TimeUnit.SECONDS.toNanos(2),
                                label + " SQL wait blocked the Paper tick");
                            pending.run();
                        });
                        later(holdTicks, "release " + label + " database lock", release::countDown);
                    }));
                    check(release.await(14, TimeUnit.SECONDS), "server thread did not release " + label + " test lock");
                    sql.execute("ROLLBACK");
                }
                writer.submit(() -> {}).get(5, TimeUnit.SECONDS);
                Bukkit.getScheduler().runTask(this, () -> run("after " + label + " database lock", released));
            } catch (Exception | AssertionError failure) {
                getLogger().log(Level.SEVERE, "BLOCK_NEXUS_SMOKE_FAILED " + label + " database lock", failure);
            }
        });
    }

    private void awaitNetworkState(BooleanSupplier condition, int ticksLeft, Runnable complete) {
        if (condition.getAsBoolean()) {
            check(Bukkit.isPrimaryThread(), "network completion reached Bukkit off-thread");
            complete.run();
            return;
        }
        check(ticksLeft > 0, "network operation did not settle");
        later(1, "await network commit", () -> awaitNetworkState(condition, ticksLeft - 1, complete));
    }

    private static Object networkCall(Object target, String name, Class<?>[] types, Object... arguments) {
        try {
            var method = target.getClass().getDeclaredMethod(name, types);
            method.setAccessible(true);
            return method.invoke(target, arguments);
        } catch (ReflectiveOperationException failure) {
            throw new IllegalStateException("Could not call the network smoke fixture method " + name, failure);
        }
    }

    private InventoryView openBindingEdition(boolean bedrock) throws ReflectiveOperationException {
        if (bedrock) openBedrockFixture(false);
        else nexus.getNexusGUI().openPersonalNexus(player);
        return player.getOpenInventory();
    }

    private final class NodeLayoutProbe {
        private final String group = "node-layout-probe";
        private final UUID target = player.getUniqueId();
        private final String world = player.getWorld().getName();
        private final String materialKey = "tracking.server-bins.materials";
        private final Object original = nexus.getConfig().get(materialKey);
        private final int originalMax = nexus.getConfig().getInt("nexus.bins.max");
        private final List<Material> materials = Arrays.stream(Material.values())
            .filter(nexus::isNexusStorableMaterial).limit(91).toList();
        private final Material last = materials.getLast();

        void start(Runnable done) {
            check(nexus.createWorldGroup(group) && nexus.assignWorldToWorldGroup(world, group), "layout fixture group");
            player.getInventory().setItem(0, NexusItem.create());
            var inspect = player.addAttachment(PaperSmokeProbe.this, "blocknexus.admin.inspect", true);
            var adjust = player.addAttachment(PaperSmokeProbe.this, "blocknexus.admin.adjust", true);
            var configFile = nexus.getDataFolder().toPath().resolve("config.yml");
            updateConfig(Map.of("tracking.mode", "server", materialKey, List.of()));
            for (boolean bedrock : List.of(false, true)) {
                assertCompact(openPersonal(bedrock), bedrock, false, List.of());
                assertCompact(openAdmin(bedrock), bedrock, true, List.of());
            }

            // The last configured ID is well beyond the first logical page, with only two visible Nodes.
            Material first = materials.getFirst();
            List<String> sparse = new ArrayList<>(java.util.Collections.nCopies(101, first.name()));
            sparse.set(1, first.getKey().toString());
            sparse.add(last.name());
            String blacklistKey = "compatibility.storage-blacklist";
            List<String> blacklist = nexus.getConfig().getStringList(blacklistKey);
            var fixtureBlacklist = new ArrayList<>(blacklist);
            fixtureBlacklist.add(materials.get(1).name());
            sparse.addFirst(materials.get(1).name());
            updateConfig(Map.of(materialKey, sparse, blacklistKey, fixtureBlacklist));
            check(nexus.getServerBinMaterialMap().equals(Map.of(1, first, 102, last)),
                "filtered materials or duplicate aliases changed logical IDs");
            for (boolean bedrock : List.of(false, true)) {
                var personal = openPersonal(bedrock);
                assertCompact(personal, bedrock, false, List.of(first, last));
                assertInvalidReload(configFile, personal);
                var admin = openAdmin(bedrock);
                assertCompact(admin, bedrock, true, List.of(first, last));
                assertInvalidReload(configFile, admin);
            }

            var large = new ArrayList<>(materials.stream().map(Material::name).toList());
            large.add(1, first.getKey().toString());
            updateConfig(Map.of(materialKey, large, blacklistKey, blacklist));
            check(nexus.getServerBinMaterialMap().get(91) == last, "large layout renumbered its last logical ID");
            largeEdition(false, () -> largeEdition(true, () -> {
                updateConfig(Map.of("tracking.mode", "player", "nexus.bins.max", 45));
                nexus.getStorageManager().setUpgradedSlotsExact(group, target, 45);
                checkUnbindLayout(false, () -> checkUnbindLayout(true, () -> {
                    player.closeInventory();
                    player.getInventory().clear();
                    player.removeAttachment(inspect);
                    player.removeAttachment(adjust);
                    nexus.getStorageManager().setAmount(TrackingMode.PLAYER, group, target, Material.STONE.name(), 0);
                    nexus.getNexusTrackingManager().setSlotMaterial(group, target, 41, null);
                    check(nexus.clearWorldFromWorldGroups(world) && nexus.deleteWorldGroup(group),
                        "could not restore group after layout cases");
                    updateConfig(Map.of("tracking.mode", "player", materialKey, original, "nexus.bins.max", originalMax));
                    done.run();
                }));
            }));
        }

        private void checkUnbindLayout(boolean bedrock, Runnable done) {
            var tracking = nexus.getNexusTrackingManager();
            var storage = nexus.getStorageManager();
            tracking.setSlotMaterial(group, target, 41, Material.STONE);
            tracking.setSlotMaterial(group, target, 44, Material.DIORITE);
            storage.setAmount(TrackingMode.PLAYER, group, target, Material.STONE.name(), 3);
            var personal = openPersonal(bedrock);
            var top = personal.getTopInventory();
            int footer = top.getSize() - 9;
            var instructions = top.getItem(footer + 4);
            check(top.getItem(footer + 3) == null
                && Arrays.stream(top.getContents()).noneMatch(item -> item != null && item.getType() == Material.RECOVERY_COMPASS),
                "hidden-stock recovery is still present in the player menu");
            check(top.getItem(footer + 2).getType() == Material.SHEARS && instructions.getType() == Material.KNOWLEDGE_BOOK,
                "a control next to the former recovery cell moved");
            clickFooter(footer + 3);
            if (bedrock) {
                clickFooter(footer + 4);
            } else {
                check(instructions.getItemMeta().getLore().stream().anyMatch(line -> line.contains("Withdraw and deposit")),
                    "Java instructions lost their tooltip");
            }
            later(2, "recovery cell and adjacent controls", () -> {
                check(player.getOpenInventory() == personal, "the former recovery cell opened another menu");
                clickFooter(footer + 2);
                later(2, "sparse unbind layout", () -> verifyUnbindLayout(bedrock, done));
            });
        }

        private void verifyUnbindLayout(boolean bedrock, Runnable done) {
            var tracking = nexus.getNexusTrackingManager();
            var view = player.getOpenInventory();
            var top = view.getTopInventory();
            check(top.getSize() == (bedrock ? 27 : 18) && top.getItem(0).getType() == Material.STONE
                && top.getItem(1).getType() == Material.DIORITE && top.getItem(top.getSize() - 1) != null,
                "unbind layout hid a sparse binding or its back control");
            check(menuClick(view, 0, ClickType.LEFT, InventoryAction.PICKUP_ALL, false)
                && tracking.getSlotMaterial(group, target, 41, null) == Material.STONE,
                "unbind ignored the stock protection");
            check(menuClick(view, 1, ClickType.LEFT, InventoryAction.PICKUP_ALL, false)
                && tracking.getSlotMaterial(group, target, 44, null) == null,
                "unbind used a cell index in place of the logical slot");
            getLogger().info(bedrock ? "P1_07_BEDROCK_LAYOUT_PASS" : "P1_07_JAVA_LAYOUT_PASS");
            done.run();
        }

        private InventoryView openPersonal(boolean bedrock) {
            try {
                return openBindingEdition(bedrock);
            } catch (ReflectiveOperationException failure) {
                throw new IllegalStateException("Could not open personal layout fixture", failure);
            }
        }

        private InventoryView openAdmin(boolean bedrock) {
            var command = nexus.getCommand("nexusadmin");
            try {
                var gui = command.getExecutor().getClass().getDeclaredField("gui");
                gui.setAccessible(true);
                Class<?> scopeType = Class.forName("com.example.blocknexus.NexusPlugin$AdminScope", true,
                    nexus.getClass().getClassLoader());
                var scope = scopeType.getDeclaredConstructor(String.class, TrackingMode.class);
                scope.setAccessible(true);
                networkCall(gui.get(command.getExecutor()), "open",
                    new Class<?>[]{Player.class, UUID.class, NexusAdminGuiMode.class, NexusAdminSlotToolMode.class,
                        scopeType, int.class, boolean.class},
                    player, target, NexusAdminGuiMode.VIEW, NexusAdminSlotToolMode.NONE,
                    scope.newInstance(group, TrackingMode.SERVER), 0, bedrock);
                return player.getOpenInventory();
            } catch (ReflectiveOperationException failure) {
                throw new IllegalStateException("Could not open admin layout fixture", failure);
            }
        }

        private void assertCompact(InventoryView view, boolean bedrock, boolean admin, List<Material> nodes) {
            var top = view.getTopInventory();
            check(top.getSize() == (bedrock ? 27 : 18), "empty/sparse layout used excess rows");
            for (int cell = 0; cell < nodes.size(); cell++) {
                check(top.getItem(cell).getType() == nodes.get(cell), "sparse layout hid a valid node");
            }
            check(top.getItem(nodes.size()) == null, "padding cell contains a node");
            check(top.getItem(top.getSize() - (admin ? 5 : 1)) != null, "reserved control was lost");
            check(top.getItem(top.getSize() - (admin ? 1 : 3)) == null, "sparse layout created a phantom page");
        }

        private void assertInvalidReload(Path path, InventoryView view) {
            try {
                String valid = Files.readString(path);
                try {
                    var invalid = settingsYaml(valid);
                    invalid.set(materialKey, List.of("NOT_A_MATERIAL", last.name()));
                    Files.writeString(path, invalid.saveToString());
                    check(!nexus.reloadAll() && player.getOpenInventory() == view
                        && view.getTopInventory().getItem(1).getType() == last
                        && nexus.getServerBinMaterialMap().get(102) == last,
                        "invalid entry disturbed the active validated layout");
                } finally {
                    Files.writeString(path, valid);
                }
            } catch (IOException | org.bukkit.configuration.InvalidConfigurationException failure) {
                throw new IllegalStateException("Could not test invalid node configuration", failure);
            }
        }

        private void largeEdition(boolean bedrock, Runnable done) {
            var storage = nexus.getStorageManager();
            storage.setAmount(TrackingMode.SERVER, group, target, last.name(), 8);
            checkPage(openPersonal(bedrock), 54, 0);
            clickFooter(51);
            later(2, "personal middle node page", () -> {
                checkPage(player.getOpenInventory(), 54, 45);
                clickFooter(51);
                later(2, "personal final node page", () -> networkRoundTrip(bedrock, false,
                    () -> withdrawFromLastPage(bedrock, done)));
            });
        }

        private void withdrawFromLastPage(boolean bedrock, Runnable done) {
            int size = bedrock ? 27 : 18;
            checkPage(player.getOpenInventory(), size, 90);
            if (bedrock) clickFooter(size - 9);
            later(2, "withdrawal mode navigation", () -> {
                Runnable withdraw = () -> withdrawFromSelectedPage(bedrock, size, done);
                if (bedrock) {
                    networkRoundTrip(true, true, () -> formRoundTrip(true, "null",
                        () -> rejectStaleForm(withdraw)));
                } else {
                    withdraw.run();
                }
            });
        }

        private void withdrawFromSelectedPage(boolean bedrock, int size, Runnable done) {
            var view = player.getOpenInventory();
            checkPage(view, size, 90);
            check(view.getTopInventory().getItem(size - 4).getType() == Material.ARROW,
                "mode switch lost the previous-page button");
            check(menuClick(view, 0, bedrock ? ClickType.LEFT : ClickType.RIGHT, InventoryAction.PICKUP_ALL, false)
                && nexus.getStorageManager().getAmount(TrackingMode.SERVER, group, target, last.name()) == 0,
                "personal click used the wrong logical Node");
            later(2, "refresh the final personal node page", () -> {
                check(player.getOpenInventory().getTopInventory().getSize() == size, "withdrawal reset the page");
                inspectLastPage(bedrock, size, done);
            });
        }

        private void networkRoundTrip(boolean bedrock, boolean withdrawing, Runnable done) {
            assertPersonalPage(bedrock, withdrawing);
            afterFooter(8, "open Node Networking", () -> {
                check(player.getOpenInventory().getTitle().equals("Node Networking"), "networking did not open");
                afterFooter(5, "later networking page", () -> {
                    checkPage(player.getOpenInventory(), 54, 45);
                    var material = materials.get(45);
                    if (!bedrock) {
                        acceptNavigationInvite(material, () -> networkMembersRoundTrip(false,
                            () -> backToPersonal(bedrock, withdrawing, done)));
                    } else {
                        afterFooter(8, "open invitations from a later page", () -> {
                            check(player.getOpenInventory().getTitle().equals("Node Network Invitations"), "invitations did not open");
                            afterFooter(0, "back to later networking page", () -> {
                                checkPage(player.getOpenInventory(), 54, 45);
                                networkMembersRoundTrip(withdrawing,
                                    () -> backToPersonal(bedrock, withdrawing, done));
                            });
                        });
                    }
                });
            });
        }

        private void acceptNavigationInvite(Material material, Runnable done) {
            Object bins = networkCall(nexus.getStorageManager(), "networkedBins", new Class<?>[0]);
            Object bin = networkCall(bins, "bin", new Class<?>[]{UUID.class, Material.class}, target, material);
            check((boolean) networkCall(bins, "invite", new Class<?>[]{UUID.class, UUID.class, bin.getClass()},
                UUID.randomUUID(), target, bin), "could not seed navigation invitation");
            afterFooter(8, "open navigation invitation list", () -> {
                afterCell(0, "open invitation details", () -> {
                    check(player.getOpenInventory().getTitle().equals("Node Network Invitation"), "invitation did not open");
                    afterFooter(0, "back to invitations", () -> {
                        check(player.getOpenInventory().getTitle().equals("Node Network Invitations"), "invitation back lost its parent");
                        afterCell(0, "reopen invitation", () -> {
                            clickFooter(21);
                            awaitNetworkState(() -> player.getOpenInventory().getTitle().equals("Node Network Members"),
                                60, () -> afterFooter(0, "back from newly linked members", () -> {
                                    check(player.getOpenInventory().getTitle().equals("Node Network Invitations"),
                                        "accepting an invitation lost the parent list");
                                    afterFooter(0, "back from invitations to the later network page", done);
                                }));
                        });
                    });
                });
            });
        }

        private void networkMembersRoundTrip(boolean disconnect, Runnable done) {
            check(player.getOpenInventory().getTitle().equals("Node Networking"), "networking parent was lost");
            checkPage(player.getOpenInventory(), 54, 45);
            afterCell(0, "open network members", () -> {
                check(player.getOpenInventory().getTitle().equals("Node Network Members"), "member list did not open");
                afterFooter(4, "open invite player selector", () -> {
                    check(player.getOpenInventory().getTitle().startsWith("Invite to "), "invite selector did not open");
                    afterFooter(0, "back to network members", () -> {
                        check(player.getOpenInventory().getTitle().equals("Node Network Members"), "invite selector lost its parent");
                        if (disconnect) {
                            clickFooter(player.getOpenInventory().getTopInventory().getSize() - 1);
                            awaitNetworkState(() -> player.getOpenInventory().getTitle().equals("Node Networking"), 60, done);
                        } else {
                            afterFooter(0, "back from members to the later network page", done);
                        }
                    });
                });
            });
        }

        private void backToPersonal(boolean bedrock, boolean withdrawing, Runnable done) {
            checkPage(player.getOpenInventory(), 54, 45);
            afterFooter(0, "back to the parent Nexus page", () -> {
                assertPersonalPage(bedrock, withdrawing);
                if (bedrock && !withdrawing) {
                    formRoundTrip(false, "0", done);
                } else {
                    done.run();
                }
            });
        }

        private void formRoundTrip(boolean withdrawing, String response, Runnable done) {
            var original = player.getOpenInventory();
            afterFooter(4, "unavailable form fallback", () -> {
                check(player.getOpenInventory() == original, "fallback replaced the available parent view");
                assertPersonalPage(true, withdrawing);
                simulateFormResponse(response, false, () -> {
                    assertPersonalPage(true, withdrawing);
                    done.run();
                });
            });
        }

        private void rejectStaleForm(Runnable done) {
            simulateFormResponse("null", true, () -> {
                assertPersonalPage(true, true);
                getLogger().info("P1_11_NAVIGATION_PASS");
                done.run();
            });
        }

        private void simulateFormResponse(String response, boolean interrupt, Runnable done) {
            var source = player.getOpenInventory();
            var gui = nexus.getNexusGUI();
            Runnable reopen = (Runnable) networkCall(gui, "personalMenuReturn",
                new Class<?>[]{Player.class, InventoryView.class}, player, source);
            var allowed = (BooleanSupplier) networkCall(gui, "accessForCurrentGroup", new Class<?>[]{Player.class}, player);
            player.closeInventory();
            var closed = player.getOpenInventory();
            var count = new java.util.concurrent.atomic.AtomicInteger();
            Object transitions = networkCall(nexus, "getBedrockMenuTransitions", new Class<?>[0]);
            Runnable resume = (Runnable) networkCall(transitions, "resumeAfterForm",
                new Class<?>[]{Player.class, BooleanSupplier.class, Runnable.class}, player, allowed,
                (Runnable) () -> {
                    count.incrementAndGet();
                    reopen.run();
                });
            if (interrupt) {
                player.openInventory(Bukkit.createInventory(null, 27, "Unrelated chest"));
                player.closeInventory();
            }

            try (var loader = new URLClassLoader(new URL[]{
                Path.of(System.getProperty("blocknexus.test.geyserJar")).toUri().toURL()
            }, getClassLoader())) {
                Class<?> detector = Class.forName("com.example.blocknexus.BedrockPlayerDetector", true,
                    nexus.getClass().getClassLoader());
                var build = detector.getDeclaredMethod("buildTextForm", ClassLoader.class, String.class, String.class, Runnable.class);
                build.setAccessible(true);
                Object form = build.invoke(null, loader, "Nexus Instructions", "Test instructions", resume);
                Class<?> formType = loader.loadClass("org.geysermc.cumulus.form.Form");
                Class<?> definition = loader.loadClass("org.geysermc.cumulus.form.impl.simple.SimpleFormDefinition");
                Object parser = definition.getMethod("instance").invoke(null);
                var receive = definition.getMethod("handleFormResponse", formType, String.class);
                receive.invoke(parser, form, response);
                receive.invoke(parser, form, response);
            } catch (ReflectiveOperationException | IOException failure) {
                throw new IllegalStateException("Could not exercise the Cumulus form response", failure);
            }

            later(2, "guarded form response", () -> {
                check(count.get() == (interrupt ? 0 : 1), "form restored a stale menu or restored twice");
                if (interrupt) {
                    check(player.getOpenInventory() == closed, "stale form reopened the parent after an unrelated view");
                    reopen.run();
                }
                done.run();
            });
        }

        private void assertPersonalPage(boolean bedrock, boolean withdrawing) {
            var view = player.getOpenInventory();
            check(view.getTitle().equals("Block Nexus"), "Back did not return to Block Nexus");
            int size = bedrock ? 27 : 18;
            checkPage(view, size, 90);
            if (bedrock) {
                Material expected = withdrawing ? Material.GRASS_BLOCK : Material.CHEST;
                check(view.getTopInventory().getItem(size - 9).getType() == expected, "Back reset the Bedrock mode");
            }
        }

        private void afterFooter(int column, String phase, Runnable next) {
            afterCell(player.getOpenInventory().getTopInventory().getSize() - 9 + column, phase, next);
        }

        private void afterCell(int cell, String phase, Runnable next) {
            clickFooter(cell);
            later(2, phase, next);
        }

        private void inspectLastPage(boolean bedrock, int size, Runnable done) {
            checkPage(openAdmin(bedrock), 54, 0);
            clickFooter(53);
            later(2, "admin middle node page", () -> {
                checkPage(player.getOpenInventory(), 54, 45);
                clickFooter(53);
                later(2, "admin final node page", () -> {
                    var storage = nexus.getStorageManager();
                    storage.setAmount(TrackingMode.SERVER, group, target, last.name(), 4);
                    var admin = player.getOpenInventory();
                    checkPage(admin, size, 90);
                    check(admin.getTopInventory().getItem(size - 6).getType() == Material.ARROW,
                        "admin previous-page control was lost");
                    clickAdminView(0);
                    check(storage.getAmount(TrackingMode.SERVER, group, target, last.name()) == 0,
                        "admin click used the wrong logical Node");
                    done.run();
                });
            });
        }

        private void checkPage(InventoryView view, int size, int first) {
            var top = view.getTopInventory();
            check(top.getSize() == size && top.getItem(0) != null && top.getItem(0).getType() == materials.get(first),
                "layout did not display the expected visible page at index " + first);
        }

        private void clickFooter(int cell) {
            check(menuClick(player.getOpenInventory(), cell, ClickType.LEFT, InventoryAction.PICKUP_ALL, false),
                "layout footer click was not protected");
        }
    }

    private void openBedrockFixture(boolean withdrawing) throws ReflectiveOperationException {
        // Use the production Bedrock renderer and holder without requiring a Geyser connection.
        var build = NexusGUI.class.getDeclaredMethod("buildPersonalInventory",
            Player.class, boolean.class, int.class, boolean.class);
        build.setAccessible(true);
        player.openInventory((org.bukkit.inventory.Inventory) build.invoke(nexus.getNexusGUI(), player, withdrawing, 0, true));
    }

    private void assertBedrockWithdrawalMode(String group) {
        try {
            // Use the Bedrock holder on Paper without requiring a Geyser connection.
            openBedrockFixture(true);
            var withdrawing = player.getOpenInventory();
            withdrawing.getTopInventory().setItem(0, new ItemStack(Material.STONE));
            assertNoMenuOffer(withdrawing, group);
            assertInertMenuClicks(withdrawing, group);
            int balance = nexus.getStorageManager().getAmount(player.getUniqueId(), "STONE");
            withdrawing.setCursor(new ItemStack(Material.STONE, 3));
            check(menuClick(withdrawing, 0, ClickType.RIGHT, InventoryAction.SWAP_WITH_CURSOR, false),
                "withdrawal mode did not protect the displayed node");
            check(withdrawing.getCursor().getAmount() == 3
                && nexus.getStorageManager().getAmount(player.getUniqueId(), "STONE") == balance,
                "withdrawal mode accepted a cursor offer");
            withdrawing.setCursor(null);
        } catch (ReflectiveOperationException failure) {
            throw new AssertionError("could not open the Bedrock withdrawal fixture", failure);
        }
    }

    private void assertBlockedMenuActions(InventoryView view, String label, String group, boolean protectedMenu) {
        ItemStack[] inventory = player.getInventory().getContents();
        ItemStack icon = view.getTopInventory().getItem(0).clone();
        var storage = nexus.getStorageManager();
        var target = player.getUniqueId();
        int balance = storage.getAmount(TrackingMode.PLAYER, group, target, "STONE");
        Material binding = nexus.getNexusTrackingManager().getSlotMaterial(group, target, 0, Material.AIR);
        check(menuClick(view, 0, ClickType.RIGHT, InventoryAction.PICKUP_HALF, false) == protectedMenu, label + " regular");
        view.setCursor(new ItemStack(Material.STONE, 3));
        check(menuClick(view, 0, ClickType.LEFT, InventoryAction.SWAP_WITH_CURSOR, false) == protectedMenu, label + " cursor offer");
        check(view.getCursor().getType() == Material.STONE && view.getCursor().getAmount() == 3, label + " changed the cursor");
        check(menuClick(view, menuHotbar(view, 0), ClickType.LEFT, InventoryAction.SWAP_WITH_CURSOR, false)
            == (protectedMenu && view.getTopInventory().getHolder() != null && view.getTitle().equals("Block Nexus")
                && view == player.getOpenInventory()), label + " cursor offer onto the held Nexus");
        view.setCursor(null);
        check(menuClick(view, menuHotbar(view, 1), ClickType.SHIFT_LEFT, InventoryAction.MOVE_TO_OTHER_INVENTORY, false)
            == protectedMenu, label + " shift");
        check(menuDrag(view, false) == protectedMenu, label + " drag");
        check(menuClick(view, 0, ClickType.NUMBER_KEY, InventoryAction.HOTBAR_SWAP, false) == protectedMenu, label + " number key");
        var creative = new InventoryCreativeEvent(view, InventoryType.SlotType.CONTAINER, 0, new ItemStack(Material.DIRT));
        Bukkit.getPluginManager().callEvent(creative);
        check(creative.isCancelled() == protectedMenu, label + " creative");
        check(icon.equals(view.getTopInventory().getItem(0)), label + " changed a display item");
        check(Arrays.equals(inventory, player.getInventory().getContents()), label + " changed player item custody");
        check(storage.getAmount(TrackingMode.PLAYER, group, target, "STONE") == balance, label + " changed the balance");
        check(nexus.getNexusTrackingManager().getSlotMaterial(group, target, 0, Material.AIR) == binding,
            label + " changed the node binding");
    }

    private void assertVetoedMenuActions(InventoryView view, String group) {
        var storage = nexus.getStorageManager();
        var target = player.getUniqueId();
        int balance = storage.getAmount(TrackingMode.PLAYER, group, target, "STONE");
        Material binding = nexus.getNexusTrackingManager().getSlotMaterial(group, target, 0, Material.AIR);
        check(menuClick(view, 0, ClickType.RIGHT, InventoryAction.PICKUP_HALF, true), "regular veto was cleared");
        check(menuClick(view, menuHotbar(view, 1), ClickType.SHIFT_LEFT,
            InventoryAction.MOVE_TO_OTHER_INVENTORY, true), "shift veto was cleared");
        check(menuDrag(view, true), "drag veto was cleared");
        check(storage.getAmount(TrackingMode.PLAYER, group, target, "STONE") == balance, "vetoed action changed balance");
        check(nexus.getNexusTrackingManager().getSlotMaterial(group, target, 0, Material.AIR) == binding,
            "vetoed drag changed the binding");
    }

    private void assertInertMenuClicks(InventoryView view, String group) {
        var storage = nexus.getStorageManager();
        var target = player.getUniqueId();
        int balance = storage.getAmount(TrackingMode.PLAYER, group, target, "STONE");
        check(menuClick(view, 0, ClickType.NUMBER_KEY, InventoryAction.HOTBAR_SWAP, false), "number key exposed a node");
        check(menuClick(view, 0, ClickType.MIDDLE, InventoryAction.CLONE_STACK, false), "middle-click exposed a node");
        check(menuClick(view, menuHotbar(view, 1), ClickType.DOUBLE_CLICK,
            InventoryAction.COLLECT_TO_CURSOR, false), "double-click could collect display items");
        check(!menuClick(view, menuHotbar(view, 1), ClickType.LEFT, InventoryAction.PICKUP_ALL, false),
            "ordinary inventory click was blocked");
        var creative = new InventoryCreativeEvent(view, InventoryType.SlotType.CONTAINER, 0, new ItemStack(Material.DIRT));
        Bukkit.getPluginManager().callEvent(creative);
        check(creative.isCancelled(), "creative action exposed a node");
        check(storage.getAmount(TrackingMode.PLAYER, group, target, "STONE") == balance, "unsupported click changed balance");
    }

    private void assertNoMenuOffer(InventoryView view, String group) {
        var target = player.getUniqueId();
        var storage = nexus.getStorageManager();
        int balance = storage.getAmount(TrackingMode.PLAYER, group, target, "STONE");
        Material binding = nexus.getNexusTrackingManager().getSlotMaterial(group, target, 0, Material.AIR);
        check(menuClick(view, menuHotbar(view, 1), ClickType.SHIFT_RIGHT,
            InventoryAction.MOVE_TO_OTHER_INVENTORY, false), "tool mode allowed vanilla shift transfer");
        check(menuDrag(view, false), "tool mode allowed vanilla drag transfer");
        check(storage.getAmount(TrackingMode.PLAYER, group, target, "STONE") == balance
            && nexus.getNexusTrackingManager().getSlotMaterial(group, target, 0, Material.AIR) == binding,
            "an offer mutated storage in a tool mode");
    }

    private int menuHotbar(InventoryView view, int slot) {
        return view.getTopInventory().getSize() + 27 + slot;
    }

    private int invCount(Material material) {
        return player.getInventory().all(material).values().stream().mapToInt(ItemStack::getAmount).sum();
    }

    private boolean menuClick(InventoryView view, int slot, ClickType type, InventoryAction action, boolean vetoed) {
        var click = new InventoryClickEvent(view, InventoryType.SlotType.CONTAINER, slot, type, action, 1);
        click.setCancelled(vetoed);
        Bukkit.getPluginManager().callEvent(click);
        return click.isCancelled();
    }

    private boolean menuDrag(InventoryView view, boolean vetoed) {
        return menuDrag(view, 0, new ItemStack(Material.DIRT), vetoed);
    }

    private boolean menuDrag(InventoryView view, int slot, ItemStack stack, boolean vetoed) {
        var drag = new InventoryDragEvent(view, null, stack, true, Map.of(slot, stack));
        drag.setCancelled(vetoed);
        Bukkit.getPluginManager().callEvent(drag);
        return drag.isCancelled();
    }

    private void leaderboardCommands() {
        var first = new UUID(0, 1);
        var second = new UUID(0, 2);
        var debt = new UUID(0, 3);
        try (var connection = openStorageConnection(); var sql = connection.createStatement()) {
            sql.executeUpdate("""
                INSERT INTO nexus_storage (uuid, mode, world_group, material, amount) VALUES
                    ('%2$s', 'player', 'default', 'STONE', 2147483647),
                    ('%2$s', 'player', 'builders', 'STONE', 100),
                    ('%1$s', 'player', 'default', 'STONE', 2147483647),
                    ('%1$s', 'player', 'builders', 'STONE', 110),
                    ('%1$s', 'player', 'default', 'DIRT', -10),
                    ('%3$s', 'player', 'default', 'STONE', 9),
                    ('%3$s', 'player', 'builders', 'STONE', -10),
                    ('%3$s', 'server', 'default', 'STONE', 2147483647),
                    ('%3$s', 'server', 'builders', 'STONE', 10)
                """.formatted(first, second, debt));
        } catch (ReflectiveOperationException | java.sql.SQLException e) {
            throw new IllegalStateException("could not seed leaderboard balances", e);
        }

        updateTracking("player");
        var current = command("nexus", "leaderboard");
        updateTracking("server");
        var server = command("nexus", "leaderboard");
        var lifetime = command("nexus", "leaderboard lifetime");
        var realDeposits = nexus.getStorageManager().getTopLifetimeDeposits(10);
        check(!realDeposits.isEmpty(), "expected accepted gameplay deposits earlier in the smoke run");
        check(lifetime.getFirst().contains("Lifetime Deposits"), "unexpected lifetime heading " + lifetime);
        check(lifetime.size() == realDeposits.size() + 1 && lifetime.get(1).endsWith("§b" + realDeposits.getFirst().getValue()),
            "lifetime leaderboard did not render accepted gameplay deposits " + lifetime);
        check(lifetime.stream().noneMatch(line -> line.contains(first.toString()) || line.contains(second.toString())
            || line.contains(debt.toString())), "current balances appeared in the lifetime leaderboard " + lifetime);
        updateTracking("player");

        awaitLeaderboardCommands(current, server, first, second, debt, 100);
    }

    private void awaitLeaderboardCommands(List<String> current, List<String> server, UUID first, UUID second, UUID debt,
                                          int remainingTicks) {
        if ((current.isEmpty() || server.isEmpty()) && remainingTicks > 0) {
            later(1, "leaderboard results", () -> awaitLeaderboardCommands(current, server, first, second, debt, remainingTicks - 1));
            return;
        }
        check(current.size() >= 3 && current.getFirst().contains("Current Net Balance")
            && ChatColor.stripColor(current.get(1)).equals("#1 " + first + " - 2147483747")
            && ChatColor.stripColor(current.get(2)).equals("#2 " + second + " - 2147483747")
            && current.stream().noneMatch(line -> line.contains(debt.toString())),
            "unexpected player leaderboard " + current);
        check(server.size() >= 2 && server.getFirst().contains("Current Net Balance")
            && ChatColor.stripColor(server.get(1)).equals("#1 " + debt + " - 2147483657")
            && server.stream().noneMatch(line -> line.contains(first.toString()) || line.contains(second.toString())),
            "unexpected server leaderboard " + server);
        getLogger().info("LONG_LEADERBOARD_COMMANDS_PASS");
        player.getInventory().setItem(0, NexusItem.create());
        player.getInventory().setItem(35, null);
        nexus.getNexusGUI().openTrashFilterPanel(player);
        later(2, "deferred Void Filter return", this::checkDeferredFilterReturn);
    }

    private List<String> admin(String command) {
        return command("nexusadmin", command);
    }

    private List<String> command(String name, String arguments) {
        List<String> messages = new ArrayList<>();
        var console = Bukkit.getConsoleSender();
        var sender = (CommandSender) Proxy.newProxyInstance(getClassLoader(), new Class<?>[]{CommandSender.class},
            (proxy, method, args) -> {
                if (method.getName().equals("sendMessage") && args.length == 1 && args[0] instanceof String message) {
                    messages.add(message);
                }
                try {
                    return method.invoke(console, args);
                } catch (InvocationTargetException failure) {
                    throw failure.getCause();
                }
            });
        check(nexus.getCommand(name).execute(sender, name, arguments.split(" ")),
            "unhandled command " + name + " " + arguments);
        return messages;
    }

    private String confirmation(List<String> messages) {
        String prefix = "/nexusadmin ";
        return messages.stream().filter(line -> line.contains("Confirm within 2 minutes with") && line.contains(prefix))
            .map(line -> line.substring(line.indexOf(prefix) + prefix.length())).findFirst()
            .orElseThrow(() -> new IllegalStateException("No merge confirmation in " + messages));
    }

    public final class NativePickupHooks implements Listener {
        @EventHandler(priority = EventPriority.HIGHEST)
        public void veto(EntityPickupItemEvent event) {
            if (vetoPickup && isProbePickup(event)) event.setCancelled(true);
        }

        @EventHandler(priority = EventPriority.MONITOR)
        public void observe(EntityPickupItemEvent event) {
            if (isProbePickup(event)) {
                pickups.add(new Pickup(event.getItem().getItemStack().getAmount(), event.getRemaining(), event.isCancelled()));
                if (afterPickupObservation != null) {
                    Runnable change = afterPickupObservation;
                    afterPickupObservation = null;
                    change.run();
                }
            }
        }

        @SuppressWarnings("deprecation")
        @EventHandler(priority = EventPriority.HIGHEST)
        public void vetoLegacy(PlayerPickupItemEvent event) {
            if (vetoLegacyPickup && event.getPlayer().equals(player) && event.getItem().equals(ground)) {
                event.setCancelled(true);
            }
        }

        @SuppressWarnings("deprecation")
        @EventHandler(priority = EventPriority.MONITOR)
        public void observeLegacy(PlayerPickupItemEvent event) {
            if (event.getPlayer().equals(player) && event.getItem().equals(ground)) {
                legacyPickups.add(new Pickup(event.getItem().getItemStack().getAmount(), event.getRemaining(), event.isCancelled()));
            }
        }
    }

    @EventHandler(priority = EventPriority.HIGH)
    public void externalDeathDrops(PlayerDeathEvent event) {
        if (!event.getEntity().equals(player) || deathCase != DeathCase.EXTERNAL) return;
        takeNexusDrop(event);
    }

    private void takeNexusDrop(PlayerDeathEvent event) {
        // Model a grave plugin that takes ownership of a drop during PlayerDeathEvent.
        var drops = event.getDrops().iterator();
        while (drops.hasNext()) {
            ItemStack drop = drops.next();
            if (!isMarkedNexus(drop)) continue;
            check(Arrays.stream(event.getEntity().getInventory().getContents()).anyMatch(drop::equals),
                "exact grave could not match the Nexus drop to an inventory slot");
            externalDrop = drop.clone();
            drops.remove();
            break;
        }
    }

    @EventHandler(priority = EventPriority.HIGHEST)
    public void vetoNexusSpawn(ItemSpawnEvent event) {
        if (deathCase != DeathCase.CANCELLED_DROP || !isMarkedNexus(event.getEntity().getItemStack())) return;
        cancelledDrops++;
        event.setCancelled(true);
    }

    @EventHandler(priority = EventPriority.HIGHEST)
    public void vetoNexusDrop(PlayerDropItemEvent event) {
        if (deathCase != DeathCase.CANCELLED_PLAYER_DROP || !isMarkedNexus(event.getItemDrop().getItemStack())) return;
        cancelledPlayerDrops++;
        event.setCancelled(true);
    }

    @EventHandler(priority = EventPriority.HIGHEST)
    public void keepInventoryForDeath(PlayerDeathEvent event) {
        if (!event.getEntity().equals(player)) return;
        if (deathCase == DeathCase.LATE_KEEP) {
            // Paper precomputed drops before this change.
            event.setKeepInventory(true);
            event.getDrops().removeIf(item -> !isPreview(item) && !NexusItem.isNexusItem(item));
        } else if (deathCase == DeathCase.CLEARED_KEEP) {
            event.setKeepInventory(true);
            event.getDrops().clear();
        }
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void death(PlayerDeathEvent event) {
        if (!event.getEntity().equals(player)) return;
        run("death event " + deathCase, () -> {
            if (deathCase == DeathCase.LATE_EXTERNAL) takeNexusDrop(event);
            if (deathCase == DeathCase.MONITOR_KEEP) {
                event.setKeepInventory(true);
                event.getDrops().clear();
            }
            boolean keep = deathCase == DeathCase.KEEP || deathCase == DeathCase.LATE_KEEP
                || deathCase == DeathCase.MONITOR_KEEP || deathCase == DeathCase.CLEARED_KEEP || deathCase == DeathCase.RETRY;
            check(event.getKeepInventory() == keep,
                "unexpected keep-inventory flag");
            check(event.getDrops().stream().noneMatch(PaperSmokeProbe::isPreview), "projection entered death drops");
            long drops = event.getDrops().stream().filter(NexusItem::isNexusItem).count();
            boolean expectDrop = deathCase == DeathCase.NORMAL || deathCase == DeathCase.REPLACED
                || deathCase == DeathCase.CURSOR || deathCase == DeathCase.CANCELLED_DROP
                || deathCase == DeathCase.CANCELLED_PLAYER_DROP;
            check(drops == (expectDrop ? 1 : 0), "unexpected Nexus death-drop count " + drops);
            if (expectDrop) {
                check(event.getDrops().stream().anyMatch(PaperSmokeProbe::isMarkedNexus), "death drop lost original metadata");
            }
        });
    }

    @EventHandler
    public void respawn(PlayerRespawnEvent event) {
        if (!event.getPlayer().equals(player)) return;
        event.setRespawnLocation(arena);
        later(8, "post-respawn custody " + deathCase, () -> {
            var items = arena.getWorld().getNearbyEntities(arena, 10, 10, 10).stream()
                .filter(Item.class::isInstance).map(Item.class::cast).toList();
            var drops = items.stream().filter(item -> NexusItem.isNexusItem(item.getItemStack())).toList();
            check(items.stream().noneMatch(item -> isPreview(item.getItemStack())), "a projection spawned in the world");
            check(!isPreview(player.getItemOnCursor()), "respawn left a cursor projection");
            switch (deathCase) {
                case NORMAL, REPLACED, CURSOR -> {
                    check(countInventoryNexus() == 0 && drops.size() == 1 && isDeliveredNexus(drops.getFirst().getItemStack()),
                        "death should deliver one original Nexus to the world");
                    check(!hasSavedNexus(), "death left a second copy in recovery");
                    if (deathCase == DeathCase.REPLACED) {
                        check(items.stream().anyMatch(item -> item.getItemStack().getType() == Material.DIAMOND),
                            "restoring the Nexus overwrote the replacement item");
                    }
                }
                case KEEP, LATE_KEEP, MONITOR_KEEP, CLEARED_KEEP -> {
                    check(drops.isEmpty(), "keep-inventory death spawned a Nexus");
                    assertInventoryCustody("keep-inventory death");
                }
                case EXTERNAL, LATE_EXTERNAL -> {
                    check(isMarkedNexus(externalDrop), "external listener did not receive the original Nexus");
                    check(countInventoryNexus() == 0 && drops.isEmpty() && !hasSavedNexus(),
                        "external handoff left another Nexus");
                }
                case CANCELLED_PLAYER_DROP -> {
                    check(cancelledPlayerDrops == 1 && drops.isEmpty(), "cancelled player drop was delivered or retried");
                    assertInventoryCustody("cancelled player drop recovery");
                }
                case CANCELLED_DROP, RETRY -> {
                    check(cancelledDrops == 1 && drops.isEmpty(), "cancelled spawn was delivered or retried");
                    assertInventoryCustody("cancelled death-drop recovery");
                }
                case FINISHED -> throw new AssertionError("unexpected respawn");
            }
            items.forEach(Item::remove);
            getLogger().info("CUSTODY_" + switch (deathCase) {
                case NORMAL -> "DEATH_DROP";
                case KEEP -> "KEEP_INVENTORY";
                default -> deathCase.name();
            } + "_PASS");
            switch (deathCase) {
                case NORMAL -> killWithProjection(DeathCase.KEEP);
                case KEEP -> killWithProjection(DeathCase.LATE_KEEP);
                case LATE_KEEP -> killWithProjection(DeathCase.MONITOR_KEEP);
                case MONITOR_KEEP -> killWithProjection(DeathCase.CLEARED_KEEP);
                case CLEARED_KEEP -> {
                    fullInventoryRestore(event);
                    cursorRestore();
                    killWithProjection(DeathCase.REPLACED);
                }
                case REPLACED -> killWithProjection(DeathCase.CURSOR);
                case CURSOR -> killWithProjection(DeathCase.EXTERNAL);
                case EXTERNAL -> killWithProjection(DeathCase.LATE_EXTERNAL);
                case LATE_EXTERNAL -> killWithProjection(DeathCase.CANCELLED_PLAYER_DROP);
                case CANCELLED_PLAYER_DROP -> killWithProjection(DeathCase.CANCELLED_DROP);
                case CANCELLED_DROP -> {
                    deathCase = DeathCase.RETRY;
                    player.getWorld().setGameRule(GameRule.KEEP_INVENTORY, true);
                    player.setHealth(0);
                }
                case RETRY -> {
                    deathCase = DeathCase.FINISHED;
                    saveInterruptedProjection();
                }
                case FINISHED -> throw new AssertionError("unexpected respawn");
            }
        });
    }

    private void fullInventoryRestore(PlayerRespawnEvent retry) {
        equipProjection();
        var inventory = player.getInventory();
        for (int slot = 0; slot < inventory.getStorageContents().length; slot++) {
            inventory.setItem(slot, new ItemStack(Material.DIAMOND, 64));
        }
        int vetoes = cancelledDrops;
        deathCase = DeathCase.CANCELLED_DROP;
        nexus.disablePlacementMode(player);
        deathCase = DeathCase.CLEARED_KEEP;
        check(cancelledDrops == vetoes, "ordinary restore tried to spawn the saved Nexus");
        check(hasSavedNexus() && countInventoryNexus() == 0, "full inventory lost or duplicated saved custody");
        check(Arrays.stream(inventory.getStorageContents()).allMatch(item -> item.getType() == Material.DIAMOND
            && item.getAmount() == 64), "ordinary restore changed a full inventory");

        nexus.enablePlacementMode(player, BLOCK);
        check(hasSavedNexus(), "enabling placement again discarded pending recovery");
        inventory.setItem(5, null);
        // Run the same public respawn handler twice while this player is alive.
        var listener = Arrays.stream(PlayerRespawnEvent.getHandlerList().getRegisteredListeners())
            .filter(registered -> registered.getPlugin() == nexus)
            .map(registered -> registered.getListener())
            .filter(candidate -> candidate instanceof com.example.blocknexus.NexusPlacementListener)
            .map(com.example.blocknexus.NexusPlacementListener.class::cast).findFirst().orElseThrow();
        listener.onRespawn(retry);
        listener.onRespawn(retry);
        assertInventoryCustody("full inventory retry");
        check(isMarkedNexus(inventory.getItem(5)), "recovery did not use the available slot");
        getLogger().info("CUSTODY_FULL_INVENTORY_PASS");
    }

    private void moveProjectionToCursor() {
        var inventory = player.getInventory();
        var view = player.getOpenInventory();
        var click = new InventoryClickEvent(view, InventoryType.SlotType.QUICKBAR, 36,
            ClickType.LEFT, InventoryAction.PICKUP_ALL);
        Bukkit.getPluginManager().callEvent(click);
        check(!click.isCancelled(), "pickup of the projection was cancelled");
        view.setCursor(inventory.getItem(0));
        inventory.setItem(0, new ItemStack(Material.DIAMOND));
        check(isPreview(player.getItemOnCursor()), "projection did not reach the cursor");
    }

    private void cursorRestore() {
        equipProjection();
        moveProjectionToCursor();
        nexus.disablePlacementMode(player);
        assertInventoryCustody("cursor restore");
        check(!isPreview(player.getItemOnCursor()), "restore left cursor projection");
        check(player.getInventory().getItem(0).getType() == Material.DIAMOND, "restore overwrote the cursor's former slot");
        getLogger().info("CUSTODY_CURSOR_RESTORE_PASS");
    }

    private void beginPickup() {
        updateTracking("player");
        player.setGameMode(GameMode.SURVIVAL);
        player.addAttachment(this, "blocknexus.autodeposit", true);
        player.addAttachment(this, "blocknexus.use", true);
        player.addAttachment(this, "blocknexus.place", true);
        UUID id = player.getUniqueId();
        var storage = nexus.getStorageManager();
        var tracking = nexus.getNexusTrackingManager();
        String group = nexus.getWorldGroupName(player);
        int previousBase = nexus.getConfig().getInt("nexus.bins.base");
        int previousSlots = storage.getUpgradedSlots(group, id);
        Material previousThird = tracking.getSlotMaterial(group, id, 2, null);
        tracking.setSlotMaterial(group, id, 0, null);
        tracking.setSlotMaterial(group, id, 2, BLOCK);
        storage.setUpgradedSlotsExact(group, id, 1);
        updateConfig(Map.of("nexus.bins.base", 3));

        arena = new Location(player.getWorld(), 5.5, 153, 6.5);
        arena.clone().subtract(0, 1, 0).getBlock().setType(Material.STONE, false);
        arena.getBlock().setType(Material.AIR, false);
        arena.clone().add(0, 1, 0).getBlock().setType(Material.AIR, false);
        check(player.teleport(arena), "could not set up pickup arena");
        later(10, "Nexus-first pickup", () -> new NexusFirstProbe(group).begin(() -> {
            ground.remove();
            tracking.setSlotMaterial(group, id, 2, previousThird);
            tracking.setSlotMaterial(group, id, 0, BLOCK);
            storage.setUpgradedSlotsExact(group, id, previousSlots);
            updateConfig(Map.of("nexus.bins.base", previousBase));
            getLogger().info("P1_15_RAISED_BASE_PICKUP_PASS");
            checkEmptyServerNodes();
        }));
    }

    private enum PickupGate { NONE, UNPROTECTED, PERMISSION, ATTEMPT, LATE_ATTEMPT, DELAY, OWNER, LEGACY_VETO, ENTITY_VETO, MUTATION }
    private static final class LateAttemptListener implements Listener {}

    private record DirectPickup(String label, ItemStack drop, int inventory, int cap, int stored, int carried,
                                int ground, PickupGate gate, List<Pickup> callbacks) {
        DirectPickup(String label, int inventory, int cap, int stored, int carried, int ground,
                     PickupGate gate, Pickup... callbacks) {
            this(label, new ItemStack(BLOCK, 11), inventory, cap, stored, carried, ground, gate, List.of(callbacks));
        }

        DirectPickup(String label, int inventory, int cap, int stored, int carried, int ground) {
            this(label, inventory, cap, stored, carried, ground, PickupGate.NONE);
        }
    }

    private final class NexusFirstProbe implements Listener {
        private final String group;
        private final UUID owner = player.getUniqueId();
        private final int originalCap = nexus.getConfig().getInt("nexus.blocks-per-bin");
        private final PermissionAttachment permission = player.addAttachment(PaperSmokeProbe.this);
        private final Listener lateAttemptListener = new LateAttemptListener();
        private Class<? extends PlayerEvent> attemptType;
        private boolean pickupHooksRegistered = true;
        private int attempts;
        private int firstRemaining;
        private int maxSlotAmount;
        private Material watched;
        private PickupGate gate;

        NexusFirstProbe(String group) {
            this.group = group;
        }

        void begin(Runnable done) {
            observeDirectPickup();
            var storage = nexus.getStorageManager();
            boolean originalSounds = storage.isSoundEffectsEnabled(owner);
            storage.setSoundEffectsEnabled(owner, true);

            var modified = new ItemStack(BLOCK, 11);
            var meta = modified.getItemMeta();
            meta.setDisplayName("Marked smoke block");
            modified.setItemMeta(meta);
            var full = new Pickup(11, 0, false);
            var directPartial = new Pickup(5, 6, false);
            var vetoedPartial = new Pickup(5, 6, true);
            runCases(List.of(
                new DirectPickup("protected full fit", 0, 11, 11, 0, 0, PickupGate.NONE, full),
                new DirectPickup("protected partial fit", 62, 11, 11, 62, 0, PickupGate.NONE, full),
                new DirectPickup("protected zero fit", 64, 11, 11, 64, 0, PickupGate.NONE, full),
                new DirectPickup("protected capped full fit", 0, 5, 5, 6, 0, PickupGate.NONE, directPartial, new Pickup(6, 0, false)),
                new DirectPickup("protected capped partial fit", 62, 5, 5, 64, 4, PickupGate.NONE, directPartial, new Pickup(2, 4, false)),
                new DirectPickup("protected capped zero fit", 64, 5, 5, 64, 6, PickupGate.NONE, directPartial),
                new DirectPickup("disabled auto-pickup", 0, 11, 0, 11, 0, PickupGate.PERMISSION, full),
                new DirectPickup("ineligible block metadata", modified, 0, 11, 0, 11, 0, PickupGate.NONE, List.of(full)),
                new DirectPickup("attempt veto", 62, 11, 0, 62, 11, PickupGate.ATTEMPT),
                new DirectPickup("late attempt veto", 62, 11, 0, 62, 11, PickupGate.LATE_ATTEMPT),
                new DirectPickup("pickup delay", 0, 11, 0, 0, 11, PickupGate.DELAY),
                new DirectPickup("different owner", 0, 11, 0, 0, 11, PickupGate.OWNER, full),
                new DirectPickup("legacy pickup veto with room", 0, 5, 0, 0, 11, PickupGate.LEGACY_VETO, vetoedPartial),
                new DirectPickup("entity pickup veto with room", 62, 5, 0, 62, 11, PickupGate.ENTITY_VETO, vetoedPartial),
                new DirectPickup("legacy pickup veto with no room", 64, 5, 0, 64, 11, PickupGate.LEGACY_VETO, vetoedPartial),
                new DirectPickup("entity pickup veto with no room", 64, 5, 0, 64, 11, PickupGate.ENTITY_VETO, vetoedPartial),
                new DirectPickup("mutated zero-fit drop", 64, 5, 0, 64, 11, PickupGate.MUTATION, directPartial),
                new DirectPickup("direct full fit", 0, 11, 11, 0, 0, PickupGate.UNPROTECTED),
                new DirectPickup("direct partial fit", 62, 11, 11, 62, 0, PickupGate.UNPROTECTED),
                new DirectPickup("direct zero fit", 64, 11, 11, 64, 0, PickupGate.UNPROTECTED),
                new DirectPickup("direct capped full fit", 0, 5, 5, 6, 0, PickupGate.UNPROTECTED),
                new DirectPickup("Void Filter with room", new ItemStack(Material.FEATHER, 3), 0, 11, 0, 0, 0,
                    PickupGate.UNPROTECTED, List.of()),
                new DirectPickup("Void Filter with zero room", new ItemStack(Material.FEATHER, 3), 64, 11, 0, 0, 3,
                    PickupGate.UNPROTECTED, List.of())
            ).iterator(), () -> {
                setPickupHooksRegistered(true);
                failedTransfer(() -> dirtPlacement(() -> {
                    HandlerList.unregisterAll(this);
                    permission.remove();
                    storage.setSoundEffectsEnabled(owner, originalSounds);
                    updateConfig(Map.of("nexus.blocks-per-bin", originalCap));
                    getLogger().info("PICKUP_PARTIAL_PASS");
                    getLogger().info("PICKUP_NO_FIT_PASS");
                    getLogger().info("PICKUP_CANCELLED_PASS");
                    getLogger().info("NEXUS_FIRST_PICKUP_PASS");
                    done.run();
                }));
            });
        }

        private void observeDirectPickup() {
            try {
                var manager = Bukkit.getPluginManager();
                attemptType = Class.forName("org.bukkit.event.player.PlayerAttemptPickupItemEvent")
                    .asSubclass(PlayerEvent.class);
                var getItem = attemptType.getMethod("getItem");
                var getRemaining = attemptType.getMethod("getRemaining");
                manager.registerEvent(attemptType, this, EventPriority.HIGHEST, (listener, event) -> {
                    try {
                        if (((PlayerEvent) event).getPlayer().equals(player) && getItem.invoke(event).equals(ground)) {
                            if (attempts++ == 0) firstRemaining = (int) getRemaining.invoke(event);
                            if (gate == PickupGate.ATTEMPT) ((Cancellable) event).setCancelled(true);
                        }
                    } catch (ReflectiveOperationException failure) {
                        throw new EventException(failure);
                    }
                }, PaperSmokeProbe.this);
                var changed = Class.forName("io.papermc.paper.event.player.PlayerInventorySlotChangeEvent")
                    .asSubclass(PlayerEvent.class);
                var newItem = changed.getMethod("getNewItemStack");
                manager.registerEvent(changed, this, EventPriority.MONITOR, (listener, event) -> {
                    if (!((PlayerEvent) event).getPlayer().equals(player)) return;
                    try {
                        ItemStack stack = (ItemStack) newItem.invoke(event);
                        if (stack != null && stack.getType() == watched) maxSlotAmount = Math.max(maxSlotAmount, stack.getAmount());
                    } catch (ReflectiveOperationException failure) {
                        throw new EventException(failure);
                    }
                }, PaperSmokeProbe.this);
            } catch (ReflectiveOperationException failure) {
                throw new IllegalStateException("Could not observe the native Paper attempt and slot events", failure);
            }
        }

        private void runCases(Iterator<DirectPickup> cases, Runnable done) {
            if (!cases.hasNext()) {
                done.run();
                return;
            }
            var test = cases.next();
            gate = test.gate();
            vetoLegacyPickup = gate == PickupGate.LEGACY_VETO;
            vetoPickup = gate == PickupGate.ENTITY_VETO;
            setPickupHooksRegistered(gate != PickupGate.UNPROTECTED);
            if (gate == PickupGate.LATE_ATTEMPT) {
                Bukkit.getPluginManager().registerEvent(attemptType, lateAttemptListener, EventPriority.MONITOR, (listener, event) -> {
                    if (((PlayerEvent) event).getPlayer().equals(player)) ((Cancellable) event).setCancelled(true);
                }, PaperSmokeProbe.this, true);
            }
            if (nexus.getConfig().getInt("nexus.blocks-per-bin") != test.cap()) {
                updateConfig(Map.of("nexus.blocks-per-bin", test.cap()));
            }
            resetLedger();
            permission.setPermission("blocknexus.autodeposit", gate != PickupGate.PERMISSION);
            long before = lifetime();
            watched = test.drop().getType();
            maxSlotAmount = watched == BLOCK ? test.inventory() : 0;
            attempts = 0;
            player.sendMessage("Nexus pickup sound " + test.label());
            spawnPickup(test.inventory(), test.drop(), gate == PickupGate.DELAY ? 100 : 0,
                gate == PickupGate.OWNER ? UUID.randomUUID() : owner);
            if (gate == PickupGate.MUTATION) {
                afterPickupObservation = () -> {
                    var changed = ground.getItemStack();
                    var meta = changed.getItemMeta();
                    meta.setDisplayName("Changed by the pickup listener");
                    changed.setItemMeta(meta);
                    ground.setItemStack(changed);
                };
            }
            later(12, test.label(), () -> {
                check(gate == PickupGate.DELAY ? attempts == 0 : attempts > 0,
                    test.label() + " produced unexpected native attempts " + attempts);
                int fit = test.inventory() == 0 ? test.drop().getAmount() : watched == BLOCK ? 64 - test.inventory() : 0;
                check(gate == PickupGate.DELAY || firstRemaining == Math.max(0, test.drop().getAmount() - fit),
                    test.label() + " did not start with the expected native fit, remaining " + firstRemaining);
                assertTotals(test, before);
                assertCallbacks(test);
                if (gate == PickupGate.UNPROTECTED || gate == PickupGate.NONE) {
                    check(maxSlotAmount <= test.carried(), test.label() + " temporarily inserted directly handled items");
                }
                if (gate == PickupGate.MUTATION) {
                    check(ground.getItemStack().getItemMeta().getDisplayName().equals("Changed by the pickup listener"),
                        "direct pickup lost the listener's metadata change");
                }
                HandlerList.unregisterAll(lateAttemptListener);
                runCases(cases, done);
            });
        }

        private void setPickupHooksRegistered(boolean registered) {
            if (pickupHooksRegistered == registered) return;
            if (registered) Bukkit.getPluginManager().registerEvents(nativePickupHooks, PaperSmokeProbe.this);
            else HandlerList.unregisterAll(nativePickupHooks);
            pickupHooksRegistered = registered;
        }

        private void assertCallbacks(DirectPickup test) {
            List<Pickup> expected = test.callbacks();
            if (gate == PickupGate.LEGACY_VETO) {
                check(!legacyPickups.isEmpty() && legacyPickups.stream().allMatch(expected.getFirst()::equals) && pickups.isEmpty(),
                    "wrong legacy veto amount or a veto reached the entity callback: " + legacyPickups + "/" + pickups);
            } else if (gate == PickupGate.ENTITY_VETO) {
                var allowed = new Pickup(5, 6, false);
                check(!pickups.isEmpty() && pickups.stream().allMatch(expected.getFirst()::equals)
                    && legacyPickups.size() == pickups.size() && legacyPickups.stream().allMatch(allowed::equals),
                    "wrong entity veto amount or cancellation state: " + legacyPickups + "/" + pickups);
            } else if (gate == PickupGate.OWNER) {
                // Paper fires its native callbacks before checking the drop's owner.
                check(!pickups.isEmpty() && legacyPickups.equals(pickups) && pickups.stream().allMatch(expected.getFirst()::equals),
                    "other owner's item received unexpected callbacks: " + legacyPickups + "/" + pickups);
            } else {
                check(pickups.equals(expected) && legacyPickups.equals(expected),
                    test.label() + " reported unexpected pickup callbacks: " + legacyPickups + "/" + pickups);
            }
        }

        private void assertTotals(DirectPickup test, long before) {
            int groundAmount = ground.isValid() ? ground.getItemStack().getAmount() : 0;
            check(groundAmount == test.ground() && invCount(test.drop().getType()) == test.carried(),
                test.label() + " changed inventory or ground amounts: " + invCount(test.drop().getType()) + "/" + groundAmount);
            check(nexus.getStorageManager().getAmount(TrackingMode.PLAYER, group, owner, BLOCK.name()) == test.stored(),
                test.label() + " credited the wrong quantity");
            check(lifetime() == before + test.stored(), test.label() + " charged lifetime more than once");
        }

        private void failedTransfer(Runnable done) {
            player.sendMessage("Nexus pickup sound failed with vanilla room");
            resetLedger();
            long before = lifetime();
            watched = BLOCK;
            spawnPickup(0, new ItemStack(BLOCK, 11), 0, owner);
            try {
                var blocker = blockNextTransfer();
                try {
                    touchGround();
                    later(3, "native pickup after failed Nexus admission", () -> {
                        try (blocker) {
                            assertTotals(new DirectPickup("failed admission with room", 0, 11, 0, 11, 0), before);
                            var nativePickup = List.of(new Pickup(11, 0, false));
                            check(legacyPickups.equals(nativePickup) && pickups.equals(nativePickup),
                                "failed admission announced extra pickups: " + legacyPickups + "/" + pickups);
                        } catch (Exception failure) {
                            throw new IllegalStateException("Could not end the native pickup admission fixture", failure);
                        }
                        getLogger().info("PICKUP_NATIVE_ADMISSION_FAILURE_PASS");
                        failedDirectTransfer(done);
                    });
                } catch (RuntimeException failure) {
                    blocker.close();
                    throw failure;
                }
            } catch (Exception failure) {
                throw new IllegalStateException("Could not inject a failed native pickup transfer", failure);
            }
        }

        private void failedDirectTransfer(Runnable done) {
            var storage = nexus.getStorageManager();
            player.sendMessage("Nexus pickup sound failed");
            resetLedger();
            long before = lifetime();
            watched = BLOCK;
            maxSlotAmount = 64;
            spawnPickup(64, new ItemStack(BLOCK, 11), 0, owner);
            try {
                failNextTransfer(this::touchGround);
            } catch (Exception failure) {
                throw new IllegalStateException("Could not inject a failed pickup transfer", failure);
            }
            assertTotals(new DirectPickup("rejected journal write", 64, 11, 0, 64, 11), before);
            check(legacyPickups.isEmpty() && pickups.isEmpty(), "a rejected direct deposit announced a pickup");
            player.sendMessage("Nexus pickup sound retry");
            later(12, "native retry after failed storage", () -> {
                assertTotals(new DirectPickup("retry after failure", 64, 11, 11, 64, 0), before);
                var directPickup = List.of(new Pickup(11, 0, false));
                check(legacyPickups.equals(directPickup) && pickups.equals(directPickup),
                    "successful retry reported unexpected callback amounts");
                player.sendMessage("Nexus pickup sound muted");
                storage.setSoundEffectsEnabled(owner, false);
                resetLedger();
                spawnPickup(64, new ItemStack(BLOCK, 11), 0, owner);
                later(12, "muted Nexus pickup", () -> {
                    assertTotals(new DirectPickup("muted pickup", 64, 11, 11, 64, 0), before + 11);
                    player.sendMessage("Nexus pickup sound end");
                    storage.setSoundEffectsEnabled(owner, true);
                    done.run();
                });
            });
        }

        private void dirtPlacement(Runnable done) {
            var storage = nexus.getStorageManager();
            var dirt = Material.DIRT;
            updateConfig(Map.of("nexus.blocks-per-bin", -1));
            long before = lifetime();
            storage.setAmount(TrackingMode.PLAYER, group, owner, dirt.name(), 153_600);
            nexus.getNexusTrackingManager().setSlotMaterial(group, owner, 2, dirt);
            watched = dirt;
            maxSlotAmount = 0;
            attempts = 0;
            spawnPickup(64, new ItemStack(dirt, 11), 0, owner);
            var inventory = player.getInventory();
            inventory.setHeldItemSlot(0);
            nexus.enablePlacementMode(player, dirt);
            for (int slot = 1; slot < 9; slot++) inventory.setItem(slot, new ItemStack(dirt, 64));
            check(isPreview(inventory.getItem(0)) && countInventoryNexus() == 0, "Nexus was not parked in placement mode");
            var beforePickup = Arrays.stream(inventory.getStorageContents()).map(ItemStack::clone).toArray(ItemStack[]::new);
            later(12, "full hotbar with Dirt placement active", () -> {
                check(attempts > 0 && firstRemaining == 11, "Dirt test had native inventory room");
                check(pickups.equals(List.of(new Pickup(11, 0, false))), "Dirt drop did not reach the protection hook once: " + pickups);
                check(!ground.isValid() && storage.getAmount(TrackingMode.PLAYER, group, owner, dirt.name()) == 153_611
                    && lifetime() == before + 11, "Dirt did not go straight to the bound node exactly once");
                check(Arrays.equals(beforePickup, inventory.getStorageContents()), "direct Dirt pickup changed the full inventory");
                nexus.disablePlacementMode(player);
                storage.setAmount(TrackingMode.PLAYER, group, owner, dirt.name(), 0);
                nexus.getNexusTrackingManager().setSlotMaterial(group, owner, 2, BLOCK);
                getLogger().info("NEXUS_FIRST_FULL_HOTBAR_PLACEMENT_PASS");
                done.run();
            });
        }

        private void touchGround() {
            try {
                // Run the real Paper pickup path while the outbox failure is armed on this tick.
                Object entity = ground.getClass().getMethod("getHandle").invoke(ground);
                Object target = player.getClass().getMethod("getHandle").invoke(player);
                var touch = Arrays.stream(entity.getClass().getMethods())
                    .filter(method -> method.getName().equals("playerTouch") && method.getParameterCount() == 1
                        && method.getParameterTypes()[0].isInstance(target))
                    .findFirst().orElseThrow();
                touch.invoke(entity, target);
            } catch (ReflectiveOperationException failure) {
                throw new IllegalStateException("Could not run the native pickup attempt", failure);
            }
        }

        private void resetLedger() {
            nexus.getStorageManager().setAmount(TrackingMode.PLAYER, group, owner, BLOCK.name(), 0);
        }

        private long lifetime() {
            var totals = nexus.getStorageManager().getTopLifetimeDeposits(1);
            return totals.isEmpty() ? 0 : totals.getFirst().getValue();
        }
    }

    private void checkEmptyServerNodes() {
        Object original = nexus.getConfig().get("tracking.server-bins.materials");
        updateConfig(Map.of("tracking.mode", "server", "tracking.server-bins.materials", List.of()));
        check(nexus.getServerBinMaterialMap().isEmpty() && nexus.getServerBinMaterials().isEmpty(),
            "empty list exposed a fixed Node");
        pickup(62, () -> {
            check(pickups.equals(List.of(new Pickup(2, 9, false))), "empty list did not allow vanilla pickup");
            check(player.getInventory().getItem(1).getAmount() == 64 && ground.getItemStack().getAmount() == 9
                && nexus.getStorageManager().getAmount(player.getUniqueId(), BLOCK.name()) == 0,
                "empty list auto-deposited a block");
            ground.remove();
            updateConfig(Map.of("tracking.mode", "player", "tracking.server-bins.materials", original));
            getLogger().info("EMPTY_SERVER_NODES_PASS");
            beginVoidFilterChecks();
        });
    }

    private void beginVoidFilterChecks() {
        nexus.getNexusGUI().openPersonalNexus(player);
        var personal = player.getOpenInventory();
        check(menuClick(personal, personal.getTopInventory().getSize() - 8,
            ClickType.LEFT, InventoryAction.PICKUP_ALL, false), "Void Filter footer was not protected");
        later(4, "Void Filter menu", () -> {
            var view = player.getOpenInventory();
            check(view != personal, "the Void Filter did not open");
            var top = view.getTopInventory();
            var rules = top.getItem(top.getSize() - 1).getItemMeta().getLore();
            check(rules.stream().anyMatch(line -> line.contains("all world groups"))
                && rules.stream().anyMatch(line -> line.contains("by type only")), "missing scope or match rules");
            for (int slot : new int[]{0, 1, 2, 4, 6}) {
                check(top.getItem(slot).getType() == Material.BARRIER, "unreadable row did not render inactive at " + slot);
            }
            check(top.getItem(3).getType() == Material.FEATHER, "recognized legacy sample did not load");
            runVoidFilterCases(List.of(
                new FilterCheck("corrupt sample", new ItemStack(Material.ROTTEN_FLESH, 3), 3),
                new FilterCheck("missing sample", new ItemStack(Material.STRING, 3), 3),
                new FilterCheck("unrecognized sample", new ItemStack(Material.BONE, 3), 3),
                new FilterCheck("invalid encoding around a recognizable YAML sample", new ItemStack(Material.GUNPOWDER, 3), 3),
                new FilterCheck("recognized legacy sample", new ItemStack(Material.FEATHER, 3), 0)
            ).iterator(), () -> repairVoidFilter(view));
        });
    }

    private void repairVoidFilter(InventoryView view) {
        getLogger().info("VOID_FILTER_INACTIVE_PASS");
        var top = view.getTopInventory();
        ItemStack sample = voidFilterSample("saved", 1);
        view.setCursor(voidFilterSample("saved", 2));
        check(menuClick(view, 0, ClickType.LEFT, InventoryAction.SWAP_WITH_CURSOR, false), "repair click escaped the menu");
        awaitVoidFilterWrite(80, () -> {
            check(top.getItem(0).getType() == sample.getType(), "replacement sample did not activate the row");
            check(view.getCursor().equals(sample), "repair did not consume exactly one replacement");

            view.setCursor(voidFilterSample("different", 2));
            menuClick(view, 0, ClickType.LEFT, InventoryAction.SWAP_WITH_CURSOR, false);
            check(view.getCursor().equals(voidFilterSample("different", 1)), "different metadata should still void one item");
            view.setCursor(voidFilterSample("saved", 2));
            menuClick(view, 0, ClickType.LEFT, InventoryAction.SWAP_WITH_CURSOR, false);
            check(view.getCursor().equals(sample), "matching manual offer did not consume one item");
            view.setCursor(null);
            check(menuClick(view, 1, ClickType.LEFT, InventoryAction.PICKUP_ALL, false), "clear click escaped the menu");
            awaitVoidFilterWrite(80, () -> {
                check(top.getItem(1) == null && invCount(Material.STRING) == 0, "clear fabricated a return item or kept the row");
                runVoidFilterCases(List.of(
                    new FilterCheck("repaired exact sample", voidFilterSample("saved", 5), 0),
                    new FilterCheck("plain item with the same type", new ItemStack(Material.ROTTEN_FLESH, 3), 0),
                    new FilterCheck("different custom data with the same display name", voidFilterSample("different", 3), 0)
                ).iterator(), () -> {
                    getLogger().info("VOID_FILTER_TYPE_MATCH_PASS");
                    checkSameMaterialFilterSamples(view, () -> checkVoidFilterPolicy(view));
                });
            });
        });
    }

    private void checkSameMaterialFilterSamples(InventoryView view, Runnable complete) {
        var top = view.getTopInventory();
        check(top.getItem(50) == null && top.getItem(51).getType() == Material.ARROW, "first page arrows");
        menuClick(view, 51, ClickType.LEFT, InventoryAction.PICKUP_ALL, false);
        check(top.getItem(7).getType() == Material.BRICK && top.getItem(0) == null, "legacy slot 52 missing on page two");
        menuClick(view, 51, ClickType.LEFT, InventoryAction.PICKUP_ALL, false);
        check(top.getItem(51) == null && top.getItem(7) == null, "expected a blank third page");
        ItemStack alternate = voidFilterSample("alternate", 1);
        view.setCursor(alternate.clone());
        check(menuClick(view, 5, ClickType.LEFT, InventoryAction.SWAP_WITH_CURSOR, false),
            "offering the second sample escaped the Void Filter");
        check(view.getCursor().getType().isAir() && view.getTopInventory().getItem(5) == null
            && !voidFilterPending() && voidFilterMatches(alternate), "duplicate type created another entry");
        check(!Boolean.TRUE.equals(networkCall(nexus.getStorageManager(), "matchesTrashFilter",
            new Class<?>[]{UUID.class, ItemStack.class}, UUID.randomUUID(), alternate)),
            "sample matched another player's filter");

        ItemStack sword = new ItemStack(Material.IRON_SWORD);
        view.setCursor(sword.clone());
        menuClick(view, 50, ClickType.LEFT, InventoryAction.SWAP_WITH_CURSOR, false);
        check(view.getCursor().equals(sword) && top.getItem(7) == null, "footer consumed or moved the offer");
        menuClick(view, 5, ClickType.LEFT, InventoryAction.SWAP_WITH_CURSOR, false);
        awaitVoidFilterWrite(80, () -> {
            check(top.getItem(5).getType() == Material.IRON_SWORD && top.getItem(51) != null, "missing spare page");
            menuClick(view, 50, ClickType.LEFT, InventoryAction.PICKUP_ALL, false);
            check(top.getItem(7).getType() == Material.BRICK && top.getItem(5) == null, "page contents leaked");
            ItemStack damaged = sword.clone();
            var meta = (org.bukkit.inventory.meta.Damageable) damaged.getItemMeta();
            meta.setDamage(17);
            damaged.setItemMeta(meta);
            ItemStack enchanted = sword.clone();
            enchanted.addEnchantment(Enchantment.MENDING, 1);
            runVoidFilterCases(List.of(
                new FilterCheck("damaged sword", damaged, 0),
                new FilterCheck("enchanted sword", enchanted, 0),
                new FilterCheck("different sword material", new ItemStack(Material.GOLDEN_SWORD), 1)
            ).iterator(), () -> {
                menuClick(view, 51, ClickType.LEFT, InventoryAction.PICKUP_ALL, false);
                check(top.getItem(5).getType() == Material.IRON_SWORD, "page three lost its sample");
                menuClick(view, 5, ClickType.LEFT, InventoryAction.PICKUP_ALL, false);
                awaitVoidFilterWrite(80, () -> {
                    check(!voidFilterMatches(damaged) && voidFilterMatches(alternate)
                        && player.getInventory().removeItem(sword).isEmpty(), "clearing the sword filter failed");
                    check(top.getItem(5) == null && top.getItem(51) == null, "empty trailing page remained");
                    menuClick(view, 50, ClickType.LEFT, InventoryAction.PICKUP_ALL, false);
                    menuClick(view, 50, ClickType.LEFT, InventoryAction.PICKUP_ALL, false);
                    check(top.getItem(0).getType() == Material.ROTTEN_FLESH, "first page did not refresh");
                    getLogger().info("VOID_FILTER_PAGES_PASS");
                    getLogger().info("VOID_FILTER_MATERIAL_BUCKET_PASS");
                    complete.run();
                });
            });
        });
    }

    private void checkVoidFilterPolicy(InventoryView view) {
        String defaultGroup = nexus.getWorldGroupName(player);
        String world = player.getWorld().getName();
        String alternateGroup = "void-filter-fixture";
        check(nexus.createWorldGroup(alternateGroup), "could not create a different world group");
        PermissionAttachment access = player.addAttachment(this, "blocknexus.void-filter", true);
        ItemStack sample = voidFilterSample("saved", 3);
        runVoidFilterCases(List.of(
            new FilterCheck("Nexus put away", sample, 3, () -> player.getInventory().clear()),
            new FilterCheck("Nexus removed during pickup", sample, 3, () ->
                afterPickupObservation = () -> player.getInventory().clear(17)),
            new FilterCheck("Nexus carried again", sample, 0),
            new FilterCheck("filter permission removed", sample, 3, () -> {
                access.setPermission("blocknexus.void-filter", false);
                assertVoidFilterEditDenied(view);
            }),
            new FilterCheck("permission revoked during pickup", sample, 3, () -> {
                access.setPermission("blocknexus.void-filter", true);
                afterPickupObservation = () -> access.setPermission("blocknexus.void-filter", false);
            }),
            new FilterCheck("permission restored", sample, 0, () -> access.setPermission("blocknexus.void-filter", true)),
            new FilterCheck("Nexus use permission denied", sample, 3, () -> {
                access.setPermission("blocknexus.use", false);
                assertVoidFilterEditDenied(view);
            }),
            new FilterCheck("global feature disabled", sample, 3, () -> {
                access.unsetPermission("blocknexus.use");
                updateConfig(Map.of("nexus.void-filter.enabled", false));
                assertVoidFilterEditDenied(view);
            }),
            new FilterCheck("current group disables the filter", sample, 3, () -> {
                updateConfig(Map.of("nexus.void-filter.enabled", true));
                check(nexus.setWorldGroupFeature(defaultGroup, "void-filter", false), "could not disable group filtering");
                assertVoidFilterEditDenied(view);
            }),
            new FilterCheck("different allowed group shares the sample", sample, 0, () -> {
                check(nexus.assignWorldToWorldGroup(world, alternateGroup), "could not change the active world group");
                assertVoidFilterEditDenied(view);
            }),
            new FilterCheck("different group disables all Nexus use", sample, 3, () -> {
                check(nexus.setWorldGroupFeature(alternateGroup, "use", false), "could not disable group use");
            }),
            new FilterCheck("group changes during pickup", sample, 3, () -> {
                check(nexus.setWorldGroupFeature(alternateGroup, "use", true), "could not re-enable group use");
                afterPickupObservation = () -> check(nexus.clearWorldFromWorldGroups(world), "could not restore the group during pickup");
            }),
            new FilterCheck("original group re-enabled", sample, 0, () -> {
                check(nexus.setWorldGroupFeature(defaultGroup, "void-filter", true), "could not re-enable group filtering");
            })
        ).iterator(), () -> {
            player.removeAttachment(access);
            player.closeInventory();
            getLogger().info("VOID_FILTER_LIVE_POLICY_PASS");
            nexus.getNexusGUI().openTrashFilterPanel(player);
            later(4, "open asynchronous Void Filter test", () -> checkSlowVoidFilterSave(player.getOpenInventory()));

        });
    }

    private void checkSlowVoidFilterSave(InventoryView view) {
        ItemStack sample = voidFilterSample(Material.FLINT, "slow write", 1);
        withLockedDatabase("Void Filter save", 24, () -> {
            view.setCursor(voidFilterSample(Material.FLINT, "slow write", 3));
            check(menuClick(view, 7, ClickType.LEFT, InventoryAction.SWAP_WITH_CURSOR, false), "save click escaped the menu");
            check(voidFilterPending() && view.getCursor().equals(voidFilterSample(Material.FLINT, "slow write", 2)),
                "save did not reserve exactly one item");
            menuClick(view, 7, ClickType.LEFT, InventoryAction.SWAP_WITH_CURSOR, false);
            menuClick(view, 8, ClickType.LEFT, InventoryAction.SWAP_WITH_CURSOR, false);
        }, () -> {
            check(voidFilterPending() && !voidFilterMatches(sample) && view.getTopInventory().getItem(7) == null,
                "pending save published an active filter");
            check(view.getTopInventory().getItem(8) == null && view.getCursor().equals(voidFilterSample(Material.FLINT, "slow write", 2)),
                "a competing edit changed the reservation");
        }, () -> awaitVoidFilterWrite(80, () -> {
            check(voidFilterMatches(sample) && view.getTopInventory().getItem(7).getType() == sample.getType()
                && view.getTopInventory().getItem(8) == null, "only the first edit should commit");
            view.setCursor(null);
            getLogger().info("VOID_FILTER_SLOW_SAVE_AND_COMPETING_EDITS_PASS");
            checkVoidFilterWriteFailures(view, sample);
        }));
    }

    private void checkVoidFilterWriteFailures(InventoryView view, ItemStack sample) {
        runVoidFilterSql(List.of(
            "CREATE TRIGGER smoke_filter_insert BEFORE INSERT ON nexus_trash_filter WHEN NEW.slot=9 BEGIN SELECT RAISE(ABORT, 'filter insert fixture'); END",
            "CREATE TRIGGER smoke_filter_update BEFORE UPDATE ON nexus_trash_filter WHEN NEW.slot=6 BEGIN SELECT RAISE(ABORT, 'filter repair fixture'); END",
            "CREATE TRIGGER smoke_filter_delete BEFORE DELETE ON nexus_trash_filter WHEN OLD.slot=7 BEGIN SELECT RAISE(ABORT, 'filter clear fixture'); END"
        ), () -> {
            player.sendMessage("Void Filter failure check begins");
            ItemStack rejected = voidFilterSample(Material.CLAY_BALL, "write failure", 2);
            assertRejectedFilterOffer(view, 9, rejected, null, () ->
                assertRejectedFilterOffer(view, 6, rejected, Material.BARRIER, () -> {
                    view.setCursor(null);
                    int before = countSimilar(sample);
                    menuClick(view, 7, ClickType.LEFT, InventoryAction.PICKUP_ALL, false);
                    awaitVoidFilterWrite(80, () -> {
                        check(voidFilterMatches(sample) && view.getTopInventory().getItem(7).getType() == sample.getType()
                            && countSimilar(sample) == before, "failed clear removed or refunded an active sample");
                        player.sendMessage("Void Filter failure check ends");
                        runVoidFilterSql(List.of("DROP TRIGGER smoke_filter_insert", "DROP TRIGGER smoke_filter_update",
                            "DROP TRIGGER smoke_filter_delete"), () -> {
                            getLogger().info("VOID_FILTER_FAILED_WRITES_PASS");
                            checkVoidFilterRowConflict(view, sample);
                        });
                    });
                }));
        });
    }

    private void assertRejectedFilterOffer(InventoryView view, int slot, ItemStack offer, Material display, Runnable next) {
        view.setCursor(offer.clone());
        menuClick(view, slot, ClickType.LEFT, InventoryAction.SWAP_WITH_CURSOR, false);
        awaitVoidFilterWrite(80, () -> {
            ItemStack icon = view.getTopInventory().getItem(slot);
            check((icon == null ? null : icon.getType()) == display && offer.equals(view.getCursor())
                && !voidFilterMatches(offer), "failed save or repair activated a filter or lost the sample");
            next.run();
        });
    }

    private void checkVoidFilterRowConflict(InventoryView view, ItemStack sample) {
        runVoidFilterSql(List.of("UPDATE nexus_trash_filter SET item_stack=item_stack || '# later edit' WHERE slot=7"), () -> {
            menuClick(view, 7, ClickType.LEFT, InventoryAction.PICKUP_ALL, false);
            awaitVoidFilterWrite(80, () -> {
                check(voidFilterMatches(sample) && countSimilar(sample) == 0, "row conflict removed or returned the sample");
                runVoidFilterSql(List.of("UPDATE nexus_trash_filter SET item_stack=substr(item_stack, 1, length(item_stack)-12) WHERE slot=7"), () -> {
                    getLogger().info("VOID_FILTER_ROW_CONFLICT_PASS");
                    checkSlowVoidFilterClear(view, sample);
                });
            });
        });
    }

    private void checkSlowVoidFilterClear(InventoryView view, ItemStack sample) {
        withLockedDatabase("Void Filter clear", 24,
            () -> menuClick(view, 7, ClickType.LEFT, InventoryAction.PICKUP_ALL, false),
            () -> check(voidFilterPending() && voidFilterMatches(sample) && countSimilar(sample) == 0,
                "pending clear stopped matching or returned a sample before commit"),
            () -> awaitVoidFilterWrite(80, () -> {
                check(!voidFilterMatches(sample) && countSimilar(sample) == 1 && view.getTopInventory().getItem(7) == null,
                    "committed clear did not return the exact sample once");
                getLogger().info("VOID_FILTER_SLOW_CLEAR_PASS");
                checkVoidFilterGroupChange(view);
            }));
    }

    private void checkVoidFilterGroupChange(InventoryView view) {
        String world = player.getWorld().getName();
        ItemStack sample = voidFilterSample(Material.FLINT, "changed group", 2);
        withLockedDatabase("Void Filter scope change", 24, () -> {
            view.setCursor(sample.clone());
            menuClick(view, 9, ClickType.LEFT, InventoryAction.SWAP_WITH_CURSOR, false);
            later(3, "change group during pending filter write", () ->
                check(nexus.assignWorldToWorldGroup(world, "void-filter-fixture"), "could not change the captured world group"));
        }, () -> check(!voidFilterPending() && sample.equals(view.getCursor()) && !voidFilterMatches(sample),
            "changing groups before commit did not cancel and refund the offer"),
            () -> {
                check(view.getTopInventory().getItem(9) == null && !voidFilterMatches(sample), "stale scope wrote a filter");
                check(nexus.clearWorldFromWorldGroups(world), "could not restore the filter's world group");
                view.setCursor(null);
                getLogger().info("VOID_FILTER_CHANGED_GROUP_PASS");
                checkVoidFilterWriterQueue(view);
            });
    }

    private void checkVoidFilterWriterQueue(InventoryView view) {
        ExecutorService writer = (ExecutorService) networkCall(nexus.getStorageManager(), "databaseWriter", new Class<?>[0]);
        CountDownLatch release = new CountDownLatch(1);
        writer.execute(() -> {
            try {
                check(release.await(5, TimeUnit.SECONDS), "tick blocked behind the storage queue");
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        });
        long started = System.nanoTime();
        ItemStack sample = voidFilterSample(Material.FLINT, "queued menu close", 1);
        view.setCursor(sample.clone());
        menuClick(view, 9, ClickType.LEFT, InventoryAction.SWAP_WITH_CURSOR, false);
        check(voidFilterPending(), "edit did not enter the ordered writer queue");
        player.closeInventory();
        later(12, "closed Void Filter while the writer is backed up", () -> {
            check(System.nanoTime() - started < TimeUnit.SECONDS.toNanos(2), "storage queue blocked the Paper tick");
            check(!voidFilterPending() && countSimilar(sample) == 1 && !voidFilterMatches(sample),
                "closing a queued edit did not return the reserved item exactly once");
            release.countDown();
            runVoidFilterSql(List.of(), () -> {
                check(!voidFilterMatches(sample), "cancelled edit ran after the writer unblocked");
                getLogger().info("VOID_FILTER_WRITER_QUEUE_AND_CLOSED_MENU_PASS");
                killWithProjection(DeathCase.NORMAL);
            });
        });
    }

    private void checkDeferredFilterReturn() {
        var view = player.getOpenInventory();
        var sample = voidFilterSample(Material.FLINT, DEFERRED_FILTER_SAMPLE, 1);
        var writer = (ExecutorService) networkCall(nexus.getStorageManager(), "databaseWriter", new Class<?>[0]);
        AtomicBoolean lostOfferAck = new AtomicBoolean();
        awaitFixtureWriter(writer, () -> dropFilterCommitAcknowledgement(writer, lostOfferAck));
        view.setCursor(sample.clone());
        check(menuClick(view, 9, ClickType.LEFT, InventoryAction.SWAP_WITH_CURSOR, false), "offer escaped the filter");
        awaitVoidFilterWrite(80, () -> {
            check(lostOfferAck.get() && voidFilterMatches(sample) && countSimilar(sample) == 0
                && (view.getCursor() == null || view.getCursor().getType().isAir()),
                "lost offer acknowledgement refunded an already committed sample");

            AtomicBoolean lostClearAck = new AtomicBoolean();
            awaitFixtureWriter(writer, () -> dropFilterCommitAcknowledgement(writer, lostClearAck));
            check(menuClick(view, 9, ClickType.LEFT, InventoryAction.PICKUP_ALL, false), "clear escaped the filter");
            // Reproduce the interval after the writer completes but before the GUI callback runs.
            awaitFixtureWriter(writer, () -> {});
            var inventory = player.getInventory();
            for (int i = 1; i < inventory.getStorageContents().length; i++) {
                inventory.setItem(i, new ItemStack(Material.PAPER, 64));
            }
            awaitVoidFilterWrite(80, () -> {
                check(lostClearAck.get() && !voidFilterMatches(sample) && view.getTopInventory().getItem(9) == null
                    && countSimilar(sample) == 0 && pendingFilterReturnCount() == 1,
                    "clear with a lost acknowledgement did not retain the undelivered sample");
                getLogger().info("VOID_FILTER_LOST_COMMIT_ACK_PASS");
                getLogger().info("VOID_FILTER_DEFERRED_RETURN_PASS");
            });
        });
    }

    private void checkDeferredFilterReturnOnJoin() {
        run("Void Filter return after restart, join " + joins, () -> {
            ItemStack sample = voidFilterSample(Material.FLINT, DEFERRED_FILTER_SAMPLE, 1);
            if (joins == 1) {
                check(player.getInventory().firstEmpty() == -1 && countSimilar(sample) == 0
                    && pendingFilterReturnCount() == 1, "full inventory stranded or duplicated the sample on restart");
                player.getInventory().setItem(35, null);
                getLogger().info("VOID_FILTER_RETURN_ROOM_READY_PASS");
                return;
            }
            check(countSimilar(sample) == 1 && pendingFilterReturnCount() == 0 && !voidFilterMatches(sample),
                "reconnection did not deliver exactly one copy of the saved sample");
            getLogger().info("VOID_FILTER_RETURN_JOIN_" + joins + "_PASS");
        });
    }

    private int pendingFilterReturnCount() {
        return ((List<?>) networkCall(nexus.getStorageManager(), "trashFilterReturns",
            new Class<?>[]{UUID.class}, player.getUniqueId())).size();
    }

    private static void awaitFixtureWriter(ExecutorService writer, Runnable task) {
        try {
            writer.submit(task).get(5, TimeUnit.SECONDS);
        } catch (Exception failure) {
            throw new IllegalStateException("Void Filter writer fixture did not finish", failure);
        }
    }

    private static void dropFilterCommitAcknowledgement(ExecutorService writer, AtomicBoolean acknowledged) {
        try {
            var sessionField = writer.getClass().getDeclaredField("session");
            sessionField.setAccessible(true);
            var session = sessionField.get(writer);
            var connectionField = session.getClass().getDeclaredField("connection");
            connectionField.setAccessible(true);
            var real = (Connection) connectionField.get(session);
            var proxy = (Connection) Proxy.newProxyInstance(Connection.class.getClassLoader(), new Class<?>[]{Connection.class},
                (ignored, method, args) -> {
                    try {
                        Object result = method.invoke(real, args);
                        if (method.getName().equals("commit") && acknowledged.compareAndSet(false, true)) {
                            throw new SQLException("injected lost Void Filter commit acknowledgement");
                        }
                        return result;
                    } catch (InvocationTargetException failure) {
                        throw failure.getCause();
                    }
                });
            connectionField.set(session, proxy);
        } catch (ReflectiveOperationException failure) {
            throw new IllegalStateException("Could not inject a Void Filter commit acknowledgement failure", failure);
        }
    }

    private void runVoidFilterSql(List<String> statements, Runnable complete) {
        ExecutorService writer = (ExecutorService) networkCall(nexus.getStorageManager(), "databaseWriter", new Class<?>[0]);
        writer.execute(() -> {
            try (var connection = openStorageConnection(); var sql = connection.createStatement()) {
                for (String statement : statements) sql.executeUpdate(statement);
                Bukkit.getScheduler().runTask(this, () -> run("Void Filter SQL fixture", complete));
            } catch (Exception failure) {
                getLogger().log(Level.SEVERE, "BLOCK_NEXUS_SMOKE_FAILED Void Filter SQL fixture", failure);
            }
        });
    }

    private void awaitVoidFilterWrite(int ticksLeft, Runnable complete) {
        if (!voidFilterPending()) {
            check(Bukkit.isPrimaryThread(), "Void Filter completion reached the GUI off-thread");
            complete.run();
            return;
        }
        check(ticksLeft > 0, "Void Filter write did not settle");
        later(1, "await Void Filter write", () -> awaitVoidFilterWrite(ticksLeft - 1, complete));
    }

    private boolean voidFilterPending() {
        return Boolean.TRUE.equals(networkCall(nexus.getStorageManager(), "isTrashFilterWritePending",
            new Class<?>[]{UUID.class}, player.getUniqueId()));
    }

    private boolean voidFilterMatches(ItemStack item) {
        return Boolean.TRUE.equals(networkCall(nexus.getStorageManager(), "matchesTrashFilter",
            new Class<?>[]{UUID.class, ItemStack.class}, player.getUniqueId(), item));
    }

    private int countSimilar(ItemStack sample) {
        return Arrays.stream(player.getInventory().getStorageContents()).filter(sample::isSimilar).mapToInt(ItemStack::getAmount).sum();
    }

    private void assertVoidFilterEditDenied(InventoryView view) {
        check(player.getOpenInventory() == view, "policy change unexpectedly closed the menu");
        ItemStack cursor = voidFilterSample("blocked edit", 2);
        view.setCursor(cursor);
        check(menuClick(view, 5, ClickType.LEFT, InventoryAction.SWAP_WITH_CURSOR, false)
            && view.getCursor().equals(cursor) && view.getTopInventory().getItem(5) == null, "denied filter edit saved a sample");
        view.setCursor(null);
    }

    private void runVoidFilterCases(Iterator<FilterCheck> cases, Runnable complete) {
        if (!cases.hasNext()) {
            complete.run();
            return;
        }
        FilterCheck test = cases.next();
        player.getInventory().clear();
        player.getInventory().setItem(17, NexusItem.create());
        test.setup().run();
        pickups.clear();
        ground = arena.getWorld().dropItem(arena, test.stack().clone(), item -> {
            item.setVelocity(new Vector());
            item.setGravity(false);
            item.setPickupDelay(0);
            item.setOwner(player.getUniqueId());
        });
        later(8, "Void Filter " + test.label(), () -> {
            check(pickups.equals(List.of(new Pickup(test.stack().getAmount(), 0, false))), "vanilla pickup did not occur " + pickups);
            check(!ground.isValid() && invCount(test.stack().getType()) == test.expected(),
                "Void Filter pickup produced the wrong inventory count for " + test.label());
            check(afterPickupObservation == null, "the live policy change was never applied");
            runVoidFilterCases(cases, complete);
        });
    }

    private static ItemStack voidFilterSample(String identity, int amount) {
        return voidFilterSample(Material.ROTTEN_FLESH, identity, amount);
    }

    private static ItemStack voidFilterSample(Material type, String identity, int amount) {
        ItemStack stack = new ItemStack(type, amount);
        var meta = stack.getItemMeta();
        meta.setDisplayName("Void Filter smoke sample");
        meta.getPersistentDataContainer().set(IDENTITY, PersistentDataType.STRING, identity);
        stack.setItemMeta(meta);
        return stack;
    }

    private void checkVoidFilterRestart() {
        var storage = nexus.getStorageManager();
        try {
            var matches = storage.getClass().getDeclaredMethod("matchesTrashFilter", UUID.class, ItemStack.class);
            matches.setAccessible(true);
            UUID id = UUID.nameUUIDFromBytes("OfflinePlayer:NexusProbe".getBytes(java.nio.charset.StandardCharsets.UTF_8));
            check(Boolean.TRUE.equals(matches.invoke(storage, id, voidFilterSample("saved", 5)))
                && Boolean.TRUE.equals(matches.invoke(storage, id, voidFilterSample("different", 5)))
                && Boolean.FALSE.equals(matches.invoke(storage, id, new ItemStack(Material.STRING))),
                "filter repair or clear did not survive storage restart");
            getLogger().info("VOID_FILTER_RESTART_PASS");
        } catch (ReflectiveOperationException failure) {
            throw new IllegalStateException("Could not inspect filter state after restart", failure);
        }
    }

    private void pickup(int inventoryAmount, Runnable verify) {
        spawnPickup(inventoryAmount, new ItemStack(BLOCK, 11), 0, player.getUniqueId());
        later(12, "pickup reconciliation", verify);
    }

    private void spawnPickup(int inventoryAmount, ItemStack stack, int delay, UUID owner) {
        if (ground != null) ground.remove();
        pickups.clear();
        legacyPickups.clear();
        var inventory = player.getInventory();
        for (int slot = 0; slot < inventory.getStorageContents().length; slot++) {
            inventory.setItem(slot, new ItemStack(Material.PAPER, 64));
        }
        inventory.setItem(0, NexusItem.create());
        inventory.setItem(1, inventoryAmount == 0 ? null : new ItemStack(BLOCK, inventoryAmount));
        inventory.setItemInOffHand(new ItemStack(Material.PAPER, 64));
        ground = arena.getWorld().dropItem(arena, stack, item -> {
            item.setVelocity(new Vector());
            item.setGravity(false);
            item.setPickupDelay(delay);
            item.setOwner(owner);
        });
    }

    private boolean isProbePickup(EntityPickupItemEvent event) {
        return event.getEntity().equals(player) && event.getItem().equals(ground);
    }

    private void killWithProjection(DeathCase next) {
        deathCase = next;
        externalDrop = null;
        player.getWorld().setGameRule(GameRule.KEEP_INVENTORY, next == DeathCase.KEEP);
        equipProjection();
        if (next == DeathCase.REPLACED) player.getInventory().setItem(0, new ItemStack(Material.DIAMOND));
        if (next == DeathCase.CURSOR) moveProjectionToCursor();
        // Keep the spawned Nexus on the ground until the respawn assertions.
        player.setCanPickupItems(false);
        player.setHealth(0);
    }

    private void equipProjection() {
        var inventory = player.getInventory();
        inventory.clear();
        inventory.setHeldItemSlot(0);
        var book = NexusItem.create();
        var meta = book.getItemMeta();
        meta.getPersistentDataContainer().set(IDENTITY, PersistentDataType.STRING, "original");
        meta.addEnchant(Enchantment.MENDING, 1, true);
        book.setItemMeta(meta);
        inventory.setItem(0, book);
        nexus.enablePlacementMode(player, BLOCK);
        check(isPreview(inventory.getItem(0)), "placement did not equip a projection");
        check(player.getPersistentDataContainer().has(SAVED, PersistentDataType.STRING), "placement did not save custody");
    }

    private void saveInterruptedProjection() {
        var inventory = player.getInventory();
        var contents = inventory.getContents();
        Object bins = networkCall(nexus.getStorageManager(), "networkedBins", new Class<?>[0]);
        Object networking = networkCall(nexus, "getNetworkedBinsGUI", new Class<?>[0]);
        UUID recipient = player.getUniqueId();
        UUID sender = UUID.randomUUID();
        Object bin = networkCall(bins, "bin", new Class<?>[]{UUID.class, Material.class}, recipient, Material.BASALT);
        Class<?>[] inviteTypes = {UUID.class, UUID.class, bin.getClass()};
        inventory.clear();
        try {
            check((boolean) networkCall(bins, "invite", inviteTypes, sender, recipient, bin),
                "a player without a Nexus could not receive an offer");
            reconnectInvite = networkOffers(bins, recipient).getFirst();
            networkCall(networking, "checkPendingInvitations", new Class<?>[0]);
            check(!(boolean) networkCall(bins, "invite", inviteTypes, sender, recipient, bin)
                && networkOffers(bins, recipient).equals(List.of(reconnectInvite)), "repeat changed the connection offer");
        } finally {
            inventory.setContents(contents);
        }
        networkCall(networking, "checkPendingInvitations", new Class<?>[0]);
        networkCall(networking, "checkPendingInvitations", new Class<?>[0]);
        equipProjection();
        var projection = player.getInventory().getItem(0).clone();
        var data = player.getPersistentDataContainer();
        String saved = data.get(SAVED, PersistentDataType.STRING);

        // Persist the original snapshot beside a moved projection that has newer balance lore.
        var previewMeta = projection.getItemMeta();
        previewMeta.setLore(List.of("Blocks stored: 19"));
        projection.setItemMeta(previewMeta);
        nexus.disablePlacementMode(player);
        player.getInventory().setItem(0, new ItemStack(Material.BREAD));
        player.getInventory().setItem(2, projection);
        player.getInventory().setItem(3, projection.clone());
        data.set(SAVED, PersistentDataType.STRING, saved);
        reconnect();
    }

    private void reconnect() {
        later(1, "persist and disconnect", () -> {
            player.saveData();
            player.kickPlayer("BlockNexus smoke reconnect");
        });
    }

    private boolean hasSavedNexus() {
        return player.getPersistentDataContainer().has(SAVED, PersistentDataType.STRING);
    }

    private long countInventoryNexus() {
        return Arrays.stream(player.getInventory().getContents()).filter(NexusItem::isNexusItem).count();
    }

    private void assertInventoryCustody(String label) {
        var contents = player.getInventory().getContents();
        check(countInventoryNexus() == 1, label + " should leave one Nexus in inventory");
        check(Arrays.stream(contents).anyMatch(PaperSmokeProbe::isDeliveredNexus), label + " lost original metadata");
        check(Arrays.stream(contents).noneMatch(PaperSmokeProbe::isPreview), label + " left a projection");
        check(!player.getPersistentDataContainer().has(SAVED, PersistentDataType.STRING), label + " left saved custody");
    }

    private static boolean isMarkedNexus(ItemStack item) {
        return NexusItem.isNexusItem(item) && item.getEnchantmentLevel(Enchantment.MENDING) == 1 && "original".equals(
            item.getItemMeta().getPersistentDataContainer().get(IDENTITY, PersistentDataType.STRING));
    }

    private static boolean isDeliveredNexus(ItemStack item) {
        return isMarkedNexus(item) && !item.getItemMeta().getPersistentDataContainer().has(DEATH_DROP);
    }

    private static boolean isPreview(ItemStack item) {
        return item != null && item.hasItemMeta()
            && item.getItemMeta().getPersistentDataContainer().has(PREVIEW, PersistentDataType.BYTE);
    }

    private void later(long ticks, String phase, Runnable task) {
        Bukkit.getScheduler().runTaskLater(this, () -> run(phase, task), ticks);
    }

    private void run(String phase, Runnable task) {
        try {
            task.run();
        } catch (RuntimeException | AssertionError error) {
            getLogger().log(Level.SEVERE, "BLOCK_NEXUS_SMOKE_FAILED " + phase, error);
        }
    }

    private static void check(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }
}
