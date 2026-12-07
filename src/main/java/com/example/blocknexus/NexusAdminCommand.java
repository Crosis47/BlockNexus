package com.example.blocknexus;

import com.example.blocknexus.NexusPlugin.AdminScope;
import com.example.blocknexus.NexusTrackingManager.TrackingMode;
import com.example.blocknexus.StorageManager.AdminActor;
import com.example.blocknexus.StorageManager.AdminStatus;
import com.example.blocknexus.StorageManager.MergePlan;
import org.bukkit.Bukkit;
import org.bukkit.Material;
import org.bukkit.command.Command;
import org.bukkit.command.CommandSender;
import org.bukkit.command.TabExecutor;
import org.bukkit.configuration.InvalidConfigurationException;
import org.bukkit.entity.Player;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static com.example.blocknexus.CommandSyntax.filterPrefix;
import static com.example.blocknexus.CommandSyntax.normalize;

public class NexusAdminCommand implements TabExecutor {
    private static final String PERM_INSPECT = "blocknexus.admin.inspect";
    private static final String PERM_ADJUST = "blocknexus.admin.adjust";
    private static final String PERM_RESET = "blocknexus.admin.reset";
    private static final String PERM_RESET_DATABASE = "blocknexus.admin.reset-database";
    private static final String PERM_RELOAD = "blocknexus.admin.reload";
    private static final String PERM_MERGE = "blocknexus.admin.merge";
    private static final String PERM_WORLD_GROUPS = "blocknexus.admin.world-groups";
    private static final String PERM_RELOAD_ALIAS = "blocknexus.reload";
    private static final long PREVIEW_TTL_MILLIS = 120_000L;
    private static final int MAX_PENDING_MERGE_PREVIEWS = 128;
    private static final String SCOPE = "[<group> <server|player>]";
    private static final List<String> DATABASE_RESET_ACTIONS = List.of("confirm", "cancel");

    private final NexusPlugin plugin;
    private final NexusAdminGUI gui;
    private final Map<String, MergePreview> pendingMerges = new HashMap<>();
    private final Map<String, PendingChange> pendingChanges = new HashMap<>();

    public NexusAdminCommand(NexusPlugin plugin) {
        this.plugin = plugin;
        this.gui = new NexusAdminGUI(plugin);
        Bukkit.getPluginManager().registerEvents(gui, plugin);
        Bukkit.getScheduler().runTaskTimer(plugin, this::pruneMergePreviews, 20L, 20L);
    }

    private enum Subcommand implements CommandSyntax.Subcommand {
        RELOAD(""),
        INSPECT("<player|uuid> " + SCOPE, "open"),
        SET("<player|uuid> <material> <amount> " + SCOPE + " [confirm]"),
        ADD("<player|uuid> <material> <delta> " + SCOPE + " [confirm]"),
        RESET("<player|uuid> " + SCOPE + " [confirm]"),
        RESET_DATABASE("[" + String.join("|", DATABASE_RESET_ACTIONS) + "]"),
        MERGE(List.of("<player|uuid> [group]", "<player|uuid> confirm <group> <code>")),
        WORLD_GROUP("<" + WorldGroupAction.tokens() + "> ...", "world-groups");

        private final List<String> arguments;
        private final List<String> aliases;

        Subcommand(String arguments, String... aliases) {
            this(List.of(arguments), aliases);
        }

        Subcommand(List<String> arguments, String... aliases) {
            this.arguments = arguments;
            this.aliases = List.of(aliases);
        }

        public List<String> arguments() { return arguments; }
        public List<String> aliases() { return aliases; }
    }

    private enum WorldGroupAction implements CommandSyntax.Subcommand {
        LIST(""),
        SHOW("<group>"),
        CREATE("<group>"),
        DELETE("<group>"),
        DEFAULT("<group>"),
        SETGROUP("<world> <group>", "setworld"),
        CLEARWORLD("<world>"),
        ALLOW("<group> <feature> <true|false>");

        private final List<String> arguments;
        private final List<String> aliases;

        WorldGroupAction(String arguments, String... aliases) {
            this.arguments = List.of(arguments);
            this.aliases = List.of(aliases);
        }

        public List<String> arguments() { return arguments; }
        public List<String> aliases() { return aliases; }

        static String tokens() {
            return String.join("|", Arrays.stream(values()).map(WorldGroupAction::token).toList());
        }
    }

    @Override
    public boolean onCommand(CommandSender sender, Command command, String label, String[] args) {
        Subcommand sub = args == null || args.length == 0 ? null : CommandSyntax.find(Subcommand.values(), args[0]);
        if (sub == null) {
            sendUsage(sender);
            return true;
        }
        return switch (sub) {
            case RELOAD -> handleReload(sender);
            case INSPECT -> handleInspect(sender, args);
            case SET, ADD -> handleAdjustment(sender, args, sub);
            case RESET -> handleReset(sender, args);
            case RESET_DATABASE -> handleDatabaseReset(sender, args);
            case MERGE -> handleMerge(sender, args);
            case WORLD_GROUP -> handleWorldGroup(sender, args);
        };
    }

    private boolean canUse(CommandSender sender, Subcommand sub) {
        return switch (sub) {
            case RELOAD -> hasReloadPermission(sender);
            case INSPECT -> sender instanceof Player && sender.hasPermission(PERM_INSPECT);
            case SET, ADD -> sender.hasPermission(PERM_ADJUST);
            case RESET -> sender.hasPermission(PERM_RESET);
            case RESET_DATABASE -> sender.hasPermission(PERM_RESET_DATABASE);
            case MERGE -> sender.hasPermission(PERM_MERGE);
            case WORLD_GROUP -> sender.hasPermission(PERM_WORLD_GROUPS);
        };
    }

    private void sendUsage(CommandSender sender) {
        sender.sendMessage("\u00A7dNexusAdmin\u00A77 usage:");
        Arrays.stream(Subcommand.values()).filter(sub -> canUse(sender, sub))
            .flatMap(sub -> sub.usage("nexusadmin")).forEach(line -> sender.sendMessage("\u00A77- " + line));
    }

    private void sendWorldGroupUsage(CommandSender sender) {
        sender.sendMessage("\u00A7dMultidimensional Nexus\u00A77 usage:");
        Arrays.stream(WorldGroupAction.values()).flatMap(action -> action.usage("nexusadmin world-group"))
            .forEach(line -> sender.sendMessage("\u00A77- " + line));
    }

    private static void usage(CommandSender sender, CommandSyntax.Subcommand option, String command) {
        option.usage(command).forEach(line -> sender.sendMessage("\u00A75Usage: " + line));
    }

    private boolean handleReload(CommandSender sender) {
        if (!hasReloadPermission(sender)) {
            sender.sendMessage("\u00A75You don't have permission to do that.");
            return true;
        }

        sender.sendMessage("\u00A7eListening for the Nexus... (reloading config + GUI)");
        boolean ok = plugin.reloadAll();
        if (ok) {
            sender.sendMessage("\u00A7aThe Nexus's sigils realign.");
        } else {
            sender.sendMessage("\u00A75Failed to reload Block Nexus. Check console for details.");
        }
        return true;
    }

    private boolean handleInspect(CommandSender sender, String[] args) {
        if (!(sender instanceof Player)) {
            sender.sendMessage("\u00A75This command must be run by a player.");
            return true;
        }
        if (!sender.hasPermission(PERM_INSPECT)) {
            sender.sendMessage("\u00A75You don't have permission to do that.");
            return true;
        }

        if (args.length != 2 && args.length != 4) {
            usage(sender, Subcommand.INSPECT, "nexusadmin");
            return true;
        }

        Player viewer = (Player) sender;
        UUID targetId = resolveUuid(sender, args[1]);
        if (targetId == null) return true;

        AdminScope scope = args.length == 2 ? gui.selectedScope(viewer, targetId) : null;
        if (scope == null) scope = resolveScope(sender, targetId, args, 2, false);
        if (scope != null) gui.open(viewer, targetId, scope);
        return true;
    }

    private boolean handleDatabaseReset(CommandSender sender, String[] args) {
        if (!sender.hasPermission(PERM_RESET_DATABASE)) {
            sender.sendMessage("\u00A75You don't have permission to reset the database.");
            return true;
        }

        String action = args.length == 2 ? normalize(args[1]) : "";
        boolean confirm = "confirm".equals(action);
        if (!DATABASE_RESET_ACTIONS.contains(action)) {
            sender.sendMessage("\u00A7eThis clears all Block Nexus database data on the next server restart, including balances, node networks, upgrades, settings, lifetime leaderboard totals, audit history and Ender Chest shortcut unlocks.");
            sender.sendMessage("\u00A77Use /nexusadmin reset-database confirm to schedule, or /nexusadmin reset-database cancel to cancel.");
            return true;
        }

        try {
            boolean changed = plugin.scheduleDatabaseReset(confirm);
            if (confirm) {
                sender.sendMessage(changed ? "\u00A7aBlock Nexus database reset scheduled for the next server restart."
                    : "\u00A7eA Block Nexus database reset is already scheduled.");
            } else {
                sender.sendMessage(changed ? "\u00A7aThe scheduled Block Nexus database reset was cancelled."
                    : "\u00A7eThere is no scheduled Block Nexus database reset.");
            }
            if (changed) {
                plugin.getLogger().info(sender.getName() + (confirm ? " scheduled" : " cancelled") + " a Block Nexus database reset.");
            }
        } catch (IOException | InvalidConfigurationException e) {
            sender.sendMessage("\u00A75Could not update the database reset: " + e.getMessage());
        }
        return true;
    }

    private boolean handleWorldGroup(CommandSender sender, String[] args) {
        if (!sender.hasPermission(PERM_WORLD_GROUPS)) {
            sender.sendMessage("\u00A75You don't have permission to do that.");
            return true;
        }

        WorldGroupAction action = args.length < 2 ? null : CommandSyntax.find(WorldGroupAction.values(), args[1]);
        if (action == null) {
            sendWorldGroupUsage(sender);
            return true;
        }

        switch (action) {
            case LIST:
                sendWorldGroupList(sender);
                return true;
            case SHOW:
                if (args.length < 3) {
                    usage(sender, action, "nexusadmin world-group");
                    return true;
                }
                String shownGroup = requireWorldGroup(sender, args[2]);
                if (shownGroup != null) sendWorldGroupDetails(sender, shownGroup);
                return true;
            case CREATE:
                if (args.length < 3) {
                    usage(sender, action, "nexusadmin world-group");
                    return true;
                }
                String createdWorldGroup = args[2];
                if (!validateWorldGroupId(sender, createdWorldGroup)) return true;
                if (plugin.hasWorldGroup(createdWorldGroup)) {
                    sender.sendMessage("\u00A75That Multidimensional Nexus already exists.");
                    return true;
                }
                if (!plugin.createWorldGroup(createdWorldGroup)) {
                    sender.sendMessage("\u00A75Failed to update world-groups.yml.");
                    return true;
                }
                sender.sendMessage("\u00A7aCreated Multidimensional Nexus \u00A7f" + createdWorldGroup + "\u00A7a.");
                return true;
            case DELETE:
                if (args.length < 3) {
                    usage(sender, action, "nexusadmin world-group");
                    return true;
                }
                String deletedWorldGroup = requireWorldGroup(sender, args[2]);
                if (deletedWorldGroup == null) return true;
                if (deletedWorldGroup.equals(plugin.getDefaultWorldGroupName())) {
                    sender.sendMessage("\u00A75The default Multidimensional Nexus is required.");
                    return true;
                }
                if (!plugin.deleteWorldGroup(deletedWorldGroup)) {
                    sender.sendMessage("\u00A75Failed to update world-groups.yml.");
                    return true;
                }
                sender.sendMessage("\u00A7aDeleted Multidimensional Nexus \u00A7f" + deletedWorldGroup + "\u00A7a. Its listed worlds now use automatic grouping.");
                return true;
            case DEFAULT:
                if (args.length < 3) {
                    usage(sender, action, "nexusadmin world-group");
                    return true;
                }
                String defaultWorldGroup = requireWorldGroup(sender, args[2]);
                if (defaultWorldGroup == null) return true;
                if (!plugin.setDefaultWorldGroupName(defaultWorldGroup)) {
                    sender.sendMessage("\u00A75Failed to update world-groups.yml.");
                    return true;
                }
                sender.sendMessage("\u00A7aDefault Multidimensional Nexus set to \u00A7f" + defaultWorldGroup + "\u00A7a.");
                return true;
            case SETGROUP:
                if (args.length < 4) {
                    usage(sender, action, "nexusadmin world-group");
                    return true;
                }
                String worldName = args[2].trim();
                String worldGroupName = requireWorldGroup(sender, args[3]);
                if (worldGroupName == null) return true;
                if (!plugin.assignWorldToWorldGroup(worldName, worldGroupName)) {
                    sender.sendMessage("\u00A75Failed to update world-groups.yml.");
                    return true;
                }
                sender.sendMessage("\u00A7aWorld \u00A7f" + worldName + "\u00A7a now belongs to Multidimensional Nexus \u00A7f" + worldGroupName + "\u00A7a.");
                return true;
            case CLEARWORLD:
                if (args.length < 3) {
                    usage(sender, action, "nexusadmin world-group");
                    return true;
                }
                String clearedWorld = args[2].trim();
                if (!plugin.clearWorldFromWorldGroups(clearedWorld)) {
                    sender.sendMessage("\u00A75Failed to update world-groups.yml.");
                    return true;
                }
                sender.sendMessage("\u00A7aWorld \u00A7f" + clearedWorld + "\u00A7a now uses automatic world grouping.");
                return true;
            case ALLOW:
                if (args.length < 5) {
                    usage(sender, action, "nexusadmin world-group");
                    return true;
                }

                String allowWorldGroup = requireWorldGroup(sender, args[2]);
                if (allowWorldGroup == null) return true;
                String feature = normalize(args[3]);
                if (!plugin.isKnownWorldGroupFeature(feature)) {
                    sender.sendMessage("\u00A75Unknown world group feature. Use one of: " + String.join(", ", plugin.getKnownWorldGroupFeatures()) + ".");
                    return true;
                }

                Boolean allowed = parseBooleanArg(args[4]);
                if (allowed == null) {
                    sender.sendMessage("\u00A75Expected true or false.");
                    return true;
                }

                if (!plugin.setWorldGroupFeature(allowWorldGroup, feature, allowed)) {
                    sender.sendMessage("\u00A75Failed to update world-groups.yml.");
                    return true;
                }

                sender.sendMessage("\u00A7aMultidimensional Nexus \u00A7f" + allowWorldGroup + "\u00A7a now has \u00A7f" + feature + "\u00A7a set to \u00A7f" + allowed + "\u00A7a.");
                return true;
        }
        return true;
    }

    private void sendWorldGroupList(CommandSender sender) {
        List<String> worldGroups = plugin.getConfiguredWorldGroupNames();
        String defaultWorldGroup = plugin.getDefaultWorldGroupName();
        sender.sendMessage("\u00A7dMultidimensional Nexus \u00A77(world-groups.yml)");
        sender.sendMessage("\u00A77Each Multidimensional Nexus is a group of worlds sharing Block Nexus storage and nodes.");
        for (String worldGroup : worldGroups) {
            List<String> worlds = plugin.getWorldsForWorldGroup(worldGroup);
            Map<String, Boolean> permissions = plugin.getWorldGroupPermissions(worldGroup);
            String marker = worldGroup.equalsIgnoreCase(defaultWorldGroup) ? " \u00A78(default)" : "";
            sender.sendMessage("\u00A77- \u00A7f" + worldGroup + marker + "\u00A77 listed worlds: \u00A7f" + (worlds.isEmpty() ? "(none)" : String.join(", ", worlds)));
            sendLinkedDimensions(sender, worldGroup);
            sender.sendMessage("\u00A78  allow: " + formatWorldGroupPermissions(permissions));
        }
    }

    private void sendWorldGroupDetails(CommandSender sender, String safeWorldGroup) {
        List<String> worlds = plugin.getWorldsForWorldGroup(safeWorldGroup);
        Map<String, Boolean> permissions = plugin.getWorldGroupPermissions(safeWorldGroup);
        sender.sendMessage("\u00A7dMultidimensional Nexus \u00A7f" + safeWorldGroup + (safeWorldGroup.equalsIgnoreCase(plugin.getDefaultWorldGroupName()) ? " \u00A78(default)" : ""));
        sender.sendMessage("\u00A77Listed worlds: \u00A7f" + (worlds.isEmpty() ? "(none)" : String.join(", ", worlds)));
        sendLinkedDimensions(sender, safeWorldGroup);
        sender.sendMessage("\u00A77Permissions:");
        for (Map.Entry<String, Boolean> entry : permissions.entrySet()) {
            sender.sendMessage("\u00A78- \u00A7f" + entry.getKey() + "\u00A77 = " + (entry.getValue() ? "\u00A7atrue" : "\u00A75false"));
        }
    }

    private Boolean parseBooleanArg(String value) {
        if (value == null) return null;
        String normalized = normalize(value.trim());
        if ("true".equals(normalized)) return Boolean.TRUE;
        if ("false".equals(normalized)) return Boolean.FALSE;
        return null;
    }

    private void sendLinkedDimensions(CommandSender sender, String group) {
        List<String> linked = plugin.getLinkedDimensions(group);
        if (!linked.isEmpty()) {
            sender.sendMessage("\u00A78  Linked dimensions: \u00A7f" + String.join(", ", linked));
        }
    }

    private String formatWorldGroupPermissions(Map<String, Boolean> permissions) {
        List<String> out = new ArrayList<>();
        for (Map.Entry<String, Boolean> entry : permissions.entrySet()) {
            out.add(entry.getKey() + "=" + entry.getValue());
        }
        return String.join(", ", out);
    }

    private boolean handleAdjustment(CommandSender sender, String[] args, Subcommand action) {
        if (!sender.hasPermission(PERM_ADJUST)) {
            sender.sendMessage("\u00A75You don't have permission to do that.");
            return true;
        }

        if (!validScopeArguments(args, 4)) {
            usage(sender, action, "nexusadmin");
            return true;
        }
        UUID targetId = resolveUuid(sender, args[1]);
        if (targetId == null) return true;
        AdminScope scope = resolveScope(sender, targetId, args, 4, true);
        if (scope == null) return true;

        Material material = Material.matchMaterial(args[2]);
        if (material == null || material == Material.AIR) {
            sender.sendMessage("\u00A75Unknown material.");
            return true;
        }
        if (!plugin.isNexusBlockMaterial(material)) {
            sender.sendMessage("\u00A75" + plugin.getNexusStorageRejectMessage(material));
            return true;
        }

        int amount;
        try {
            amount = Integer.parseInt(args[3]);
        } catch (NumberFormatException e) {
            sender.sendMessage("\u00A75Amount must be a number.");
            return true;
        }

        StorageManager storage = plugin.getStorageManager();
        String name = material.name();
        if (!reportAdminStatus(sender, storage.adminEditStatus(scope, targetId, name), scope.description())) return true;
        int previous = storage.getAmount(scope.mode(), scope.worldGroup(), targetId, name);
        boolean confirm = args.length == 7;
        boolean destructive = action == Subcommand.SET ? Math.max(0, amount) < previous : amount < 0;
        if (destructive || confirm) {
            LedgerChange change = new LedgerChange(action, targetId, scope, name, amount);
            String effect = (action == Subcommand.SET ? "Set " + name + " to " + Math.max(0, amount)
                : "Adjust " + name + " by " + amount);
            if (!confirmChange(sender, change, confirm, effect, name + " " + amount)) return true;
        }

        var result = storage.adjustAdminAmount(scope, targetId, name, amount, action == Subcommand.ADD,
            action.name(), adminActor(sender));
        if (!reportAdminStatus(sender, result.status(), scope.description())) return true;
        int next = previous + result.deltas().getOrDefault(name, 0);
        sender.sendMessage("\u00A7aUpdated \u00A7f" + name + "\u00A7a for \u00A7f" + prettyTarget(targetId)
            + "\u00A77 (" + scope.description() + ")\u00A7a: \u00A7b" + previous + " \u00A77-> \u00A7b" + next + "\u00A7a.");
        return true;
    }

    private boolean handleReset(CommandSender sender, String[] args) {
        if (!sender.hasPermission(PERM_RESET)) {
            sender.sendMessage("\u00A75You don't have permission to do that.");
            return true;
        }
        if (!validScopeArguments(args, 2)) {
            usage(sender, Subcommand.RESET, "nexusadmin");
            return true;
        }
        UUID targetId = resolveUuid(sender, args[1]);
        if (targetId == null) return true;
        AdminScope scope = resolveScope(sender, targetId, args, 2, true);
        if (scope == null) return true;

        StorageManager storage = plugin.getStorageManager();
        if (!reportAdminStatus(sender, storage.adminEditStatus(scope, targetId, null), scope.description())) return true;
        LedgerChange change = new LedgerChange(Subcommand.RESET, targetId, scope, null, 0);
        boolean resetBindings = scope.mode() == TrackingMode.PLAYER;
        String effect = resetBindings ? "Clear all balances and node bindings and restore the base node limit"
            : "Clear all balances";
        if (!confirmChange(sender, change, args.length == 5, effect, "")) return true;

        var result = storage.resetAdminLedger(plugin.getNexusTrackingManager(), scope, targetId,
            plugin.nodeCapacity().base(), adminActor(sender));
        if (!reportAdminStatus(sender, result.status(), scope.description())) return true;
        long removed = -result.deltas().values().stream().mapToLong(Integer::longValue).sum();
        sender.sendMessage("\u00A7aFactory reset Nexus ledger for \u00A7f" + prettyTarget(targetId)
            + "\u00A77 (" + scope.description() + ")\u00A7a. Removed " + removed + " blocks across "
            + result.deltas().size() + " material types.");
        if (resetBindings) plugin.syncNexusItemsToStoredSlots(targetId, scope.worldGroup());
        return true;
    }

    private boolean reportAdminStatus(CommandSender sender, AdminStatus status, String scope) {
        if (status == AdminStatus.APPLIED) return true;
        sender.sendMessage("\u00A75" + status.message + " \u00A77(" + scope + ")");
        return false;
    }

    private AdminActor adminActor(CommandSender sender) {
        return new AdminActor(getActorUuid(sender), sender.getName());
    }

    private static boolean validScopeArguments(String[] args, int scopeIndex) {
        return args.length == scopeIndex || args.length == scopeIndex + 2
            || (args.length == scopeIndex + 3 && "confirm".equals(normalize(args[scopeIndex + 2])));
    }

    private AdminScope resolveScope(CommandSender sender, UUID targetId, String[] args, int scopeIndex, boolean mutation) {
        if (args.length > scopeIndex) {
            String group = validatedGroup(sender, args[scopeIndex]);
            if (group == null) return null;
            TrackingMode mode = switch (normalize(args[scopeIndex + 1])) {
                case "server" -> TrackingMode.SERVER;
                case "player" -> TrackingMode.PLAYER;
                default -> null;
            };
            if (mode == null) {
                sender.sendMessage("\u00A75Unknown tracking mode. Choose server or player.");
                return null;
            }
            return new AdminScope(group, mode);
        }
        Player target = plugin.playerIdentities().online(targetId);
        if (target == null || (mutation && plugin.getConfiguredWorldGroupNames().size() > 1)) {
            sender.sendMessage("\u00A75Specify the world group and tracking mode: <group> <server|player>.");
            return null;
        }
        return plugin.activeAdminScope(target);
    }

    private String validatedGroup(CommandSender sender, String name) {
        String group = plugin.resolveAdminWorldGroup(name);
        if (group == null) {
            sender.sendMessage("\u00A75Unknown or ambiguous world group. Choose one of: "
                + String.join(", ", plugin.getConfiguredWorldGroupNames()) + ".");
        }
        return group;
    }

    private boolean confirmChange(CommandSender sender, LedgerChange change, boolean confirm, String effect, String operands) {
        String actor = actorKey(sender);
        long now = System.currentTimeMillis();
        pendingChanges.values().removeIf(pending -> now >= pending.expiresAt());
        if (confirm) {
            PendingChange pending = pendingChanges.get(actor);
            if (pending == null || !pending.change().equals(change)) {
                sender.sendMessage("\u00A75No matching preview. Preview the same target and scope first.");
                return false;
            }
            pendingChanges.remove(actor);
            return true;
        }

        pendingChanges.put(actor, new PendingChange(change, now + PREVIEW_TTL_MILLIS));
        sender.sendMessage("\u00A7e" + effect + " for " + prettyTarget(change.target()) + " (" + change.scope().description() + ").");
        String command = "/nexusadmin " + change.action().token() + " " + change.target()
            + (operands.isEmpty() ? "" : " " + operands) + " " + change.scope().arguments() + " confirm";
        sender.sendMessage("\u00A77Confirm within 2 minutes with \u00A7f" + command);
        return false;
    }

    private record LedgerChange(Subcommand action, UUID target, AdminScope scope, String material, int amount) {}

    private record PendingChange(LedgerChange change, long expiresAt) {}

    private boolean handleMerge(CommandSender sender, String[] args) {
        if (args.length >= 4 && "confirm".equals(normalize(args[2]))) {
            return handleMergeConfirm(sender, args);
        }
        return handleMergePreview(sender, args);
    }

    private boolean handleMergePreview(CommandSender sender, String[] args) {
        if (!sender.hasPermission(PERM_MERGE)) {
            sender.sendMessage("\u00A75You don't have permission to do that.");
            return true;
        }
        if (args.length != 2 && args.length != 3) {
            usage(sender, Subcommand.MERGE, "nexusadmin");
            return true;
        }

        UUID targetId = resolveUuid(sender, args[1]);
        if (targetId == null) return true;

        String worldGroup;
        if (args.length == 3) {
            worldGroup = validatedGroup(sender, args[2]);
        } else {
            Player target = plugin.playerIdentities().online(targetId);
            if (target == null || plugin.getConfiguredWorldGroupNames().size() > 1) {
                sender.sendMessage("\u00A75Specify the world group to preview this merge.");
                return true;
            }
            worldGroup = plugin.getWorldGroupName(target);
        }
        if (worldGroup != null) offerMergePreview(sender, targetId, worldGroup);
        return true;
    }

    private boolean handleMergeConfirm(CommandSender sender, String[] args) {
        if (!sender.hasPermission(PERM_MERGE)) {
            sender.sendMessage("\u00A75You don't have permission to do that.");
            return true;
        }
        if (args.length != 5) {
            usage(sender, Subcommand.MERGE, "nexusadmin");
            return true;
        }

        UUID targetId = resolveUuid(sender, args[1]);
        if (targetId == null) return true;

        String group = validatedGroup(sender, args[3]);
        if (group == null) return true;
        pruneMergePreviews();
        String key = mergeKey(sender, targetId, group);
        MergePreview preview = pendingMerges.get(key);
        if (preview == null || !preview.code().equals(args[4])) {
            sender.sendMessage("\u00A75No matching fresh merge preview for world group " + group
                + ". Use the confirmation command from the latest preview.");
            return true;
        }

        // Consume only the exact preview the admin confirmed. A replay cannot confirm a replacement.
        pendingMerges.remove(key);
        int maxSlots = plugin.nodeCapacity().max();
        MergePlan current = buildMergePlan(targetId, group);
        if (maxSlots != preview.maxSlots() || !current.equals(preview.plan())) {
            sender.sendMessage("\u00A7eThe merge contents or slot limit changed. Review the updated result.");
            offerMergePreview(sender, targetId, group);
            return true;
        }

        var result = plugin.getStorageManager().mergeAdminLedger(plugin.getNexusTrackingManager(),
            preview.plan(), adminActor(sender));
        if (result.status() == AdminStatus.STALE) {
            sender.sendMessage("\u00A7eThe ledger changed. Review the updated result.");
            offerMergePreview(sender, targetId, group);
            return true;
        }
        if (!reportAdminStatus(sender, result.status(), mergeScope(group))) return true;

        sender.sendMessage("\u00A7aCloned the server ledger into player mode for \u00A7f" + prettyTarget(targetId)
            + "\u00A77 (" + mergeScope(group) + ")\u00A7a. Changed " + result.deltas().size() + " material types.");
        sendMergeSlots(sender, preview);
        plugin.syncNexusItemsToStoredSlots(targetId, group);
        return true;
    }

    private void offerMergePreview(CommandSender sender, UUID target, String group) {
        pruneMergePreviews();
        String key = mergeKey(sender, target, group);
        if (pendingMerges.remove(key) == null && pendingMerges.size() >= MAX_PENDING_MERGE_PREVIEWS) {
            sender.sendMessage("\u00A75Too many merge previews are pending. Try again after one expires or is confirmed.");
            return;
        }
        int maxSlots = plugin.nodeCapacity().max();
        MergePlan plan = buildMergePlan(target, group);
        if (!reportAdminStatus(sender, plugin.getStorageManager().adminMergeStatus(plan), mergeScope(group))) return;
        if (plan.slots() > maxSlots) {
            sender.sendMessage("\u00A75The merge needs " + plan.slots() + " unlocked Nodes, but the player menu supports "
                + maxSlots + ". Update the setting, reload, and preview the merge again. (" + mergeScope(group) + ")");
            return;
        }

        var preview = new MergePreview(plan, maxSlots, UUID.randomUUID().toString(),
            System.nanoTime() + java.util.concurrent.TimeUnit.MILLISECONDS.toNanos(PREVIEW_TTL_MILLIS));
        pendingMerges.put(key, preview);
        sender.sendMessage("\u00A7dNexus Merge Preview\u00A77: \u00A7f" + prettyTarget(target));
        sender.sendMessage("\u00A77Scope: \u00A7f" + mergeScope(group));
        sender.sendMessage("\u00A77Server material types: \u00A7f" + plan.copied().size()
            + "\u00A77 / Config max Nodes: \u00A7f" + maxSlots);
        sendMergeSlots(sender, preview);

        var deltas = StorageManager.adminDeltas(plan.snapshot().destination().amounts(), plan.destination());
        if (deltas.isEmpty()) sender.sendMessage("\u00A78No changes to stored block counts.");
        int shown = 0;
        for (var entry : deltas.entrySet()) {
            if (shown == 12) {
                sender.sendMessage("\u00A78...and " + (deltas.size() - shown) + " more changes.");
                break;
            }
            int delta = entry.getValue();
            sender.sendMessage((delta > 0 ? "\u00A7a+" : "\u00A75") + delta + " " + entry.getKey());
            shown++;
        }
        sender.sendMessage("\u00A77Confirm within 2 minutes with: \u00A7f/nexusadmin merge "
            + target + " confirm " + group + " " + preview.code());
    }

    private MergePlan buildMergePlan(UUID target, String group) {
        return plugin.getStorageManager().previewAdminMerge(plugin.getNexusTrackingManager(), group, target,
            plugin.nodeCapacity().base(), name -> plugin.isNexusBlockMaterial(Material.matchMaterial(name)),
            name -> plugin.isNexusStorableMaterial(Material.matchMaterial(name)));
    }

    private String mergeScope(String group) {
        return "world group " + group + ", server ledger -> player ledger";
    }

    private void sendMergeSlots(CommandSender sender, MergePreview preview) {
        int previous = plugin.nodeCapacity().unlocked(preview.plan().snapshot().layout().slots());
        sender.sendMessage("\u00A77Unlocked Nodes: \u00A7f" + previous + "\u00A77 -> \u00A7f" + preview.plan().slots());
    }

    private void pruneMergePreviews() {
        long now = System.nanoTime();
        pendingMerges.values().removeIf(preview -> now - preview.expiresAt() >= 0);
    }

    private String actorKey(CommandSender sender) {
        UUID actor = getActorUuid(sender);
        return actor == null ? "console:" + sender.getName() : actor.toString();
    }

    private String mergeKey(CommandSender sender, UUID targetId, String worldGroup) {
        return actorKey(sender) + ":" + targetId + ":" + worldGroup;
    }

    private boolean validateWorldGroupId(CommandSender sender, String id) {
        if (NexusConfiguration.isValidWorldGroupId(id)) return true;
        sender.sendMessage("\u00A75Invalid world group ID. Use letters, digits, underscores or hyphens.");
        return false;
    }

    private String requireWorldGroup(CommandSender sender, String id) {
        if (!validateWorldGroupId(sender, id)) return null;
        String group = plugin.resolveAdminWorldGroup(id);
        if (group == null) sender.sendMessage("\u00A75Unknown Multidimensional Nexus: " + id + ".");
        return group;
    }

    private List<String> configuredWorldGroupNames() {
        List<String> groups = new ArrayList<>(plugin.getConfiguredWorldGroupNames());
        groups.sort(String.CASE_INSENSITIVE_ORDER);
        return groups;
    }

    private UUID resolveUuid(CommandSender sender, String input) {
        PlayerIdentities.Match match = plugin.playerIdentities().resolve(input);
        if (match.id() == null) {
            sender.sendMessage(match.ambiguous() ? "\u00A75That player name is ambiguous. Use the player's UUID."
                : "\u00A75Could not resolve player/uuid. Use an exact known name or UUID.");
        }
        return match.id();
    }

    private String prettyTarget(UUID uuid) {
        return plugin.playerIdentities().name(uuid);
    }

    private UUID getActorUuid(CommandSender sender) {
        if (sender instanceof Player) {
            return ((Player) sender).getUniqueId();
        }
        return null;
    }

    private boolean hasReloadPermission(CommandSender sender) {
        if (sender == null) return false;
        try {
            return sender.hasPermission(PERM_RELOAD)
                || sender.hasPermission(PERM_RELOAD_ALIAS);
        } catch (Throwable ignored) {
            return false;
        }
    }

    @Override
    public List<String> onTabComplete(CommandSender sender, Command command, String alias, String[] args) {
        if (args == null || args.length == 0) return List.of();
        if (args.length == 1) return CommandSyntax.complete(Subcommand.values(), sub -> canUse(sender, sub), args[0]);

        Subcommand sub = CommandSyntax.find(Subcommand.values(), args[0]);
        if (sub == null || !canUse(sender, sub)) return List.of();
        return switch (sub) {
            case WORLD_GROUP -> completeWorldGroup(args);
            case INSPECT -> args.length == 2 ? plugin.playerIdentities().completeOnline(args[1])
                : completeScope(args, 2, false);
            case RESET -> args.length == 2 ? plugin.playerIdentities().completeOnline(args[1])
                : completeScope(args, 2, true);
            case RESET_DATABASE -> args.length == 2 ? filterPrefix(DATABASE_RESET_ACTIONS, args[1]) : List.of();
            case MERGE -> completeMerge(args);
            case SET, ADD -> switch (args.length) {
                case 2 -> plugin.playerIdentities().completeOnline(args[1]);
                case 3 -> completeStorableMaterials(args[2]);
                default -> completeScope(args, 4, true);
            };
            case RELOAD -> List.of();
        };
    }

    private List<String> completeWorldGroup(String[] args) {
        if (args.length == 2) return CommandSyntax.complete(WorldGroupAction.values(), action -> true, args[1]);
        WorldGroupAction action = CommandSyntax.find(WorldGroupAction.values(), args[1]);
        if (action == null) return List.of();
        return switch (action) {
            case SHOW, DEFAULT, DELETE -> args.length == 3 ? filterPrefix(configuredWorldGroupNames(), args[2]) : List.of();
            case SETGROUP -> switch (args.length) {
                case 3 -> completeWorldGroupWorldNames(args[2]);
                case 4 -> filterPrefix(configuredWorldGroupNames(), args[3]);
                default -> List.of();
            };
            case CLEARWORLD -> args.length == 3 ? completeWorldGroupWorldNames(args[2]) : List.of();
            case ALLOW -> switch (args.length) {
                case 3 -> filterPrefix(configuredWorldGroupNames(), args[2]);
                case 4 -> filterPrefix(plugin.getKnownWorldGroupFeatures(), args[3]);
                case 5 -> filterPrefix(List.of("true", "false"), args[4]);
                default -> List.of();
            };
            case LIST, CREATE -> List.of();
        };
    }

    private List<String> completeMerge(String[] args) {
        if (args.length == 2) return plugin.playerIdentities().completeOnline(args[1]);
        if (args.length == 3) {
            List<String> choices = new ArrayList<>(configuredWorldGroupNames());
            choices.add("confirm");
            return filterPrefix(choices, args[2]);
        }
        if (args.length == 4 && "confirm".equals(normalize(args[2]))) {
            return filterPrefix(configuredWorldGroupNames(), args[3]);
        }
        return List.of();
    }

    private List<String> completeScope(String[] args, int index, boolean mutation) {
        if (args.length == index + 1) return filterPrefix(configuredWorldGroupNames(), args[index]);
        if (args.length == index + 2) return filterPrefix(List.of("server", "player"), args[index + 1]);
        if (mutation && args.length == index + 3) return filterPrefix(List.of("confirm"), args[index + 2]);
        return List.of();
    }

    private List<String> completeStorableMaterials(String prefix) {
        List<String> out = new ArrayList<>();
        for (Material material : Material.values()) {
            if (!plugin.isNexusBlockMaterial(material)) continue;
            out.add(material.name());
        }
        return filterPrefix(out, prefix);
    }

    private List<String> completeWorldGroupWorldNames(String prefix) {
        java.util.LinkedHashSet<String> out = new java.util.LinkedHashSet<>();
        try {
            for (org.bukkit.World world : Bukkit.getWorlds()) {
                if (world == null || world.getName() == null || world.getName().isEmpty()) continue;
                out.add(world.getName());
            }
        } catch (Throwable ignored) {
        }
        for (String worldGroup : plugin.getConfiguredWorldGroupNames()) {
            out.addAll(plugin.getWorldsForWorldGroup(worldGroup));
        }
        return filterPrefix(new ArrayList<>(out), prefix);
    }

    private record MergePreview(MergePlan plan, int maxSlots, String code, long expiresAt) {}
}
