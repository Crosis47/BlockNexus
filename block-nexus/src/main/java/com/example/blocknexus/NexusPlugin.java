package com.example.blocknexus;

import org.bukkit.Bukkit;
import org.bukkit.GameMode;
import org.bukkit.Material;
import org.bukkit.NamespacedKey;
import org.bukkit.Tag;
import org.bukkit.World;
import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.configuration.InvalidConfigurationException;
import org.bukkit.configuration.file.FileConfiguration;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.entity.Player;
import org.bukkit.event.HandlerList;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.Recipe;
import org.bukkit.inventory.RecipeChoice;
import org.bukkit.inventory.ShapedRecipe;
import org.bukkit.plugin.java.JavaPlugin;
import org.yaml.snakeyaml.LoaderOptions;
import org.yaml.snakeyaml.Yaml;
import org.yaml.snakeyaml.constructor.SafeConstructor;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.lang.reflect.Array;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashSet;
import java.util.LinkedHashMap;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

public class NexusPlugin extends JavaPlugin {
    static final NamespacedKey BASE_CRAFT_RECIPE_KEY = nexusKey("nexus_craft");
    static final NamespacedKey UPGRADE_CRAFT_RECIPE_KEY = nexusKey("nexus_upgrade_diamond_block");
    static final String CRAFT_UPGRADE_SETTINGS = "nexus.upgrades.diamond-block-craft";
    private static final String VOID_FILTER_ENABLED = "nexus.void-filter.enabled";
    private static final String BASE_CRAFT_SETTINGS = "nexus.crafting-recipe";
    private static final String WORLD_GROUPS_FILE = "world-groups.yml";
    private static final String WORLD_GROUPS_KEY = "world-groups";
    private static final String DEFAULT_WORLD_GROUP_KEY = "default-world-group";
    private static final List<String> WORLD_GROUP_FEATURES = Arrays.asList(
        "use",
        "place",
        "autodeposit",
        "void-filter",
        "cull",
        "leaderboard",
        "upgrade",
        "upgrade-diamond"
    );

    private static NexusPlugin instance;
    private StorageDatabase storageDatabase;
    private StorageManager storageManager;
    private TransferOutbox transferOutbox;
    private NexusTrackingManager nexusTrackingManager;
    private NexusModeManager nexusModeManager;
    private JavaNexusPack javaNexusPack;
    private NexusGUI nexusGUI;
    private NexusEnderChest nexusEnderChest;
    private BedrockMenuTransitions bedrockMenuTransitions;
    private NetworkedBinsGUI networkedBinsGUI;
    private final java.util.Set<UUID> pendingNetworkDisplays = new java.util.HashSet<>();
    private NexusPickupListener nexusPickupListener;
    private NexusItemNormalizeListener nexusItemNormalizeListener;
    // Removed: private NexusGhostItemListener nexusGhostItemListener;
    private NexusUpgradeListener nexusUpgradeListener;
    private NexusPlacementListener nexusPlacementListener;

    private final Map<UUID, Integer> placementActionBarTaskId = new ConcurrentHashMap<>();

    private final Map<UUID, Integer> lastStorageActionBarUpdateTick = new ConcurrentHashMap<>();
    private volatile ConfigurationCandidate activeConfiguration;
    private LinkedWorlds linkedWorlds;

    private record Settings(YamlConfiguration yaml, NexusTrackingManager.TrackingMode mode,
                            Set<Material> blacklist, Map<Integer, Material> serverNodes, Map<Integer, Material> personalNodes) {}

    private record WorldGroup(List<String> worlds, Map<String, Boolean> permissions) {}

    private record WorldPolicy(YamlConfiguration yaml, String defaultGroup, Map<String, WorldGroup> groups,
                               Map<String, String> groupIds, Map<String, String> membership) {
        String resolve(String id) {
            return isValidWorldGroupId(id) ? groupIds.get(id.toLowerCase(Locale.ROOT)) : null;
        }
    }

    private record ConfigurationCandidate(Settings settings, WorldPolicy policy, ShapedRecipe base, ShapedRecipe upgrade) {
        ConfigurationCandidate withPolicy(WorldPolicy replacement) {
            return new ConfigurationCandidate(settings, replacement, base, upgrade);
        }
    }

    public ItemStack getPlacementNexusSnapshot(UUID playerId) {
        ItemStack book = placementBook(playerId);
        return book == null ? null : book.clone();
    }

    private ItemStack placementBook(UUID playerId) {
        return nexusPlacementListener == null ? null : nexusPlacementListener.equippedBook(playerId);
    }

    public void refreshPlacementNexusSnapshotAppearance(UUID playerId, boolean archiveMode) {
        ItemStack book = placementBook(playerId);
        if (book != null) NexusItem.applyDisplayMode(book, archiveMode);
    }



    @Override
    public void onEnable() {
        instance = this;
        linkedWorlds = new LinkedWorlds(getServer());
        NexusItem.init(this);
        try {
            activateConfiguration(loadConfigurationCandidate(true), false);
        } catch (IOException | InvalidConfigurationException | RuntimeException failure) {
            getLogger().severe("Could not enable Block Nexus with its configuration: " + failure.getMessage());
            getServer().getPluginManager().disablePlugin(this);
            return;
        }

        UUID enderChestReset;
        try {
            this.storageDatabase = new StorageDatabase(this);
            this.transferOutbox = new TransferOutbox(TransferOutbox.directory(getDataFolder().toPath()));
            transferOutbox.acquire();
            enderChestReset = StorageMigration.prepare(this, storageDatabase, transferOutbox);
            this.storageManager = new StorageManager(this, storageDatabase, transferOutbox);
            this.nexusTrackingManager = new NexusTrackingManager(this, storageDatabase, storageManager.databaseWriter());
        } catch (Throwable t) {
            getLogger().severe("Failed to initialize storage; disabling Block Nexus.");
            getLogger().severe("Reason: " + (t.getMessage() == null ? t.getClass().getSimpleName() : t.getMessage()));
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
        BedrockNexusAppearance.install(this);
        // Removed: this.nexusGhostItem = new NexusGhostItem(this);

        // Create and register GUI listener
        getServer().getPluginManager().registerEvents(linkedWorlds, this);
        this.nexusEnderChest = new NexusEnderChest(getLogger(), enderChestReset);
        getServer().getPluginManager().registerEvents(this.nexusEnderChest, this);
        this.bedrockMenuTransitions = new BedrockMenuTransitions(this);
        getServer().getPluginManager().registerEvents(this.bedrockMenuTransitions, this);
        this.nexusGUI = new NexusGUI(this);
        getServer().getPluginManager().registerEvents(this.nexusGUI, this);
        this.networkedBinsGUI = new NetworkedBinsGUI(this);
        getServer().getPluginManager().registerEvents(this.networkedBinsGUI, this);
        this.nexusPickupListener = new NexusPickupListener(this);
        getServer().getPluginManager().registerEvents(this.nexusPickupListener, this);

        this.nexusItemNormalizeListener = new NexusItemNormalizeListener(this);
        getServer().getPluginManager().registerEvents(this.nexusItemNormalizeListener, this);

        // Removed: ghost item listener registration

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

    private ShapedRecipe loadCraftingRecipe(Settings settings, String path, NamespacedKey key, boolean upgrade) {
        try {
            ConfigurationSection config = requireType(settings.yaml(), path, ConfigurationSection.class);
            List<?> rows = requireType(config, "shape", List.class);
            if (rows.isEmpty() || rows.size() > 3 || !rows.stream().allMatch(String.class::isInstance)) {
                throw new IllegalArgumentException("shape must contain one to three quoted rows");
            }
            String[] shape = rows.toArray(String[]::new);
            int width = shape[0].length();
            if (width < 1 || width > 3 || rows.stream().anyMatch(row -> ((String) row).length() != width)) {
                throw new IllegalArgumentException("shape rows must have the same width of one to three characters");
            }
            ItemStack result = NexusItem.create();
            NexusItem.setSlots(result, NexusCapacity.from(settings.yaml()).base());
            ShapedRecipe recipe = new ShapedRecipe(key, result).shape(shape);
            Set<Character> symbols = recipe.getChoiceMap().keySet();
            if (symbols.isEmpty()) {
                throw new IllegalArgumentException("shape must contain at least one ingredient");
            }

            ConfigurationSection ingredients = requireType(config, "ingredients", ConfigurationSection.class);
            Map<Character, RecipeChoice.MaterialChoice> choices = new LinkedHashMap<>();
            long nexusSlots = 0;
            for (String name : ingredients.getKeys(false)) {
                if (name.length() != 1 || name.charAt(0) == ' ') {
                    throw new IllegalArgumentException("ingredients." + name + " must name a single non-space symbol");
                }
                char symbol = name.charAt(0);
                String ingredient = requireType(ingredients, name, String.class).trim();
                RecipeChoice.MaterialChoice choice;
                if (upgrade && "NEXUS".equalsIgnoreCase(ingredient)) {
                    for (String row : shape) {
                        nexusSlots += row.chars().filter(cell -> cell == symbol).count();
                    }
                    choice = new RecipeChoice.MaterialChoice(NexusItem.MATERIAL, NexusItem.LEGACY_MATERIAL);
                } else {
                    choice = loadCraftingIngredient(symbol, ingredient);
                    if (upgrade && choice.getChoices().stream().anyMatch(NexusItem::isNormalCarrier)) {
                        throw new IllegalArgumentException("Use NEXUS for the Nexus slot instead of " + ingredient);
                    }
                }
                choices.put(symbol, choice);
            }

            for (char symbol : symbols) {
                RecipeChoice.MaterialChoice choice = choices.get(symbol);
                if (choice == null) throw new IllegalArgumentException("Missing ingredients." + symbol);
                recipe.setIngredient(symbol, choice);
            }
            if (upgrade && nexusSlots != 1) {
                throw new IllegalArgumentException("shape must contain exactly one NEXUS ingredient");
            }
            return recipe;
        } catch (IllegalArgumentException failure) {
            throw new IllegalArgumentException("config.yml " + path + ": " + failure.getMessage(), failure);
        }
    }

    private RecipeChoice.MaterialChoice loadCraftingIngredient(char symbol, String ingredient) {
        if (ingredient.startsWith("#")) {
            NamespacedKey key = NamespacedKey.fromString(ingredient.substring(1));
            Tag<Material> tag = key == null ? null : Bukkit.getTag(Tag.REGISTRY_ITEMS, key, Material.class);
            if (tag == null || tag.getValues().isEmpty()) {
                throw new IllegalArgumentException("Unknown or empty item tag for " + symbol + ": " + ingredient);
            }
            return new RecipeChoice.MaterialChoice(tag);
        }

        Material material = matchMaterialId(ingredient);
        if (material == null || material.isLegacy() || !material.isItem() || material.isAir()) {
            throw new IllegalArgumentException("Expected a valid item for " + symbol + ", got '" + ingredient + "'");
        }
        return new RecipeChoice.MaterialChoice(material);
    }

    @Override
    public FileConfiguration getConfig() {
        ConfigurationCandidate active = activeConfiguration;
        return active == null ? super.getConfig() : active.settings().yaml();
    }

    NexusTrackingManager.TrackingMode configuredTrackingMode() {
        return activeConfiguration.settings().mode();
    }

    public synchronized boolean reloadAll() {
        try {
            ConfigurationCandidate candidate = loadConfigurationCandidate(false);
            boolean storageChanged = !storageDatabase.matchesConfiguration(candidate.settings().yaml());
            activateConfiguration(candidate, true);
            syncOnlineNexusCapacity(null);
            if (storageChanged) {
                getLogger().warning("Database settings changed. Restart the server to apply them.");
            }
            return true;
        } catch (IOException | InvalidConfigurationException | RuntimeException failure) {
            getLogger().severe("Reload failed: " + failure.getMessage());
            for (Throwable rollbackFailure : failure.getSuppressed()) {
                getLogger().log(java.util.logging.Level.SEVERE, "Recipe rollback failed", rollbackFailure);
            }
            return false;
        }
    }

    private void activateConfiguration(ConfigurationCandidate candidate, boolean reload) {
        ConfigurationCandidate previous = activeConfiguration;
        Recipe previousBase = Bukkit.getRecipe(BASE_CRAFT_RECIPE_KEY);
        Recipe previousUpgrade = Bukkit.getRecipe(UPGRADE_CRAFT_RECIPE_KEY);
        try {
            replaceRecipe(BASE_CRAFT_RECIPE_KEY, BASE_CRAFT_SETTINGS, candidate.base());
            replaceRecipe(UPGRADE_CRAFT_RECIPE_KEY, CRAFT_UPGRADE_SETTINGS + ".recipe", candidate.upgrade());
            activeConfiguration = candidate;
            if (reload && !reloadGui()) throw new IllegalStateException("Could not reload the Nexus GUI");
        } catch (RuntimeException failure) {
            activeConfiguration = previous;
            restoreRecipe(BASE_CRAFT_RECIPE_KEY, previousBase, failure);
            restoreRecipe(UPGRADE_CRAFT_RECIPE_KEY, previousUpgrade, failure);
            throw failure;
        }
    }

    private static void replaceRecipe(NamespacedKey key, String path, Recipe recipe) {
        Bukkit.removeRecipe(key);
        if (recipe != null && !Bukkit.addRecipe(recipe)) {
            throw new IllegalStateException("The server rejected " + path);
        }
    }

    private static void restoreRecipe(NamespacedKey key, Recipe recipe, RuntimeException failure) {
        try {
            replaceRecipe(key, key.toString(), recipe);
        } catch (RuntimeException rollbackFailure) {
            failure.addSuppressed(rollbackFailure);
        }
    }

    private ConfigurationCandidate loadConfigurationCandidate(boolean startup) throws IOException, InvalidConfigurationException {
        Path configFile = getDataFolder().toPath().resolve("config.yml");
        Path policyFile = getDataFolder().toPath().resolve(WORLD_GROUPS_FILE);
        boolean createConfig = startup && Files.notExists(configFile);
        boolean createPolicy = createConfig && Files.notExists(policyFile);
        YamlConfiguration defaults = loadYaml(readBundledConfig("config.yml"), "bundled config.yml");
        YamlConfiguration yaml = createConfig ? defaults : loadSettingsYaml(Files.readString(configFile), defaults);
        boolean changed;
        Settings settings;
        try {
            changed = NexusTrackingManager.migrateTrackingMode(yaml);
            changed = mergeMissingConfigSection(yaml, defaults) || changed;
            if (yaml.contains("metrics.bstats")) {
                yaml.set("metrics.bstats", null);
                ConfigurationSection metrics = yaml.getConfigurationSection("metrics");
                if (metrics != null && metrics.getKeys(false).isEmpty()) yaml.set("metrics", null);
                changed = true;
            }
            settings = parseSettings(yaml);
        } catch (IllegalArgumentException failure) {
            throw new IllegalArgumentException("config.yml " + failure.getMessage(), failure);
        }

        WorldPolicy policy = parseWorldPolicy(createPolicy ? readBundledConfig(WORLD_GROUPS_FILE) : Files.readString(policyFile));
        ShapedRecipe base = loadCraftingRecipe(settings, BASE_CRAFT_SETTINGS, BASE_CRAFT_RECIPE_KEY, false);
        ShapedRecipe upgrade = loadCraftingRecipe(settings, CRAFT_UPGRADE_SETTINGS + ".recipe", UPGRADE_CRAFT_RECIPE_KEY, true);
        if (!yaml.getBoolean(CRAFT_UPGRADE_SETTINGS + ".enabled")) upgrade = null;

        if (createConfig || createPolicy) Files.createDirectories(getDataFolder().toPath());
        if (createPolicy) writeConfigAtomically(policy.yaml(), policyFile);
        if (changed && !createConfig) {
            File backup = configBackupFile(configFile.toFile());
            Files.copy(configFile, backup.toPath(), StandardCopyOption.COPY_ATTRIBUTES);
            writeConfigAtomically(yaml, configFile);
            getLogger().info("Updated config.yml. Backup: " + backup.getName());
        } else if (createConfig) {
            writeConfigAtomically(yaml, configFile);
        }
        return new ConfigurationCandidate(settings, policy, base, upgrade);
    }

    private String readBundledConfig(String name) throws IOException {
        try (InputStream input = getResource(name)) {
            if (input == null) throw new IOException("Missing bundled " + name);
            return new String(input.readAllBytes(), StandardCharsets.UTF_8);
        }
    }

    private static YamlConfiguration loadYaml(String content, String name) throws InvalidConfigurationException {
        YamlConfiguration yaml = new YamlConfiguration();
        yaml.options().parseComments(true);
        try {
            yaml.loadFromString(content);
            return yaml;
        } catch (InvalidConfigurationException failure) {
            throw new InvalidConfigurationException(name + ": " + failure.getMessage(), failure);
        }
    }

    private static YamlConfiguration loadSettingsYaml(String content, YamlConfiguration defaults)
        throws InvalidConfigurationException {
        try {
            if (readYaml(content) instanceof Map<?, ?> values) rejectNullSettings(values, defaults);
            return loadYaml(content, "config.yml");
        } catch (RuntimeException failure) {
            throw new InvalidConfigurationException("config.yml: " + failure.getMessage(), failure);
        }
    }

    private static void rejectNullSettings(Map<?, ?> values, ConfigurationSection defaults) {
        for (String key : defaults.getKeys(false)) {
            if (!values.containsKey(key)) continue;
            Object value = values.get(key);
            String path = defaults.getCurrentPath();
            String fullKey = path.isEmpty() ? key : path + "." + key;
            // A null mode was an empty legacy selector, so the legacy flag still decides it.
            if (value == null && !"tracking.mode".equals(fullKey)) {
                throw new IllegalArgumentException(fullKey + " cannot be null");
            }
            if (value instanceof Map<?, ?> children && defaults.get(key) instanceof ConfigurationSection section) {
                rejectNullSettings(children, section);
            }
        }
    }

    static void writeConfig(YamlConfiguration config, Path file) throws IOException {
        writeConfig(config, file, false);
    }

    private static void writeConfigAtomically(YamlConfiguration config, Path file) throws IOException {
        writeConfig(config, file, true);
    }

    private static void writeConfig(YamlConfiguration config, Path file, boolean atomicRequired) throws IOException {
        Path temporary = Files.createTempFile(file.getParent(), file.getFileName().toString(), ".tmp");
        try {
            Files.writeString(temporary, config.saveToString(), StandardCharsets.UTF_8);
            try {
                Files.move(temporary, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            } catch (AtomicMoveNotSupportedException failure) {
                if (atomicRequired) throw failure;
                Files.move(temporary, file, StandardCopyOption.REPLACE_EXISTING);
            }
        } finally {
            Files.deleteIfExists(temporary);
        }
    }

    private static <T> T requireType(ConfigurationSection config, String key, Class<T> type) {
        Object value = config.get(key);
        if (!type.isInstance(value)) {
            String path = config.getCurrentPath();
            throw new IllegalArgumentException((path.isEmpty() ? key : path + "." + key) + " must be a " + type.getSimpleName());
        }
        return type.cast(value);
    }

    static boolean mergeMissingConfigSection(ConfigurationSection existing, ConfigurationSection defaults) {
        boolean changed = false;
        for (String key : defaults.getKeys(false)) {
            Object value = defaults.get(key);
            boolean present = existing.contains(key);
            if (value instanceof ConfigurationSection defaultSection) {
                if (!present) {
                    existing.createSection(key);
                    changed = true;
                }
                ConfigurationSection existingSection = requireType(existing, key, ConfigurationSection.class);
                String path = defaultSection.getCurrentPath();
                // A custom recipe supplies its own shape and symbols as a unit.
                if (!present || (!path.equals(BASE_CRAFT_SETTINGS) && !path.equals(CRAFT_UPGRADE_SETTINGS + ".recipe"))) {
                    changed = mergeMissingConfigSection(existingSection, defaultSection) || changed;
                }
            } else if (!present) {
                existing.set(key, value);
                existing.setComments(key, defaults.getComments(key));
                existing.setInlineComments(key, defaults.getInlineComments(key));
                changed = true;
            } else {
                Class<?> type = value instanceof List<?> ? List.class : value.getClass();
                requireType(existing, key, type);
            }
        }
        return changed;
    }

    private static Settings parseSettings(YamlConfiguration yaml) {
        String storageType = yaml.getString("storage.type").strip().toLowerCase(Locale.ROOT);
        if (!StorageDatabase.supportsType(storageType)) {
            throw new IllegalArgumentException("storage.type must be sqlite, mysql or mariadb");
        }

        requireType(yaml, VOID_FILTER_ENABLED, Boolean.class);
        Set<Material> blacklist = Set.copyOf(parseMaterials(yaml, "compatibility.storage-blacklist"));
        List<Material> configured = parseMaterials(yaml, "tracking.server-bins.materials");
        Map<Integer, Material> nodes = new LinkedHashMap<>();
        Set<Material> seen = new LinkedHashSet<>();
        Map<Integer, Material> personalNodes = new LinkedHashMap<>();
        for (int slot = 0; slot < configured.size(); slot++) {
            Material material = configured.get(slot);
            if (!isNexusStorableMaterial(material, Set.of())) {
                throw new IllegalArgumentException("tracking.server-bins.materials[" + slot + "] is not a storable block: " + material);
            }
            if (blacklist.contains(material)) continue;
            // Duplicate aliases keep their original slot gap for existing fixed layouts.
            if (!seen.add(material)) continue;
            nodes.put(slot, material);
            if (slot < NexusTrackingManager.PERSONAL_NODE_LIMIT) personalNodes.put(slot, material);
        }
        return new Settings(yaml, NexusTrackingManager.parseTrackingMode(yaml), blacklist,
            Collections.unmodifiableMap(nodes), Collections.unmodifiableMap(personalNodes));
    }

    private static List<Material> parseMaterials(YamlConfiguration yaml, String path) {
        List<?> entries = requireType(yaml, path, List.class);
        List<Material> materials = new ArrayList<>();
        for (int slot = 0; slot < entries.size(); slot++) {
            Object entry = entries.get(slot);
            Material material = entry instanceof String id ? matchMaterialId(id) : null;
            if (material == null || material.isLegacy() || !material.isItem() || material.isAir()) {
                throw new IllegalArgumentException(path + "[" + slot + "] must be a valid item material");
            }
            materials.add(material);
        }
        return materials;
    }

    private static Material matchMaterialId(String id) {
        String normalized = id.strip().toLowerCase(Locale.ROOT);
        return normalized.matches("(minecraft:)?[a-z0-9_]+") ? Material.matchMaterial(normalized) : null;
    }

    static boolean isValidWorldGroupId(String id) {
        return id != null && id.matches("[A-Za-z0-9_-]{1,512}");
    }

    private static Object readYaml(String content) {
        LoaderOptions options = new LoaderOptions();
        options.setAllowDuplicateKeys(false);
        return new Yaml(new SafeConstructor(options)).load(content);
    }

    private static WorldPolicy parseWorldPolicy(String content) throws InvalidConfigurationException {
        try {
            Map<?, ?> root = policyMap(readYaml(content), WORLD_GROUPS_FILE);
            Map<?, ?> allGroups = policyMap(root.get(WORLD_GROUPS_KEY), WORLD_GROUPS_KEY);
            Map<String, WorldGroup> groups = new LinkedHashMap<>();
            Map<String, String> ids = new LinkedHashMap<>();
            Map<String, String> membership = new LinkedHashMap<>();
            for (var entry : allGroups.entrySet()) {
                if (!(entry.getKey() instanceof String id) || !isValidWorldGroupId(id)) {
                    throw new IllegalArgumentException("Invalid world group ID '" + entry.getKey() + "'");
                }
                String path = WORLD_GROUPS_KEY + "." + id;
                if (ids.putIfAbsent(id.toLowerCase(Locale.ROOT), id) != null) {
                    throw new IllegalArgumentException(path + " conflicts with another group ID (case-insensitive)");
                }
                Map<?, ?> group = policyMap(entry.getValue(), path);
                Object worlds = group.containsKey("worlds") ? group.get("worlds") : List.of();
                if (!(worlds instanceof List<?> members)) {
                    throw new IllegalArgumentException(path + ".worlds must be a list");
                }
                List<String> names = new ArrayList<>();
                for (Object member : members) {
                    if (!(member instanceof String name) || name.isBlank()) {
                        throw new IllegalArgumentException(path + ".worlds must contain non-empty world names");
                    }
                    String trimmed = name.trim();
                    String previous = membership.putIfAbsent(trimmed.toLowerCase(Locale.ROOT), id);
                    if (previous != null) {
                        throw new IllegalArgumentException(path + ".worlds repeats '" + trimmed + "' from " + previous);
                    }
                    names.add(trimmed);
                }
                Map<?, ?> allow = group.containsKey("allow") ? policyMap(group.get("allow"), path + ".allow") : Map.of();
                Map<String, Boolean> features = parseWorldGroupPermissions(allow, path + ".allow");
                groups.put(id, new WorldGroup(List.copyOf(names), features));
            }

            Object defaultId = root.get(DEFAULT_WORLD_GROUP_KEY);
            String defaultGroup = defaultId instanceof String id && isValidWorldGroupId(id)
                ? ids.get(id.toLowerCase(Locale.ROOT)) : null;
            if (defaultGroup == null) {
                throw new IllegalArgumentException(DEFAULT_WORLD_GROUP_KEY + " must name an existing world group");
            }
            YamlConfiguration yaml = new YamlConfiguration();
            yaml.options().pathSeparator('/');
            yaml.options().parseComments(true);
            yaml.loadFromString(content);
            return new WorldPolicy(yaml, defaultGroup, Collections.unmodifiableMap(groups), Map.copyOf(ids),
                Collections.unmodifiableMap(membership));
        } catch (RuntimeException | InvalidConfigurationException failure) {
            throw new InvalidConfigurationException(WORLD_GROUPS_FILE + ": " + failure.getMessage(), failure);
        }
    }

    private static Map<?, ?> policyMap(Object value, String path) {
        if (value instanceof Map<?, ?> map) return map;
        throw new IllegalArgumentException(path + " must be a section");
    }

    private static Map<String, Boolean> parseWorldGroupPermissions(Map<?, ?> allow, String path) {
        Map<String, Boolean> features = new LinkedHashMap<>();
        for (var entry : allow.entrySet()) {
            Object key = entry.getKey();
            String featurePath = path + "." + key;
            if ("upgrade".equals(key) && entry.getValue() instanceof Map<?, ?> legacy) {
                if (!legacy.keySet().equals(Set.of("diamond"))) {
                    throw new IllegalArgumentException(featurePath + " must be a boolean or the legacy diamond section");
                }
                features.putIfAbsent("upgrade-diamond", policyBoolean(legacy.get("diamond"), featurePath + ".diamond"));
            } else {
                if (!WORLD_GROUP_FEATURES.contains(key) && !"placement".equals(key) && !"upgrade.diamond".equals(key)) {
                    throw new IllegalArgumentException("Unknown feature " + featurePath);
                }
                boolean allowed = policyBoolean(entry.getValue(), featurePath);
                if ("placement".equals(key)) features.putIfAbsent("place", allowed);
                else if ("upgrade.diamond".equals(key)) features.putIfAbsent("upgrade-diamond", allowed);
                else features.put((String) key, allowed);
            }
        }
        Map<String, Boolean> ordered = new LinkedHashMap<>();
        for (String feature : WORLD_GROUP_FEATURES) ordered.put(feature, features.getOrDefault(feature, true));
        return Collections.unmodifiableMap(ordered);
    }

    private static boolean policyBoolean(Object value, String path) {
        if (value instanceof Boolean allowed) return allowed;
        throw new IllegalArgumentException(path + " must be a boolean");
    }

    private WorldPolicy worldPolicy() {
        return activeConfiguration.policy();
    }

    private synchronized boolean editWorldPolicy(java.util.function.BiFunction<WorldPolicy, YamlConfiguration, Boolean> edit) {
        ConfigurationCandidate active = activeConfiguration;
        try {
            YamlConfiguration yaml = new YamlConfiguration();
            yaml.options().pathSeparator('/');
            yaml.options().parseComments(true);
            yaml.loadFromString(active.policy().yaml().saveToString());
            if (!edit.apply(active.policy(), yaml)) return false;
            WorldPolicy candidate = parseWorldPolicy(yaml.saveToString());
            writeConfigAtomically(candidate.yaml(), getDataFolder().toPath().resolve(WORLD_GROUPS_FILE));
            activeConfiguration = active.withPolicy(candidate);
            syncOnlineNexusCapacity(active.policy());
            return true;
        } catch (IOException | InvalidConfigurationException | RuntimeException failure) {
            getLogger().warning("Could not save " + WORLD_GROUPS_FILE + ": " + failure.getMessage());
            return false;
        }
    }

    public List<String> getConfiguredWorldGroupNames() {
        WorldPolicy policy = worldPolicy();
        List<String> groups = new ArrayList<>(policy.groups().keySet());
        groups.sort(String.CASE_INSENSITIVE_ORDER);
        groups.remove(policy.defaultGroup());
        groups.addFirst(policy.defaultGroup());
        return groups;
    }

    public List<String> getWorldsForWorldGroup(String worldGroup) {
        WorldPolicy policy = worldPolicy();
        WorldGroup group = policy.groups().get(policy.resolve(worldGroup));
        return group == null ? List.of() : group.worlds();
    }

    public Map<String, Boolean> getWorldGroupPermissions(String worldGroup) {
        WorldPolicy policy = worldPolicy();
        WorldGroup group = policy.groups().get(policy.resolve(worldGroup));
        return group == null ? Map.of() : group.permissions();
    }

    public boolean hasWorldGroup(String worldGroup) {
        return resolveAdminWorldGroup(worldGroup) != null;
    }

    public boolean createWorldGroup(String worldGroup) {
        if (!isValidWorldGroupId(worldGroup)) return false;
        return editWorldPolicy((policy, yaml) -> {
            if (policy.resolve(worldGroup) != null) return false;
            ConfigurationSection group = yaml.getConfigurationSection(WORLD_GROUPS_KEY).createSection(worldGroup);
            group.set("worlds", List.of());
            group.createSection("allow");
            return true;
        });
    }

    public boolean deleteWorldGroup(String worldGroup) {
        return editWorldPolicy((policy, yaml) -> {
            String id = policy.resolve(worldGroup);
            if (id == null || id.equals(policy.defaultGroup())) return false;
            yaml.getConfigurationSection(WORLD_GROUPS_KEY).set(id, null);
            return true;
        });
    }

    public boolean setDefaultWorldGroupName(String worldGroup) {
        return editWorldPolicy((policy, yaml) -> {
            String id = policy.resolve(worldGroup);
            if (id == null) return false;
            yaml.set(DEFAULT_WORLD_GROUP_KEY, id);
            return true;
        });
    }

    public boolean assignWorldToWorldGroup(String worldName, String worldGroup) {
        if (worldName == null || worldName.isBlank()) return false;
        return editWorldPolicy((policy, yaml) -> {
            String id = policy.resolve(worldGroup);
            if (id == null) return false;
            String name = worldName.trim();
            String current = policy.membership().get(name.toLowerCase(Locale.ROOT));
            if (id.equals(current)) return true;
            ConfigurationSection groups = yaml.getConfigurationSection(WORLD_GROUPS_KEY);
            if (current != null) removeWorld(groups, current, name);
            ConfigurationSection group = groups.getConfigurationSection(id);
            List<String> worlds = new ArrayList<>(policy.groups().get(id).worlds());
            worlds.add(name);
            group.set("worlds", worlds);
            return true;
        });
    }

    public boolean clearWorldFromWorldGroups(String worldName) {
        if (worldName == null || worldName.isBlank()) return false;
        if (!worldPolicy().membership().containsKey(worldName.trim().toLowerCase(Locale.ROOT))) return true;
        return editWorldPolicy((policy, yaml) -> {
            String id = policy.membership().get(worldName.trim().toLowerCase(Locale.ROOT));
            if (id != null) removeWorld(yaml.getConfigurationSection(WORLD_GROUPS_KEY), id, worldName.trim());
            return true;
        });
    }

    private static void removeWorld(ConfigurationSection groups, String id, String name) {
        ConfigurationSection group = groups.getConfigurationSection(id);
        List<String> worlds = group.getStringList("worlds");
        worlds.removeIf(member -> member.trim().equalsIgnoreCase(name));
        group.set("worlds", worlds);
    }

    public boolean setWorldGroupFeature(String worldGroup, String feature, boolean allowed) {
        String safeFeature = normalizeWorldGroupFeature(feature);
        if (!WORLD_GROUP_FEATURES.contains(safeFeature)) return false;
        return editWorldPolicy((policy, yaml) -> {
            String id = policy.resolve(worldGroup);
            if (id == null) return false;
            ConfigurationSection group = yaml.getConfigurationSection(WORLD_GROUPS_KEY).getConfigurationSection(id);
            ConfigurationSection allow = group.getConfigurationSection("allow");
            if (allow == null) allow = group.createSection("allow");
            if ("upgrade".equals(safeFeature)) {
                ConfigurationSection legacy = allow.getConfigurationSection("upgrade");
                if (legacy != null && !allow.contains("upgrade-diamond") && !allow.contains("upgrade.diamond")) {
                    allow.set("upgrade-diamond", legacy.getBoolean("diamond"));
                }
            }
            allow.set(safeFeature, allowed);
            if ("place".equals(safeFeature)) allow.set("placement", null);
            return true;
        });
    }

    public boolean isKnownWorldGroupFeature(String feature) {
        return WORLD_GROUP_FEATURES.contains(normalizeWorldGroupFeature(feature));
    }

    public List<String> getKnownWorldGroupFeatures() {
        return WORLD_GROUP_FEATURES;
    }

    private File configBackupFile(File configFile) {
        String stamp = LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss"));
        File parent = configFile.getParentFile();
        File backup = new File(parent, configFile.getName() + ".bak-" + stamp);
        int counter = 2;
        while (backup.exists()) {
            backup = new File(parent, configFile.getName() + ".bak-" + stamp + "-" + counter);
            counter++;
        }
        return backup;
    }

    @Override
    public void onDisable() {
        try {
            if (nexusUpgradeListener != null) nexusUpgradeListener.finishPendingUpgrades();
            if (javaNexusPack != null) javaNexusPack.close();
            if (nexusPlacementListener != null) {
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
            for (int taskId : placementActionBarTaskId.values()) {
                getServer().getScheduler().cancelTask(taskId);
            }
            placementActionBarTaskId.clear();
        } finally {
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

    private void ensurePlacementActionBarLoop(org.bukkit.entity.Player player) {
        if (player == null) return;
        java.util.UUID playerId;
        try {
            playerId = player.getUniqueId();
        } catch (Throwable t) {
            return;
        }
        if (playerId == null) return;

        try {
            if (!nexusModeManager.isPlacementModeEnabled(playerId)) return;
        } catch (Throwable ignored) {
            return;
        }

        // Only keep the action bar persistent while the nexus is actually held.
        if (!isHoldingNexus(player)) return;

        // Already running?
        Integer existing = placementActionBarTaskId.get(playerId);
        if (existing != null) return;

        // Refresh every second; action bars fade if not resent.
        int taskId = getServer().getScheduler().runTaskTimer(this, () -> {
            try {
                if (!player.isOnline()) {
                    stopPlacementActionBarLoop(playerId);
                    return;
                }
                if (!nexusModeManager.isPlacementModeEnabled(playerId)) {
                    stopPlacementActionBarLoop(playerId);
                    return;
                }
                if (!isHoldingNexus(player)) {
                    stopPlacementActionBarLoop(playerId);
                    return;
                }
                updatePlacementActionBar(player);
            } catch (Throwable t) {
                stopPlacementActionBarLoop(playerId);
            }
        }, 0L, 20L).getTaskId();

        placementActionBarTaskId.put(playerId, taskId);
    }

    private void stopPlacementActionBarLoop(java.util.UUID playerId) {
        if (playerId == null) return;
        Integer taskId = placementActionBarTaskId.remove(playerId);
        if (taskId == null) return;
        try {
            getServer().getScheduler().cancelTask(taskId);
        } catch (Throwable ignored) {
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

    public void showPlacementActionBar(org.bukkit.entity.Player player) {
        // Keep it persistent only while in placement mode and holding the nexus.
        ensurePlacementActionBarLoop(player);
        updatePlacementActionBar(player);
    }

    public void onStorageAmountChanged(UUID playerId, String materialName, int delta) {
        onStorageAmountChanged(playerId, null, materialName, delta);
    }

    void onStorageAmountChanged(UUID playerId, String worldGroup, String materialName, int delta) {
        if (playerId == null || materialName == null) return;
        if (delta <= 0) return; // Only show when items ENTER the nexus.

        org.bukkit.entity.Player player;
        try {
            player = org.bukkit.Bukkit.getPlayer(playerId);
        } catch (Throwable t) {
            return;
        }
        if (player == null || !player.isOnline()) return;

        Runnable update = () -> {
            if (worldGroup != null && !worldGroup.equals(getWorldGroupName(player))) return;
            try {
                int tick = player.getTicksLived();
                Integer last = lastStorageActionBarUpdateTick.put(playerId, tick);
                if (last != null && last == tick) return;
            } catch (Throwable ignored) {
            }

            org.bukkit.Material mat = null;
            try {
                mat = org.bukkit.Material.matchMaterial(materialName);
            } catch (Throwable ignored) {
            }
            if (mat == null) return;

            int total;
            try {
                total = storageManager == null ? 0 : storageManager.getBinAmount(playerId, materialName);
            } catch (Throwable t) {
                total = 0;
            }

            String message = "\u00A7dNexus \u00A77[\u00A7f" + prettyName(mat) + "\u00A77] " + formatBlockCount(total);
            sendActionBar(player, message);
        };

        try {
            if (org.bukkit.Bukkit.isPrimaryThread()) {
                update.run();
            } else {
                org.bukkit.Bukkit.getScheduler().runTask(this, update);
            }
        } catch (Throwable ignored) {
        }
    }

    public void showCullActionBar(org.bukkit.entity.Player player, org.bukkit.Material material, int amount) {
        if (player == null || material == null || amount <= 0) return;
        String message = "\u00A75Nexus \u00A77[\u00A7f" + prettyName(material) + "\u00A77] \u00A75released " + amount + " excess blocks";
        try {
            if (org.bukkit.Bukkit.isPrimaryThread()) {
                sendActionBar(player, message);
            } else {
                org.bukkit.Bukkit.getScheduler().runTask(this, () -> sendActionBar(player, message));
            }
        } catch (Throwable ignored) {
        }
    }

    private void updatePlacementActionBar(org.bukkit.entity.Player player) {
        if (player == null) return;
        java.util.UUID playerId = player.getUniqueId();
        if (playerId == null) return;

        if (!nexusModeManager.isPlacementModeEnabled(playerId)) return;

        NexusModeManager.PlacementState state = getValidatedPlacementState(player);
        if (state == null || state.material() == null) return;

        String message = player.getGameMode() == GameMode.CREATIVE
            ? placementActionBarPrefix(state.material()) + "\u00A7bUnlimited"
            : buildPlacementActionBarMessage(state.material(), getPlacementStoredAmount(player, state));

        sendActionBar(player, message);
    }

    public NexusModeManager.PlacementState getValidatedPlacementState(org.bukkit.entity.Player player) {
        if (player == null || nexusModeManager == null) return null;
        java.util.UUID playerId = player.getUniqueId();
        if (playerId == null) return null;

        NexusModeManager.PlacementState state = nexusModeManager.getPlacementState(playerId);
        if (state == null) return null;
        if (state.material() == null) {
            disablePlacementMode(player);
            return null;
        }
        if (!isPlacementNodeTracked(player, state.material())) {
            disablePlacementMode(player);
            return null;
        }
        return state;
    }

    boolean isPlacementNodeTracked(Player player, Material material) {
        if (nexusTrackingManager == null || !nexusTrackingManager.isPlayerSelectableTrackingEnabled()) {
            return player.getGameMode() != GameMode.CREATIVE || nexusGUI.hasServerNode(material);
        }
        String group = getWorldGroupName(player);
        return nexusTrackingManager.hasPlayerBinding(group, player.getUniqueId(), material,
            unlockedNodes(group, player.getUniqueId()));
    }

    NexusCapacity nodeCapacity() {
        return NexusCapacity.from(getConfig());
    }

    int unlockedNodes(String group, UUID playerId) {
        return nodeCapacity().unlocked(storageManager == null ? 0 : storageManager.getUpgradedSlots(group, playerId));
    }

    int unlockedNodes(Player player) {
        return unlockedNodes(getWorldGroupName(player), player.getUniqueId());
    }

    public int getPlacementStoredAmount(org.bukkit.entity.Player player, NexusModeManager.PlacementState state) {
        if (player == null || state == null || state.material() == null) return 0;
        return Math.max(0, storageManager.getBinAmount(player.getUniqueId(), state.material().name()));
    }

    private static String buildPlacementActionBarMessage(Material selected, int stored) {
        return placementActionBarPrefix(selected) + formatBlockCount(stored);
    }

    private static String placementActionBarPrefix(Material selected) {
        return "\u00A7dNexus \u00A77[\u00A7f" + prettyName(selected) + "\u00A77] ";
    }

    private static String formatBlockCount(int count) {
        return "\u00A7b" + count + (count == 1 ? "\u00A77 block" : "\u00A77 blocks");
    }

    private static String prettyName(org.bukkit.Material material) {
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

    void clearActionBar(org.bukkit.entity.Player player) {
        if (player == null) return;
        sendActionBar(player, "");
    }

    void sendActionBar(org.bukkit.entity.Player player, String message) {
        if (player == null) return;
        if (message == null) message = "";

        // 1) Newer Bukkit/Spigot APIs sometimes provide Player#sendActionBar(String)
        try {
            Method sendActionBar = player.getClass().getMethod("sendActionBar", String.class);
            sendActionBar.invoke(player, message);
            return;
        } catch (Throwable ignored) {
        }

        // 2) Spigot API: player.spigot().sendMessage(ChatMessageType.ACTION_BAR, BaseComponent[])
        try {
            Method spigotMethod = player.getClass().getMethod("spigot");
            Object spigot = spigotMethod.invoke(player);
            if (spigot == null) return;

            Class<?> chatMessageTypeClass = Class.forName("net.md_5.bungee.api.ChatMessageType");
            @SuppressWarnings({"unchecked", "rawtypes"})
            Object actionBar = Enum.valueOf((Class<? extends Enum>) chatMessageTypeClass, "ACTION_BAR");

            Class<?> baseComponentClass = Class.forName("net.md_5.bungee.api.chat.BaseComponent");
            Class<?> textComponentClass = Class.forName("net.md_5.bungee.api.chat.TextComponent");
            Constructor<?> ctor = textComponentClass.getConstructor(String.class);
            Object textComponent = ctor.newInstance(message);

            Object baseComponentArray = Array.newInstance(baseComponentClass, 1);
            Array.set(baseComponentArray, 0, textComponent);
            Class<?> baseComponentArrayClass = Array.newInstance(baseComponentClass, 0).getClass();

            Method sendMessage = spigot.getClass().getMethod("sendMessage", chatMessageTypeClass, baseComponentArrayClass);
            sendMessage.invoke(spigot, actionBar, baseComponentArray);
        } catch (Throwable ignored) {
        }
    }

    public boolean reloadGui() {
        this.bedrockMenuTransitions.cancelAll();

        if (this.nexusGUI != null) {
            HandlerList.unregisterAll(this.nexusGUI);
        }

        if (this.nexusPickupListener != null) {
            HandlerList.unregisterAll(this.nexusPickupListener);
        }

        if (this.nexusItemNormalizeListener != null) {
            HandlerList.unregisterAll(this.nexusItemNormalizeListener);
        }

        // Removed: ghost item listener unregister

        this.nexusGUI = new NexusGUI(this);
        getServer().getPluginManager().registerEvents(this.nexusGUI, this);

        this.nexusPickupListener = new NexusPickupListener(this);
        getServer().getPluginManager().registerEvents(this.nexusPickupListener, this);

        this.nexusItemNormalizeListener = new NexusItemNormalizeListener(this);
        getServer().getPluginManager().registerEvents(this.nexusItemNormalizeListener, this);

        // Removed: ghost item listener registration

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
                if (NexusItem.applyCurrentAppearance(meta, false)) {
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

    // Removed: getNexusGhostItem()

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
        return material != null && isNexusStorableMaterial(material, activeConfiguration.settings().blacklist());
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

    private static boolean isNestedStorageItem(Material material) {
        return Tag.SHULKER_BOXES.isTagged(material) || material == Material.BUNDLE;
    }

    private boolean isBlacklistedFromNexusStorage(Material material) {
        return activeConfiguration.settings().blacklist().contains(material);
    }

    private static boolean isNexusStorableMaterial(Material material, Set<Material> blacklist) {
        return !material.isLegacy() && material.isBlock() && material.isItem() && !material.isAir()
            && !isNestedStorageItem(material) && !blacklist.contains(material);
    }

    public List<String> getServerBinMaterialNames() {
        return activeConfiguration.settings().serverNodes().values().stream().map(Material::name).toList();
    }

    public Map<Integer, Material> getServerBinMaterialMap() {
        return new LinkedHashMap<>(activeConfiguration.settings().serverNodes());
    }

    Map<Integer, Material> getPersonalServerBinMaterialMap() {
        return activeConfiguration.settings().personalNodes();
    }

    boolean isPersonalServerBinMaterial(Material material) {
        return getPersonalServerBinMaterialMap().containsValue(material);
    }

    public Set<Material> getServerBinMaterials() {
        return new LinkedHashSet<>(activeConfiguration.settings().serverNodes().values());
    }

    public String getDefaultWorldGroupName() {
        return worldPolicy().defaultGroup();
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
        return worldPolicy().resolve(name);
    }

    AdminScope activeAdminScope(Player target) {
        return new AdminScope(getWorldGroupName(target), NexusTrackingManager.resolveTrackingMode(this));
    }

    public String getWorldGroupName(UUID playerId) {
        if (playerId != null) {
            try {
                Player player = Bukkit.getPlayer(playerId);
                if (player != null) {
                    return getWorldGroupName(player);
                }
            } catch (Throwable ignored) {
            }
        }
        return getDefaultWorldGroupName();
    }

    public String getWorldGroupName(Player player) {
        return getWorldGroup(player == null ? null : player.getWorld());
    }

    String getWorldGroup(World world) {
        return getWorldGroup(world, worldPolicy());
    }

    private record WorldMembership(String configuredGroup, String parent) {}
    record EnderChestAnchor(String name, World loadedWorld) {}

    private String getWorldGroup(World world, WorldPolicy policy) {
        String configured = resolveMembership(world, policy).configuredGroup();
        return configured == null ? policy.defaultGroup() : configured;
    }

    private WorldMembership resolveMembership(World world, WorldPolicy policy) {
        if (world == null) return new WorldMembership(null, null);
        Map<String, String> groups = policy.membership();
        String explicitGroup = groups.get(world.getName().toLowerCase(Locale.ROOT));
        if (explicitGroup != null) return new WorldMembership(explicitGroup, null);

        String parent = linkedWorlds.overworldName(world, groups.keySet());
        return new WorldMembership(parent == null ? null : groups.get(parent.toLowerCase(Locale.ROOT)), parent);
    }

    List<String> getLinkedDimensions(String group) {
        WorldPolicy policy = worldPolicy();
        List<String> dimensions = new ArrayList<>();
        for (World world : getServer().getWorlds()) {
            WorldMembership membership = resolveMembership(world, policy);
            String effectiveGroup = membership.configuredGroup() == null ? policy.defaultGroup() : membership.configuredGroup();
            if (membership.parent() != null && group.equals(effectiveGroup)) dimensions.add(world.getName());
        }
        dimensions.sort(String.CASE_INSENSITIVE_ORDER);
        return dimensions;
    }

    World getEnderChestUnlockWorld(World world) {
        return getEnderChestAnchor(world).loadedWorld();
    }

    EnderChestAnchor getEnderChestAnchor(World world) {
        WorldPolicy policy = worldPolicy();
        WorldMembership membership = resolveMembership(world, policy);
        String group = membership.configuredGroup();
        String anchor;
        if (group != null) {
            // Keep the configured first member as the anchor unless its parent also belongs to this group.
            String first = policy.groups().get(group).worlds().getFirst();
            String parent = linkedWorlds.overworldName(first, policy.membership().keySet());
            anchor = parent != null && group.equals(policy.membership().get(parent.toLowerCase(Locale.ROOT))) ? parent : first;
        } else {
            String family = membership.parent() == null ? world.getName() : membership.parent();
            String shared = MultiverseEnderChestGroups.inventoryGroupAnchor(getServer().getPluginManager(), family);
            anchor = shared == null ? family : shared;
        }
        return new EnderChestAnchor(anchor, getServer().getWorld(anchor));
    }

    public boolean isWorldGroupUseAllowed(Player player) {
        return isWorldGroupFeatureAllowed(player, "use");
    }

    public boolean isWorldGroupPlacementAllowed(Player player) {
        return isWorldGroupUseAllowed(player) && isWorldGroupFeatureAllowed(player, "place");
    }

    public boolean isWorldGroupAutodepositAllowed(Player player) {
        return isWorldGroupUseAllowed(player) && isWorldGroupFeatureAllowed(player, "autodeposit");
    }

    boolean canUseVoidFilter(Player player) {
        return getConfig().getBoolean(VOID_FILTER_ENABLED)
            && player.hasPermission("blocknexus.use") && player.hasPermission("blocknexus.void-filter")
            && isWorldGroupUseAllowed(player) && isWorldGroupFeatureAllowed(player, "void-filter");
    }

    static boolean isVoidFilterMaterial(Material material) {
        if (!material.isItem() || material.isAir() || material == Material.ENDER_CHEST
            || org.bukkit.Tag.SHULKER_BOXES.isTagged(material)) return false;
        String name = material.name();
        return !"BUNDLE".equals(name) && !name.endsWith("_BUNDLE");
    }

    public boolean isWorldGroupCullAllowed(Player player) {
        return isWorldGroupUseAllowed(player) && isWorldGroupFeatureAllowed(player, "cull");
    }

    public boolean isWorldGroupLeaderboardAllowed(Player player) {
        return isWorldGroupFeatureAllowed(player, "leaderboard");
    }

    public boolean isWorldGroupUpgradeAllowed(Player player) {
        return isWorldGroupUseAllowed(player) && isWorldGroupFeatureAllowed(player, "upgrade");
    }

    public boolean isWorldGroupDiamondUpgradeAllowed(Player player) {
        return isWorldGroupUpgradeAllowed(player) && isWorldGroupFeatureAllowed(player, "upgrade-diamond");
    }

    private boolean isWorldGroupFeatureAllowed(Player player, String feature) {
        ConfigurationCandidate active = activeConfiguration;
        if (active == null) return false;
        WorldPolicy policy = active.policy();
        String worldGroup = getWorldGroup(player == null ? null : player.getWorld(), policy);
        WorldGroup rules = policy.groups().get(worldGroup);
        return rules != null && Boolean.TRUE.equals(rules.permissions().get(feature));
    }

    private String normalizeWorldGroupFeature(String feature) {
        if (feature == null) return "";
        String normalized = feature.trim().toLowerCase(Locale.ROOT).replace('_', '-').replace('.', '-');
        if ("placement".equals(normalized)) return "place";
        if ("diamond".equals(normalized) || "diamond-upgrade".equals(normalized)) return "upgrade-diamond";
        return normalized;
    }

    public int getNexusItemMax() {
        try {
            int configured = getConfig().getInt("nexus.blocks-per-bin", -1);
            return configured <= 0 ? -1 : configured;
        } catch (Throwable ignored) {
            return -1;
        }
    }

    public int getNexusAcceptedDepositAmount(UUID playerId, Material material, int requestedAmount) {
        if (playerId == null || material == null || requestedAmount <= 0) return 0;

        int maxPerMaterial = getNexusItemMax();
        if (maxPerMaterial <= 0) maxPerMaterial = Integer.MAX_VALUE;

        int stored = 0;
        try {
            if (storageManager != null) {
                stored = storageManager.getAmount(playerId, material.name());
            }
        } catch (Throwable ignored) {
        }

        if (stored >= maxPerMaterial) return 0;

        long remainingCapacity = (long) maxPerMaterial - stored;
        return (int) Math.min(requestedAmount, remainingCapacity);
    }

    public void enablePlacementMode(org.bukkit.entity.Player player, org.bukkit.Material material) {
        if (player == null || material == null) return;
        if (!NexusPlacementListener.isPlacementMaterial(material)) return;

        // Permission gate: players without this permission cannot enter placement mode.
        try {
            if (!player.hasPermission("blocknexus.place")) {
                return;
            }
        } catch (Throwable ignored) {
            return;
        }
        if (!isWorldGroupPlacementAllowed(player)) return;

        UUID playerId = player.getUniqueId();
        if (!isPlacementNodeTracked(player, material)) return;
        settleBinUse(player, material);
        if (player.getGameMode() != GameMode.CREATIVE) {
            absorbLoosePlacementBlocks(player, material);
            if (storageManager.getBinAmount(playerId, material.name()) <= 0) return;
        }
        nexusModeManager.setPlacementMaterial(playerId, material);
        applyPlacementGlint(player, true);
        nexusPlacementListener.refresh(player, true);
        if (isHoldingNexus(player)) showPlacementActionBar(player);
    }

    public void disablePlacementMode(org.bukkit.entity.Player player) {
        disablePlacementMode(player, null);
    }

    void disablePlacementMode(Player player, Material depletedMaterial) {
        if (player == null) return;
        java.util.UUID playerId = player.getUniqueId();
        nexusModeManager.clearPlacementMode(playerId);

        stopPlacementActionBarLoop(playerId);

        nexusPlacementListener.restore(player);
        applyPlacementGlint(player, false);

        sendActionBar(player, depletedMaterial == null ? "" : buildPlacementActionBarMessage(depletedMaterial, 0));
    }

    private void absorbLoosePlacementBlocks(Player player, Material material) {
        if (!isNexusStorableMaterial(material)) return;

        UUID playerId = player.getUniqueId();
        var inventory = player.getInventory();
        ItemStack[] contents = inventory.getStorageContents();
        ItemStack offhand = inventory.getItemInOffHand();
        int offered = offhand.getType() == material && isNexusStorableItem(offhand) ? offhand.getAmount() : 0;
        for (ItemStack stack : contents) {
            if (stack != null && stack.getType() == material && isNexusStorableItem(stack)) offered += stack.getAmount();
        }
        int requested = getNexusAcceptedDepositAmount(playerId, material, offered);
        storageManager.transfer(playerId, material.name(), requested, -1, "placement inventory absorption",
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

    NetworkedBinsGUI getNetworkedBinsGUI() {
        return networkedBinsGUI;
    }

    void settleBinUse(Player player, Material material) {
        if (material == null) return;
        UUID id = player.getUniqueId();
        NetworkedBins bins = storageManager.networkedBins();
        NetworkedBins.Bin bin = bins.bin(id, material);
        nexusPlacementListener.settleBinUse(player, material);
        for (UUID member : bins.members(id, bin)) {
            if (id.equals(member)) continue;
            Player online = getServer().getPlayer(member);
            if (online != null && bin.equals(bins.bin(member, material))) {
                nexusPlacementListener.settleBinUse(online, material);
            }
        }
    }

    void updateNetworkedBinDisplays(java.util.Collection<UUID> members) {
        if (!org.bukkit.Bukkit.isPrimaryThread()) {
            var snapshot = java.util.List.copyOf(members);
            getServer().getScheduler().runTask(this, () -> updateNetworkedBinDisplays(snapshot));
            return;
        }
        if (members.isEmpty()) return;
        boolean schedule = pendingNetworkDisplays.isEmpty();
        pendingNetworkDisplays.addAll(members);
        if (!schedule) return;
        getServer().getScheduler().runTask(this, () -> {
            var players = java.util.List.copyOf(pendingNetworkDisplays);
            pendingNetworkDisplays.clear();
            for (UUID member : players) {
                Player online = getServer().getPlayer(member);
                if (online != null) {
                    nexusGUI.updateOpenNetworkedBin(online);
                    networkedBinsGUI.updateOpenMemberBalances(online);
                }
            }
        });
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
        if (nexusModeManager.isPlacementModeEnabled(id)) getValidatedPlacementState(player);
    }

    private void syncOnlineNexusCapacity(WorldPolicy previous) {
        for (Player player : Bukkit.getOnlinePlayers()) {
            String group = getWorldGroupName(player);
            if (previous != null && group.equals(getWorldGroup(player.getWorld(), previous))) continue;
            try {
                syncNexusItemsToStoredSlots(player, group);
            } catch (RuntimeException e) {
                getLogger().warning("Could not refresh Nexus capacity for " + player.getName() + ": " + e.getMessage());
            }
        }
    }

    private static void syncNexusInventory(org.bukkit.inventory.Inventory inventory, int desired) {
        ItemStack[] items = inventory.getContents();
        boolean changed = false;
        for (ItemStack item : items) changed |= NexusItem.syncSlots(item, desired);
        if (changed) inventory.setContents(items);
    }
}
