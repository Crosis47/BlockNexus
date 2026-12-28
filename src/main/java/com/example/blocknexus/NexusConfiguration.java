package com.example.blocknexus;

import org.bukkit.Bukkit;
import org.bukkit.Material;
import org.bukkit.NamespacedKey;
import org.bukkit.Tag;
import org.bukkit.World;
import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.configuration.InvalidConfigurationException;
import org.bukkit.configuration.file.FileConfiguration;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.entity.Player;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.Recipe;
import org.bukkit.inventory.RecipeChoice;
import org.bukkit.inventory.ShapedRecipe;
import org.bukkit.plugin.java.JavaPlugin;
import org.yaml.snakeyaml.LoaderOptions;
import org.yaml.snakeyaml.Yaml;
import org.yaml.snakeyaml.constructor.SafeConstructor;
import org.yaml.snakeyaml.error.MarkedYAMLException;
import org.yaml.snakeyaml.error.YAMLException;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.BiFunction;

import static com.example.blocknexus.NexusPlugin.BASE_CRAFT_RECIPE_KEY;
import static com.example.blocknexus.NexusPlugin.CRAFT_UPGRADE_SETTINGS;
import static com.example.blocknexus.NexusPlugin.UPGRADE_CRAFT_RECIPE_KEY;

final class NexusConfiguration {
    static final String VOID_FILTER_ENABLED = "nexus.void-filter.enabled";
    private static final String BASE_CRAFT_SETTINGS = "nexus.crafting-recipe";
    private static final String WORLD_GROUPS_FILE = "world-groups.yml";
    private static final String WORLD_GROUPS_KEY = "world-groups";
    private static final String DEFAULT_WORLD_GROUP_KEY = "default-world-group";
    private static final List<String> WORLD_GROUP_FEATURES = List.of(
        "use",
        "place",
        "autodeposit",
        "void-filter",
        "cull",
        "leaderboard",
        "upgrade",
        "upgrade-diamond"
    );

    private final JavaPlugin plugin;
    private final LinkedWorlds linkedWorlds;
    private volatile Candidate activeConfiguration;

    NexusConfiguration(JavaPlugin plugin) {
        this.plugin = plugin;
        this.linkedWorlds = new LinkedWorlds(plugin.getServer());
    }

    LinkedWorlds linkedWorlds() {
        return linkedWorlds;
    }

    FileConfiguration activeYaml() {
        Candidate active = activeConfiguration;
        return active == null ? null : active.settings().yaml();
    }

    Settings settings() {
        return activeConfiguration.settings();
    }

    Settings activeSettings() {
        Candidate active = activeConfiguration;
        return active == null ? null : active.settings();
    }

    record Settings(YamlConfiguration yaml, NexusTrackingManager.TrackingMode mode, NexusCapacity capacity,
                    boolean voidFilter, int blocksPerBin, int menuTransfersPerTick, int menuTransferBudgetMillis,
                    int worldSaveIntervalTicks,
                    Set<Material> blacklist, Set<Material> serverMaterials,
                    Map<Integer, Material> serverNodes, Map<Integer, Material> playerFallbackNodes) {}

    private record WorldGroup(List<String> worlds, Map<String, Boolean> permissions) {}

    record WorldPolicy(YamlConfiguration yaml, String defaultGroup, Map<String, WorldGroup> groups,
                               Map<String, String> groupIds, Map<String, String> membership) {
        String resolve(String id) {
            return isValidWorldGroupId(id) ? groupIds.get(id.toLowerCase(Locale.ROOT)) : null;
        }
    }

    private record Candidate(Settings settings, WorldPolicy policy, ShapedRecipe base, ShapedRecipe upgrade) {
        Candidate withPolicy(WorldPolicy replacement) {
            return new Candidate(settings, replacement, base, upgrade);
        }
    }

    void start() throws IOException, InvalidConfigurationException {
        activate(load(true));
    }

    boolean reload(StorageDatabase database) throws IOException, InvalidConfigurationException {
        Candidate candidate = load(false);
        boolean storageChanged = !database.matchesConfiguration(candidate.settings().yaml());
        activate(candidate);
        return storageChanged;
    }

    private void activate(Candidate candidate) {
        Candidate previous = activeConfiguration;
        Recipe previousBase = Bukkit.getRecipe(BASE_CRAFT_RECIPE_KEY);
        Recipe previousUpgrade = Bukkit.getRecipe(UPGRADE_CRAFT_RECIPE_KEY);
        try {
            replaceRecipe(BASE_CRAFT_RECIPE_KEY, BASE_CRAFT_SETTINGS, candidate.base());
            replaceRecipe(UPGRADE_CRAFT_RECIPE_KEY, CRAFT_UPGRADE_SETTINGS + ".recipe", candidate.upgrade());
            activeConfiguration = candidate;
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
            throw new ValidationProblem("The server rejected " + path);
        }
    }

    private static void restoreRecipe(NamespacedKey key, Recipe recipe, RuntimeException failure) {
        try {
            replaceRecipe(key, key.toString(), recipe);
        } catch (RuntimeException rollbackFailure) {
            failure.addSuppressed(rollbackFailure);
        }
    }

    private Candidate load(boolean startup) throws IOException, InvalidConfigurationException {
        Path configFile = plugin.getDataFolder().toPath().resolve("config.yml");
        Path policyFile = plugin.getDataFolder().toPath().resolve(WORLD_GROUPS_FILE);
        boolean createConfig = startup && Files.notExists(configFile);
        boolean createPolicy = createConfig && Files.notExists(policyFile);
        YamlConfiguration defaults = loadYaml(readBundledConfig("config.yml"), "bundled config.yml");
        YamlConfiguration yaml = createConfig ? defaults : loadSettingsYaml(readConfigFile(configFile), defaults);
        boolean backupContainsPassword = !createConfig && StorageDatabase.hasConfiguredPassword(yaml);
        boolean changed;
        Settings settings;
        try {
            changed = migrateTrackingMode(yaml);
            changed = mergeMissingConfigSection(yaml, defaults) || changed;
            if (yaml.contains("metrics.bstats")) {
                yaml.set("metrics.bstats", null);
                ConfigurationSection metrics = yaml.getConfigurationSection("metrics");
                if (metrics != null && metrics.getKeys(false).isEmpty()) yaml.set("metrics", null);
                changed = true;
            }
            settings = parseSettings(yaml);
        } catch (ValidationProblem failure) {
            throw new ValidationProblem("config.yml " + failure.getMessage());
        }

        WorldPolicy policy = parseWorldPolicy(createPolicy ? readBundledConfig(WORLD_GROUPS_FILE) : readConfigFile(policyFile));
        ShapedRecipe base = loadCraftingRecipe(settings, BASE_CRAFT_SETTINGS, BASE_CRAFT_RECIPE_KEY, false);
        ShapedRecipe upgrade = loadCraftingRecipe(settings, CRAFT_UPGRADE_SETTINGS + ".recipe", UPGRADE_CRAFT_RECIPE_KEY, true);
        if (!yaml.getBoolean(CRAFT_UPGRADE_SETTINGS + ".enabled")) upgrade = null;

        if (createConfig || createPolicy) Files.createDirectories(plugin.getDataFolder().toPath());
        if (createPolicy) writeConfigAtomically(policy.yaml(), policyFile);
        if (changed && !createConfig) {
            File backup = configBackupFile(configFile.toFile());
            Files.copy(configFile, backup.toPath(), StandardCopyOption.COPY_ATTRIBUTES);
            String saved = "Saved a full pre-upgrade config.yml backup as " + backup.getName() + ".";
            if (backupContainsPassword) {
                plugin.getLogger().warning(saved + " It contains a configured database password. Restrict access to this file.");
            } else {
                plugin.getLogger().info(saved + " Treat this file as private configuration.");
            }
            writeConfigAtomically(yaml, configFile);
            plugin.getLogger().info("Updated config.yml.");
        } else if (createConfig) {
            writeConfigAtomically(yaml, configFile);
        }
        return new Candidate(settings, policy, base, upgrade);
    }

    private static String readConfigFile(Path file) throws IOException, InvalidConfigurationException {
        try {
            return Files.readString(file);
        } catch (NoSuchFileException failure) {
            throw new InvalidConfigurationException(file.getFileName() + " is missing");
        }
    }

    private String readBundledConfig(String name) throws IOException {
        try (InputStream input = plugin.getResource(name)) {
            if (input == null) throw new ValidationProblem("Missing bundled " + name);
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
            throw invalidConfigYaml(name, failure.getCause());
        }
    }

    static YamlConfiguration loadSettingsYaml(String content, YamlConfiguration defaults)
        throws InvalidConfigurationException {
        Object loaded;
        try {
            loaded = readYaml(content);
        } catch (YAMLException failure) {
            throw invalidConfigYaml("config.yml", failure);
        }
        if (loaded instanceof Map<?, ?> values) {
            try {
                rejectNullSettings(values, defaults);
            } catch (ValidationProblem failure) {
                throw new InvalidConfigurationException("config.yml: " + failure.getMessage());
            }
        }
        return loadYaml(content, "config.yml");
    }

    private static InvalidConfigurationException invalidConfigYaml(String name, Throwable failure) {
        // Parser diagnostics can include source lines containing passwords.
        if (failure instanceof MarkedYAMLException yaml && yaml.getProblemMark() != null) {
            var mark = yaml.getProblemMark();
            return new InvalidConfigurationException(name + ": invalid YAML at line " + (mark.getLine() + 1)
                + ", column " + (mark.getColumn() + 1));
        }
        return new InvalidConfigurationException(name + ": could not read YAML");
    }

    private static void rejectNullSettings(Map<?, ?> values, ConfigurationSection defaults) {
        for (String key : defaults.getKeys(false)) {
            if (!values.containsKey(key)) continue;
            Object value = values.get(key);
            String path = defaults.getCurrentPath();
            String fullKey = path.isEmpty() ? key : path + "." + key;
            // A null mode was an empty legacy selector, so the legacy flag still decides it.
            if (value == null && !"tracking.mode".equals(fullKey)) {
                throw new ValidationProblem(fullKey + " cannot be null");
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
            throw new ValidationProblem((path.isEmpty() ? key : path + "." + key) + " must be a " + type.getSimpleName());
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

    private static boolean migrateTrackingMode(YamlConfiguration yaml) {
        try {
            return NexusTrackingManager.migrateTrackingMode(yaml);
        } catch (IllegalArgumentException failure) {
            throw new ValidationProblem(failure.getMessage());
        }
    }

    private static NexusTrackingManager.TrackingMode parseTrackingMode(YamlConfiguration yaml) {
        try {
            return NexusTrackingManager.parseTrackingMode(yaml);
        } catch (IllegalArgumentException failure) {
            throw new ValidationProblem(failure.getMessage());
        }
    }

    private static Settings parseSettings(YamlConfiguration yaml) {
        String storageType = yaml.getString("storage.type").strip().toLowerCase(Locale.ROOT);
        if (!StorageDatabase.supportsType(storageType)) {
            throw new ValidationProblem("storage.type must be sqlite, mysql or mariadb");
        }

        boolean voidFilter = requireType(yaml, VOID_FILTER_ENABLED, Boolean.class);
        int blocksPerBin = yaml.getInt("nexus.blocks-per-bin", -1);
        int menuLimit = requireType(yaml, "nexus.menu-transfers-per-tick", Integer.class);
        if (menuLimit < 0) throw new ValidationProblem("nexus.menu-transfers-per-tick must be nonnegative");
        int budget = requireType(yaml, "nexus.menu-transfer-budget-ms", Integer.class);
        if (budget < 0) throw new ValidationProblem("nexus.menu-transfer-budget-ms must be nonnegative");
        int interval = requireType(yaml, "nexus.world-save-interval-ticks", Integer.class);
        if (interval < 20 || interval > 100)
            throw new ValidationProblem("nexus.world-save-interval-ticks must be between 20 and 100");
        Set<Material> blacklist = Set.copyOf(parseMaterials(yaml, "compatibility.storage-blacklist"));
        List<Material> configured = parseMaterials(yaml, "tracking.server-bins.materials");
        Map<Integer, Material> nodes = new LinkedHashMap<>();
        Set<Material> seen = new LinkedHashSet<>();
        Map<Integer, Material> playerFallbackNodes = new LinkedHashMap<>();
        for (int slot = 0; slot < configured.size(); slot++) {
            Material material = configured.get(slot);
            if (!isNexusStorableMaterial(material, Set.of())) {
                throw new ValidationProblem("tracking.server-bins.materials[" + slot + "] is not a storable block: " + material);
            }
            if (blacklist.contains(material)) continue;
            // Keep the configured index as the logical slot, even when an earlier entry is filtered out.
            if (!seen.add(material)) continue;
            nodes.put(slot, material);
            if (slot < NexusTrackingManager.PERSONAL_NODE_LIMIT) playerFallbackNodes.put(slot, material);
        }
        return new Settings(yaml, parseTrackingMode(yaml), NexusCapacity.from(yaml), voidFilter,
            blocksPerBin <= 0 ? -1 : blocksPerBin, menuLimit, budget, interval, blacklist, Set.copyOf(seen),
            Collections.unmodifiableMap(nodes), Collections.unmodifiableMap(playerFallbackNodes));
    }

    private static List<Material> parseMaterials(YamlConfiguration yaml, String path) {
        List<?> entries = requireType(yaml, path, List.class);
        List<Material> materials = new ArrayList<>();
        for (int slot = 0; slot < entries.size(); slot++) {
            Object entry = entries.get(slot);
            Material material = entry instanceof String id ? matchMaterialId(id) : null;
            if (material == null || material.isLegacy() || !material.isItem() || material.isAir()) {
                throw new ValidationProblem(path + "[" + slot + "] must be a valid item material");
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
                    throw new ValidationProblem("Invalid world group ID in " + WORLD_GROUPS_KEY);
                }
                String path = WORLD_GROUPS_KEY + "." + id;
                if (ids.putIfAbsent(id.toLowerCase(Locale.ROOT), id) != null) {
                    throw new ValidationProblem(path + " conflicts with another group ID (case-insensitive)");
                }
                Map<?, ?> group = policyMap(entry.getValue(), path);
                Object worlds = group.containsKey("worlds") ? group.get("worlds") : List.of();
                if (!(worlds instanceof List<?> members)) {
                    throw new ValidationProblem(path + ".worlds must be a list");
                }
                List<String> names = new ArrayList<>();
                for (Object member : members) {
                    if (!(member instanceof String name) || name.isBlank()) {
                        throw new ValidationProblem(path + ".worlds must contain non-empty world names");
                    }
                    String trimmed = name.trim();
                    String previous = membership.putIfAbsent(trimmed.toLowerCase(Locale.ROOT), id);
                    if (previous != null) {
                        throw new ValidationProblem(path + ".worlds repeats a world from " + previous);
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
                throw new ValidationProblem(DEFAULT_WORLD_GROUP_KEY + " must name an existing world group");
            }
            YamlConfiguration yaml = new YamlConfiguration();
            yaml.options().pathSeparator('/');
            yaml.options().parseComments(true);
            yaml.loadFromString(content);
            return new WorldPolicy(yaml, defaultGroup, Collections.unmodifiableMap(groups), Map.copyOf(ids),
                Collections.unmodifiableMap(membership));
        } catch (ValidationProblem failure) {
            throw new InvalidConfigurationException(WORLD_GROUPS_FILE + ": " + failure.getMessage());
        } catch (YAMLException failure) {
            throw invalidConfigYaml(WORLD_GROUPS_FILE, failure);
        } catch (InvalidConfigurationException failure) {
            throw invalidConfigYaml(WORLD_GROUPS_FILE, failure.getCause());
        }
    }

    private static Map<?, ?> policyMap(Object value, String path) {
        if (value instanceof Map<?, ?> map) return map;
        throw new ValidationProblem(path + " must be a section");
    }

    private static Map<String, Boolean> parseWorldGroupPermissions(Map<?, ?> allow, String path) {
        Map<String, Boolean> features = new LinkedHashMap<>();
        for (var entry : allow.entrySet()) {
            Object key = entry.getKey();
            String featurePath = path + "." + key;
            if ("upgrade".equals(key) && entry.getValue() instanceof Map<?, ?> legacy) {
                if (!legacy.keySet().equals(Set.of("diamond"))) {
                    throw new ValidationProblem(featurePath + " must be a boolean or the legacy diamond section");
                }
                features.putIfAbsent("upgrade-diamond", policyBoolean(legacy.get("diamond"), featurePath + ".diamond"));
            } else {
                if (!WORLD_GROUP_FEATURES.contains(key) && !"placement".equals(key) && !"upgrade.diamond".equals(key)) {
                    throw new ValidationProblem("Unknown feature in " + path);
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
        throw new ValidationProblem(path + " must be a boolean");
    }

    private ShapedRecipe loadCraftingRecipe(Settings settings, String path, NamespacedKey key, boolean upgrade) {
        try {
            ConfigurationSection config = requireType(settings.yaml(), path, ConfigurationSection.class);
            List<?> rows = requireType(config, "shape", List.class);
            if (rows.isEmpty() || rows.size() > 3 || !rows.stream().allMatch(String.class::isInstance)) {
                throw new ValidationProblem("shape must contain one to three quoted rows");
            }
            String[] shape = rows.toArray(String[]::new);
            int width = shape[0].length();
            if (width < 1 || width > 3 || rows.stream().anyMatch(row -> ((String) row).length() != width)) {
                throw new ValidationProblem("shape rows must have the same width of one to three characters");
            }
            ItemStack result = NexusItem.create();
            NexusItem.setSlots(result, settings.capacity().base());
            ShapedRecipe recipe = new ShapedRecipe(key, result).shape(shape);
            Set<Character> symbols = recipe.getChoiceMap().keySet();
            if (symbols.isEmpty()) {
                throw new ValidationProblem("shape must contain at least one ingredient");
            }

            ConfigurationSection ingredients = requireType(config, "ingredients", ConfigurationSection.class);
            Map<Character, RecipeChoice.MaterialChoice> choices = new LinkedHashMap<>();
            long nexusSlots = 0;
            for (String name : ingredients.getKeys(false)) {
                if (name.length() != 1 || name.charAt(0) == ' ') {
                    throw new ValidationProblem("each ingredient must name a single non-space symbol");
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
                        throw new ValidationProblem("Use NEXUS for the Nexus slot");
                    }
                }
                choices.put(symbol, choice);
            }

            for (char symbol : symbols) {
                RecipeChoice.MaterialChoice choice = choices.get(symbol);
                if (choice == null) throw new ValidationProblem("Missing ingredients." + symbol);
                recipe.setIngredient(symbol, choice);
            }
            if (upgrade && nexusSlots != 1) {
                throw new ValidationProblem("shape must contain exactly one NEXUS ingredient");
            }
            return recipe;
        } catch (ValidationProblem failure) {
            throw new ValidationProblem("config.yml " + path + ": " + failure.getMessage());
        }
    }

    private RecipeChoice.MaterialChoice loadCraftingIngredient(char symbol, String ingredient) {
        if (ingredient.startsWith("#")) {
            NamespacedKey key = NamespacedKey.fromString(ingredient.substring(1));
            Tag<Material> tag = key == null ? null : Bukkit.getTag(Tag.REGISTRY_ITEMS, key, Material.class);
            if (tag == null || tag.getValues().isEmpty()) {
                throw new ValidationProblem("Unknown or empty item tag for " + symbol);
            }
            return new RecipeChoice.MaterialChoice(tag);
        }

        Material material = matchMaterialId(ingredient);
        if (material == null || material.isLegacy() || !material.isItem() || material.isAir()) {
            throw new ValidationProblem("Expected a valid item for " + symbol);
        }
        return new RecipeChoice.MaterialChoice(material);
    }

    static boolean isNestedStorageItem(Material material) {
        return Tag.SHULKER_BOXES.isTagged(material) || material == Material.BUNDLE;
    }

    static boolean isNexusStorableMaterial(Material material, Set<Material> blacklist) {
        return !material.isLegacy() && material.isBlock() && material.isItem() && !material.isAir()
            && !isNestedStorageItem(material) && !blacklist.contains(material);
    }

    WorldPolicy worldPolicy() {
        return activeConfiguration.policy();
    }

    enum WorldEdit { SAVED, UNCHANGED, REJECTED }

    private WorldEdit editWorldPolicy(BiFunction<WorldPolicy, YamlConfiguration, Boolean> edit) {
        Candidate active = activeConfiguration;
        try {
            YamlConfiguration yaml = new YamlConfiguration();
            yaml.options().pathSeparator('/');
            yaml.options().parseComments(true);
            try {
                yaml.loadFromString(active.policy().yaml().saveToString());
            } catch (InvalidConfigurationException failure) {
                throw invalidConfigYaml(WORLD_GROUPS_FILE, failure.getCause());
            }
            if (!edit.apply(active.policy(), yaml)) return WorldEdit.REJECTED;
            WorldPolicy candidate = parseWorldPolicy(yaml.saveToString());
            writeConfigAtomically(candidate.yaml(), plugin.getDataFolder().toPath().resolve(WORLD_GROUPS_FILE));
            activeConfiguration = active.withPolicy(candidate);
            return WorldEdit.SAVED;
        } catch (IOException | InvalidConfigurationException | RuntimeException failure) {
            plugin.getLogger().warning("Could not save " + WORLD_GROUPS_FILE + ": " + failureDetail(failure));
            return WorldEdit.REJECTED;
        }
    }

    List<String> getConfiguredWorldGroupNames() {
        WorldPolicy policy = worldPolicy();
        List<String> groups = new ArrayList<>(policy.groups().keySet());
        groups.sort(String.CASE_INSENSITIVE_ORDER);
        groups.remove(policy.defaultGroup());
        groups.addFirst(policy.defaultGroup());
        return groups;
    }

    List<String> getWorldsForWorldGroup(String worldGroup) {
        WorldPolicy policy = worldPolicy();
        WorldGroup group = policy.groups().get(policy.resolve(worldGroup));
        return group == null ? List.of() : group.worlds();
    }

    Map<String, Boolean> getWorldGroupPermissions(String worldGroup) {
        WorldPolicy policy = worldPolicy();
        WorldGroup group = policy.groups().get(policy.resolve(worldGroup));
        return group == null ? Map.of() : group.permissions();
    }

    WorldEdit createWorldGroup(String worldGroup) {
        if (!isValidWorldGroupId(worldGroup)) return WorldEdit.REJECTED;
        return editWorldPolicy((policy, yaml) -> {
            if (policy.resolve(worldGroup) != null) return false;
            ConfigurationSection group = yaml.getConfigurationSection(WORLD_GROUPS_KEY).createSection(worldGroup);
            group.set("worlds", List.of());
            group.createSection("allow");
            return true;
        });
    }

    WorldEdit deleteWorldGroup(String worldGroup) {
        return editWorldPolicy((policy, yaml) -> {
            String id = policy.resolve(worldGroup);
            if (id == null || id.equals(policy.defaultGroup())) return false;
            yaml.getConfigurationSection(WORLD_GROUPS_KEY).set(id, null);
            return true;
        });
    }

    WorldEdit setDefaultWorldGroupName(String worldGroup) {
        return editWorldPolicy((policy, yaml) -> {
            String id = policy.resolve(worldGroup);
            if (id == null) return false;
            yaml.set(DEFAULT_WORLD_GROUP_KEY, id);
            return true;
        });
    }

    WorldEdit assignWorldToWorldGroup(String worldName, String worldGroup) {
        if (worldName == null || worldName.isBlank()) return WorldEdit.REJECTED;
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

    WorldEdit clearWorldFromWorldGroups(String worldName) {
        if (worldName == null || worldName.isBlank()) return WorldEdit.REJECTED;
        if (!worldPolicy().membership().containsKey(worldName.trim().toLowerCase(Locale.ROOT))) return WorldEdit.UNCHANGED;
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

    WorldEdit setWorldGroupFeature(String worldGroup, String feature, boolean allowed) {
        String safeFeature = normalizeWorldGroupFeature(feature);
        if (!WORLD_GROUP_FEATURES.contains(safeFeature)) return WorldEdit.REJECTED;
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

    boolean isKnownWorldGroupFeature(String feature) {
        return WORLD_GROUP_FEATURES.contains(normalizeWorldGroupFeature(feature));
    }

    List<String> getKnownWorldGroupFeatures() {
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

    private record WorldMembership(String configuredGroup, String parent) {}
    record EnderChestAnchor(String name, World loadedWorld) {}

    String getWorldGroup(World world, WorldPolicy policy) {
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
        for (World world : plugin.getServer().getWorlds()) {
            WorldMembership membership = resolveMembership(world, policy);
            String effectiveGroup = membership.configuredGroup() == null ? policy.defaultGroup() : membership.configuredGroup();
            if (membership.parent() != null && group.equals(effectiveGroup)) dimensions.add(world.getName());
        }
        dimensions.sort(String.CASE_INSENSITIVE_ORDER);
        return dimensions;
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
            String shared = MultiverseEnderChestGroups.inventoryGroupAnchor(plugin.getServer().getPluginManager(), family);
            anchor = shared == null ? family : shared;
        }
        return new EnderChestAnchor(anchor, plugin.getServer().getWorld(anchor));
    }

    Map<String, Boolean> worldPermissions(Player player) {
        Candidate active = activeConfiguration;
        if (active == null) return Map.of();
        WorldPolicy policy = active.policy();
        String worldGroup = getWorldGroup(player == null ? null : player.getWorld(), policy);
        WorldGroup rules = policy.groups().get(worldGroup);
        return rules == null ? Map.of() : rules.permissions();
    }

    private static String normalizeWorldGroupFeature(String feature) {
        if (feature == null) return "";
        String normalized = feature.trim().toLowerCase(Locale.ROOT).replace('_', '-').replace('.', '-');
        if ("placement".equals(normalized)) return "place";
        if ("diamond".equals(normalized) || "diamond-upgrade".equals(normalized)) return "upgrade-diamond";
        return normalized;
    }

    static String failureDetail(Throwable failure) {
        if (failure instanceof ValidationProblem || failure instanceof InvalidConfigurationException) {
            return failure.getMessage();
        }
        var location = failure.getStackTrace();
        return failure.getClass().getSimpleName() + (location.length == 0 ? "" : " at " + location[0]);
    }

    private static final class ValidationProblem extends IllegalArgumentException {
        ValidationProblem(String message) {
            super(message);
        }
    }
}
