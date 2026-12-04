package com.example.blocknexus;

import com.example.blocknexus.NexusPlugin.AdminScope;
import com.example.blocknexus.NexusTrackingManager.TrackingMode;
import com.example.blocknexus.StorageManager.AdminActor;
import com.example.blocknexus.StorageManager.AdminStatus;
import com.example.blocknexus.StorageManager.MergePlan;
import org.bukkit.Bukkit;
import org.bukkit.Material;
import org.bukkit.OfflinePlayer;
import org.bukkit.command.Command;
import org.bukkit.command.CommandSender;
import org.bukkit.command.TabExecutor;
import org.bukkit.configuration.InvalidConfigurationException;
import org.bukkit.entity.Player;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;

public class NexusAdminCommand implements TabExecutor {
    private static final String PERM_INSPECT = "blocknexus.admin.inspect";
    private static final String PERM_ADJUST = "blocknexus.admin.adjust";
    private static final String PERM_RESET = "blocknexus.admin.reset";
    private static final String PERM_RESET_DATABASE = "blocknexus.admin.reset-database";
    private static final String PERM_RELOAD = "blocknexus.admin.reload";
    private static final String PERM_MERGE = "blocknexus.admin.merge";
    private static final String PERM_WORLD_GROUPS = "blocknexus.admin.world-groups";
    private static final String PERM_RELOAD_ALIAS = "blocknexus.reload";
    private static final String PERM_LEGACY_RELOAD_ALIAS = "blocknexus.reload";
    private static final long PREVIEW_TTL_MILLIS = 120_000L;
    private static final int MAX_PENDING_MERGE_PREVIEWS = 128;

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

    @Override
    public boolean onCommand(CommandSender sender, Command command, String label, String[] args) {
        if (args == null || args.length == 0) {
            sendUsage(sender);
            return true;
        }

        String sub = String.valueOf(args[0]).toLowerCase(Locale.ROOT);

        switch (sub) {
            case "reload":
                return handleReload(sender);
            case "inspect":
            case "open":
                return handleInspect(sender, args);
            case "set":
                return handleAdjustment(sender, args, LedgerAction.SET);
            case "add":
                return handleAdjustment(sender, args, LedgerAction.ADD);
            case "reset":
                return handleReset(sender, args);
            case "reset-database":
                return handleDatabaseReset(sender, args);
            case "merge":
                return handleMerge(sender, args);
            case "world-group":
            case "world-groups":
                return handleWorldGroup(sender, args);
            default:
                sendUsage(sender);
                return true;
        }
    }

    private void sendUsage(CommandSender sender) {
        sender.sendMessage("\u00A7dNexusAdmin\u00A77 usage:");
        sender.sendMessage("\u00A77- /nexusadmin reload");
        sender.sendMessage("\u00A77- /nexusadmin inspect <player|uuid> [<group> <server|player>]");
        sender.sendMessage("\u00A77- /nexusadmin set <player|uuid> <material> <amount> [<group> <server|player>] [confirm]");
        sender.sendMessage("\u00A77- /nexusadmin add <player|uuid> <material> <delta> [<group> <server|player>] [confirm]");
        sender.sendMessage("\u00A77- /nexusadmin reset <player|uuid> [<group> <server|player>] [confirm]");
        if (sender.hasPermission(PERM_RESET_DATABASE)) {
            sender.sendMessage("\u00A77- /nexusadmin reset-database [confirm|cancel]");
        }
        sender.sendMessage("\u00A77- /nexusadmin merge <player|uuid> [group]");
        sender.sendMessage("\u00A77- /nexusadmin merge <player|uuid> confirm <group> <code>");
        sender.sendMessage("\u00A77- /nexusadmin world-group <list|show|create|delete|default|setgroup|clearworld|allow> ...");
    }

    private void sendWorldGroupUsage(CommandSender sender) {
        sender.sendMessage("\u00A7dMultidimensional Nexus\u00A77 usage:");
        sender.sendMessage("\u00A77- /nexusadmin world-group list");
        sender.sendMessage("\u00A77- /nexusadmin world-group show <group>");
        sender.sendMessage("\u00A77- /nexusadmin world-group create <group>");
        sender.sendMessage("\u00A77- /nexusadmin world-group delete <group>");
        sender.sendMessage("\u00A77- /nexusadmin world-group default <group>");
        sender.sendMessage("\u00A77- /nexusadmin world-group setgroup <world> <group>");
        sender.sendMessage("\u00A77- /nexusadmin world-group clearworld <world>");
        sender.sendMessage("\u00A77- /nexusadmin world-group allow <group> <use|place|autodeposit|cull|leaderboard|upgrade|upgrade-diamond> <true|false>");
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
            sender.sendMessage("\u00A75Usage: /nexusadmin inspect <player|uuid> [<group> <server|player>]");
            return true;
        }

        Player viewer = (Player) sender;
        UUID targetId = resolveUuid(args[1]);
        if (targetId == null) {
            sender.sendMessage("\u00A75Could not resolve player/uuid.");
            return true;
        }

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

        String action = args.length == 2 ? args[1].toLowerCase(Locale.ROOT) : "";
        boolean confirm = "confirm".equals(action);
        if (!confirm && !"cancel".equals(action)) {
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

        if (args.length < 2) {
            sendWorldGroupUsage(sender);
            return true;
        }

        String action = String.valueOf(args[1]).toLowerCase(Locale.ROOT);
        switch (action) {
            case "list":
                sendWorldGroupList(sender);
                return true;
            case "show":
                if (args.length < 3) {
                    sender.sendMessage("\u00A75Usage: /nexusadmin world-group show <group>");
                    return true;
                }
                String shownGroup = requireWorldGroup(sender, args[2]);
                if (shownGroup != null) sendWorldGroupDetails(sender, shownGroup);
                return true;
            case "create":
                if (args.length < 3) {
                    sender.sendMessage("\u00A75Usage: /nexusadmin world-group create <group>");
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
            case "delete":
                if (args.length < 3) {
                    sender.sendMessage("\u00A75Usage: /nexusadmin world-group delete <group>");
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
            case "default":
                if (args.length < 3) {
                    sender.sendMessage("\u00A75Usage: /nexusadmin world-group default <group>");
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
            case "setgroup":
            case "setworld":
                if (args.length < 4) {
                    sender.sendMessage("\u00A75Usage: /nexusadmin world-group setgroup <world> <group>");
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
            case "clearworld":
                if (args.length < 3) {
                    sender.sendMessage("\u00A75Usage: /nexusadmin world-group clearworld <world>");
                    return true;
                }
                String clearedWorld = args[2].trim();
                if (!plugin.clearWorldFromWorldGroups(clearedWorld)) {
                    sender.sendMessage("\u00A75Failed to update world-groups.yml.");
                    return true;
                }
                sender.sendMessage("\u00A7aWorld \u00A7f" + clearedWorld + "\u00A7a now uses automatic world grouping.");
                return true;
            case "allow":
                if (args.length < 5) {
                    sender.sendMessage("\u00A75Usage: /nexusadmin world-group allow <group> <use|place|autodeposit|cull|leaderboard|upgrade|upgrade-diamond> <true|false>");
                    return true;
                }

                String allowWorldGroup = requireWorldGroup(sender, args[2]);
                if (allowWorldGroup == null) return true;
                String feature = String.valueOf(args[3]).toLowerCase(Locale.ROOT);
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
            default:
                sendWorldGroupUsage(sender);
                return true;
        }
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
        String normalized = value.trim().toLowerCase(Locale.ROOT);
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

    private boolean handleAdjustment(CommandSender sender, String[] args, LedgerAction action) {
        if (!sender.hasPermission(PERM_ADJUST)) {
            sender.sendMessage("\u00A75You don't have permission to do that.");
            return true;
        }

        String subcommand = action.name().toLowerCase(Locale.ROOT);
        if (!validScopeArguments(args, 4)) {
            sender.sendMessage("\u00A75Usage: /nexusadmin " + subcommand
                + " <player|uuid> <material> <" + (action == LedgerAction.SET ? "amount" : "delta")
                + "> [<group> <server|player>] [confirm]");
            return true;
        }
        UUID targetId = resolveUuid(args[1]);
        if (targetId == null) {
            sender.sendMessage("\u00A75Could not resolve player/uuid.");
            return true;
        }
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
        boolean destructive = action == LedgerAction.SET ? Math.max(0, amount) < previous : amount < 0;
        if (destructive || confirm) {
            LedgerChange change = new LedgerChange(action, targetId, scope, name, amount);
            String effect = (action == LedgerAction.SET ? "Set " + name + " to " + Math.max(0, amount)
                : "Adjust " + name + " by " + amount);
            if (!confirmChange(sender, change, confirm, effect, name + " " + amount)) return true;
        }

        var result = storage.adjustAdminAmount(scope, targetId, name, amount, action == LedgerAction.ADD,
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
            sender.sendMessage("\u00A75Usage: /nexusadmin reset <player|uuid> [<group> <server|player>] [confirm]");
            return true;
        }
        UUID targetId = resolveUuid(args[1]);
        if (targetId == null) {
            sender.sendMessage("\u00A75Could not resolve player/uuid.");
            return true;
        }
        AdminScope scope = resolveScope(sender, targetId, args, 2, true);
        if (scope == null) return true;

        StorageManager storage = plugin.getStorageManager();
        if (!reportAdminStatus(sender, storage.adminEditStatus(scope, targetId, null), scope.description())) return true;
        LedgerChange change = new LedgerChange(LedgerAction.RESET, targetId, scope, null, 0);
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
            || (args.length == scopeIndex + 3 && "confirm".equalsIgnoreCase(args[scopeIndex + 2]));
    }

    private AdminScope resolveScope(CommandSender sender, UUID targetId, String[] args, int scopeIndex, boolean mutation) {
        if (args.length > scopeIndex) {
            String group = validatedGroup(sender, args[scopeIndex]);
            if (group == null) return null;
            TrackingMode mode = switch (args[scopeIndex + 1].toLowerCase(Locale.ROOT)) {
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
        Player target = Bukkit.getPlayer(targetId);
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
        String command = "/nexusadmin " + change.action().name().toLowerCase(Locale.ROOT) + " " + change.target()
            + (operands.isEmpty() ? "" : " " + operands) + " " + change.scope().arguments() + " confirm";
        sender.sendMessage("\u00A77Confirm within 2 minutes with \u00A7f" + command);
        return false;
    }

    private enum LedgerAction { SET, ADD, RESET }

    private record LedgerChange(LedgerAction action, UUID target, AdminScope scope, String material, int amount) {}

    private record PendingChange(LedgerChange change, long expiresAt) {}

    private boolean handleMerge(CommandSender sender, String[] args) {
        if (args.length >= 4 && "confirm".equalsIgnoreCase(args[2])) {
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
            sender.sendMessage("\u00A75Usage: /nexusadmin merge <player|uuid> [group]");
            return true;
        }

        UUID targetId = resolveUuid(args[1]);
        if (targetId == null) {
            sender.sendMessage("\u00A75Could not resolve player/uuid.");
            return true;
        }

        String worldGroup;
        if (args.length == 3) {
            worldGroup = validatedGroup(sender, args[2]);
        } else {
            Player target = Bukkit.getPlayer(targetId);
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
            sender.sendMessage("\u00A75Usage: /nexusadmin merge <player|uuid> confirm <group> <code>");
            return true;
        }

        UUID targetId = resolveUuid(args[1]);
        if (targetId == null) {
            sender.sendMessage("\u00A75Could not resolve player/uuid.");
            return true;
        }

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
        if (NexusPlugin.isValidWorldGroupId(id)) return true;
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

    private UUID resolveUuid(String input) {
        if (input == null || input.isBlank()) return null;
        try {
            UUID uuid = UUID.fromString(input);
            return uuid.toString().equalsIgnoreCase(input) ? uuid : null;
        } catch (IllegalArgumentException ignored) {
        }

        Player online = Bukkit.getPlayerExact(input);
        if (online != null) return online.getUniqueId();

        // Prefer cached offline players (avoids generating new UUIDs for unknown names).
        try {
            java.lang.reflect.Method m = Bukkit.class.getMethod("getOfflinePlayerIfCached", String.class);
            Object o = m.invoke(null, input);
            if (o instanceof OfflinePlayer) {
                OfflinePlayer cached = (OfflinePlayer) o;
                if (cached.getUniqueId() != null) return cached.getUniqueId();
            }
        } catch (Throwable ignored) {
        }

        try {
            OfflinePlayer off = Bukkit.getOfflinePlayer(input);
            if (off != null && (off.isOnline() || off.hasPlayedBefore()) && off.getUniqueId() != null) return off.getUniqueId();
        } catch (Throwable ignored) {
        }

        return null;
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

        return uuid == null ? null : uuid.toString();
    }

    private String prettyTarget(UUID uuid) {
        String name = resolveName(uuid);
        return name == null ? String.valueOf(uuid) : name;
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
                || sender.hasPermission(PERM_RELOAD_ALIAS)
                || sender.hasPermission(PERM_LEGACY_RELOAD_ALIAS);
        } catch (Throwable ignored) {
            return false;
        }
    }

    @Override
    public List<String> onTabComplete(CommandSender sender, Command command, String alias, String[] args) {
        if (args == null || args.length == 0) return Collections.emptyList();

        if (args.length == 1) {
            List<String> out = new ArrayList<>();
            if (hasReloadPermission(sender)) {
                out.add("reload");
            }
            if (sender instanceof Player && sender.hasPermission(PERM_INSPECT)) {
                out.add("inspect");
                out.add("open");
            }
            if (sender.hasPermission(PERM_ADJUST)) {
                out.add("set");
                out.add("add");
            }
            if (sender.hasPermission(PERM_RESET)) {
                out.add("reset");
            }
            if (sender.hasPermission(PERM_RESET_DATABASE)) {
                out.add("reset-database");
            }
            if (sender.hasPermission(PERM_MERGE)) {
                out.add("merge");
            }
            if (sender.hasPermission(PERM_WORLD_GROUPS)) {
                out.add("world-group");
            }
            return filterPrefix(out, args[0]);
        }

        String sub = String.valueOf(args[0]).toLowerCase(Locale.ROOT);
        if (("world-group".equals(sub) || "world-groups".equals(sub)) && sender.hasPermission(PERM_WORLD_GROUPS)) {
            if (args.length == 2) {
                List<String> out = new ArrayList<>();
                out.add("list");
                out.add("show");
                out.add("create");
                out.add("delete");
                out.add("default");
                out.add("setgroup");
                out.add("clearworld");
                out.add("allow");
                return filterPrefix(out, args[1]);
            }

            String action = String.valueOf(args[1]).toLowerCase(Locale.ROOT);
            if (("show".equals(action) || "default".equals(action) || "delete".equals(action)) && args.length == 3) {
                return filterPrefix(configuredWorldGroupNames(), args[2]);
            }
            if ("setgroup".equals(action) || "setworld".equals(action)) {
                if (args.length == 3) {
                    return completeWorldGroupWorldNames(args[2]);
                }
                if (args.length == 4) {
                    return filterPrefix(configuredWorldGroupNames(), args[3]);
                }
            }
            if ("clearworld".equals(action) && args.length == 3) {
                return completeWorldGroupWorldNames(args[2]);
            }
            if ("allow".equals(action)) {
                if (args.length == 3) {
                    return filterPrefix(configuredWorldGroupNames(), args[2]);
                }
                if (args.length == 4) {
                    return filterPrefix(plugin.getKnownWorldGroupFeatures(), args[3]);
                }
                if (args.length == 5) {
                    return filterPrefix(java.util.Arrays.asList("true", "false"), args[4]);
                }
            }
        }
        if (("inspect".equals(sub) || "open".equals(sub)) && args.length == 2
            && sender instanceof Player && sender.hasPermission(PERM_INSPECT)) {
            return completeOnlinePlayers(args[1]);
        }
        if (("inspect".equals(sub) || "open".equals(sub)) && sender instanceof Player && sender.hasPermission(PERM_INSPECT)) {
            return completeScope(args, 2, false);
        }
        if ("reset".equals(sub) && sender.hasPermission(PERM_RESET)) {
            if (args.length == 2) return completeOnlinePlayers(args[1]);
            return completeScope(args, 2, true);
        }
        if ("reset-database".equals(sub) && args.length == 2 && sender.hasPermission(PERM_RESET_DATABASE)) {
            return filterPrefix(List.of("confirm", "cancel"), args[1]);
        }
        if ("merge".equals(sub) && args.length == 2 && sender.hasPermission(PERM_MERGE)) {
            return completeOnlinePlayers(args[1]);
        }
        if ("merge".equals(sub) && args.length == 3 && sender.hasPermission(PERM_MERGE)) {
            List<String> out = new ArrayList<>();
            out.add("confirm");
            out.addAll(configuredWorldGroupNames());
            return filterPrefix(out, args[2]);
        }
        if ("merge".equals(sub) && args.length == 4 && sender.hasPermission(PERM_MERGE) && "confirm".equalsIgnoreCase(args[2])) {
            return filterPrefix(configuredWorldGroupNames(), args[3]);
        }
        if (("set".equals(sub) || "add".equals(sub)) && sender.hasPermission(PERM_ADJUST)) {
            if (args.length == 2) {
                return completeOnlinePlayers(args[1]);
            }
            if (args.length == 3) {
                return completeStorableMaterials(args[2]);
            }
            return completeScope(args, 4, true);
        }

        return Collections.emptyList();
    }

    private List<String> completeScope(String[] args, int index, boolean mutation) {
        if (args.length == index + 1) return filterPrefix(configuredWorldGroupNames(), args[index]);
        if (args.length == index + 2) return filterPrefix(List.of("server", "player"), args[index + 1]);
        if (mutation && args.length == index + 3) return filterPrefix(List.of("confirm"), args[index + 2]);
        return List.of();
    }

    private List<String> completeOnlinePlayers(String prefix) {
        List<String> out = new ArrayList<>();
        for (Player player : Bukkit.getOnlinePlayers()) {
            if (player == null) continue;
            String name = player.getName();
            if (name == null || name.isEmpty()) continue;
            out.add(name);
        }
        return filterPrefix(out, prefix);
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

    private List<String> filterPrefix(List<String> values, String prefix) {
        if (values == null || values.isEmpty()) return Collections.emptyList();

        String needle = prefix == null ? "" : prefix.toLowerCase(Locale.ROOT);
        List<String> out = new ArrayList<>();
        for (String value : values) {
            if (value == null) continue;
            if (needle.isEmpty() || value.toLowerCase(Locale.ROOT).startsWith(needle)) {
                out.add(value);
            }
        }
        out.sort(String.CASE_INSENSITIVE_ORDER);
        return out;
    }

    private record MergePreview(MergePlan plan, int maxSlots, String code, long expiresAt) {}
}
