package com.example.blocknexus;

import org.bukkit.Bukkit;
import org.bukkit.Material;
import org.bukkit.OfflinePlayer;
import org.bukkit.command.*;
import org.bukkit.entity.Player;
import org.bukkit.inventory.ItemStack;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.logging.Level;

public class NexusCommand implements TabExecutor {
    private static final String PERM_GIVE_SELF = "blocknexus.admin.give.self";
    private static final String PERM_GIVE_OTHERS = "blocknexus.admin.give.others";
    private static final String PERM_LEADERBOARD = "blocknexus.leaderboard";
    private static final String PERM_CULL = "blocknexus.cull";
    private static final String PERM_SOUND = "blocknexus.use";
    @Override
    public boolean onCommand(CommandSender sender, Command command, String label, String[] args) {
        if (args.length <= 0) {
            sender.sendMessage("\u00A7dBlock Nexus\u00A77: /nexus give [player] | /nexus leaderboard [lifetime] | /nexus cull [on|off|status] | /nexus sound [on|off|status] | /nexus recover [material]");
            return true;
        }

        String sub = args[0] == null ? "" : args[0].toLowerCase();

        if ("give".equals(sub)) {
            return handleGive(sender, args);
        }

        if ("leaderboard".equals(sub)) {
            return handleLeaderboard(sender, args);
        }

        if ("cull".equals(sub)) {
            return handleCull(sender, args);
        }

        if ("sound".equals(sub) || "sounds".equals(sub)) {
            return handleSound(sender, args);
        }

        if ("recover".equals(sub)) {
            return handleRecover(sender, args);
        }

        sender.sendMessage("\u00A75Unknown command. Use /nexus to see available commands.");
        return true;
    }

    private boolean handleRecover(CommandSender sender, String[] args) {
        NexusPlugin plugin = NexusPlugin.getInstance();
        if (!(sender instanceof Player player) || !player.hasPermission("blocknexus.use")
            || !plugin.isWorldGroupUseAllowed(player)) {
            sender.sendMessage("\u00A75You cannot access the Nexus here.");
            return true;
        }

        if (args.length == 1) {
            showRecovery(player, plugin);
            return true;
        }

        Material material = args.length == 2 ? Material.matchMaterial(args[1]) : null;
        if (!isRecoverableMaterial(material)) {
            sender.sendMessage("\u00A75Use /nexus recover to list recoverable materials.");
            return true;
        }

        UUID id = player.getUniqueId();
        var scope = new NexusPlugin.AdminScope(plugin.getWorldGroupName(id), plugin.getNexusTrackingManager().getTrackingMode());
        if (plugin.isNexusStorableMaterial(material)
            && plugin.getNexusTrackingManager().hasVisibleBinding(scope, id, plugin.getStorageManager(), material)) {
            sender.sendMessage("\u00A77Withdraw " + NexusGUI.prettyName(material) + " from its node in the Nexus menu.");
            return true;
        }
        plugin.settleBinUse(player, material);
        int stored = plugin.getStorageManager().getBinAmount(id, material.name());
        if (stored <= 0) {
            sender.sendMessage("\u00A77You have no stored " + NexusGUI.prettyName(material) + " in this Nexus.");
            return true;
        }
        var result = plugin.getNexusGUI().withdraw(player, material, stored);
        if (result.accepted() > 0) {
            sender.sendMessage("\u00A77Recovered " + result.accepted() + " × " + NexusGUI.prettyName(material) + ".");
        } else if (!result.unavailableNow()) {
            sender.sendMessage("\u00A77Make room in your inventory to recover this balance.");
        }
        return true;
    }

    private static boolean isRecoverableMaterial(Material material) {
        return material != null && !material.isLegacy() && !material.isAir() && material.isItem();
    }

    static List<String> recoveryMaterials(Player player, NexusPlugin plugin) {
        UUID id = player.getUniqueId();
        var storage = plugin.getStorageManager();
        var tracking = plugin.getNexusTrackingManager();
        var scope = new NexusPlugin.AdminScope(plugin.getWorldGroupName(id), tracking.getTrackingMode());
        return tracking.protectedMaterials(storage, scope, id).stream().sorted()
            .filter(name -> {
                Material material = Material.matchMaterial(name);
                return isRecoverableMaterial(material)
                    && storage.getBinAmount(id, name) > 0
                    && (!plugin.isNexusStorableMaterial(material) || !tracking.hasVisibleBinding(scope, id, storage, material));
            }).toList();
    }

    static void showRecovery(Player player, NexusPlugin plugin) {
        List<String> materials = recoveryMaterials(player, plugin);
        if (materials.isEmpty()) {
            player.sendMessage("\u00A77No hidden stock is available to recover in this Nexus.");
            return;
        }
        player.sendMessage("\u00A77Use /nexus recover <material> to withdraw hidden stock.");
        player.sendMessage("\u00A77Available: \u00A7f" + String.join(", ", materials));
    }

    private boolean handleSound(CommandSender sender, String[] args) {
        if (!(sender instanceof Player player)) {
            sender.sendMessage("\u00A75This command must be run by a player.");
            return true;
        }
        if (!sender.hasPermission(PERM_SOUND)) {
            sender.sendMessage("\u00A75You do not have permission to tune the Nexus.");
            return true;
        }

        NexusPlugin plugin = NexusPlugin.getInstance();
        if (plugin == null || plugin.getStorageManager() == null) {
            sender.sendMessage("\u00A75The Nexus ledger is not ready.");
            return true;
        }

        boolean current = plugin.getStorageManager().isSoundEffectsEnabled(player.getUniqueId());
        String mode = args.length >= 2 && args[1] != null ? args[1].toLowerCase(java.util.Locale.ROOT) : "";

        if ("status".equals(mode)) {
            sendSoundStatus(player, current);
            return true;
        }

        boolean next;
        if ("on".equals(mode) || "enable".equals(mode) || "enabled".equals(mode)) {
            next = true;
        } else if ("off".equals(mode) || "disable".equals(mode) || "disabled".equals(mode)) {
            next = false;
        } else if (mode.isEmpty()) {
            next = !current;
        } else {
            sender.sendMessage("\u00A75Usage: /nexus sound [on|off|status]");
            return true;
        }

        plugin.getStorageManager().setSoundEffectsEnabled(player.getUniqueId(), next);
        sendSoundStatus(player, next);
        return true;
    }

    private void sendSoundStatus(Player player, boolean enabled) {
        if (enabled) {
            player.sendMessage("\u00A7aThe Nexus hums again. Its sounds are enabled.");
        } else {
            player.sendMessage("\u00A75The Nexus falls silent. Its sounds are disabled.");
        }
        player.sendMessage("\u00A78Use /nexus sound to toggle this at any time.");
    }

    private boolean handleCull(CommandSender sender, String[] args) {
        if (!(sender instanceof Player player)) {
            sender.sendMessage("\u00A75This command must be run by a player.");
            return true;
        }
        if (!sender.hasPermission(PERM_CULL)) {
            sender.sendMessage("\u00A75You do not have permission to cull excess blocks.");
            return true;
        }

        NexusPlugin plugin = NexusPlugin.getInstance();
        if (plugin == null || plugin.getStorageManager() == null) {
            sender.sendMessage("\u00A75The Nexus ledger is not ready.");
            return true;
        }

        int max = plugin.getNexusItemMax();
        if (max <= 0) {
            player.sendMessage("\u00A78The Nexus is endless. There is nothing to cull.");
            return true;
        }
        if (!plugin.isWorldGroupCullAllowed(player)) {
            player.sendMessage("\u00A75The Nexus will not cull blocks in this world group.");
            return true;
        }

        boolean current = plugin.getStorageManager().isCullOverflowEnabled(player.getUniqueId());
        String mode = args.length >= 2 && args[1] != null ? args[1].toLowerCase(java.util.Locale.ROOT) : "";

        if ("status".equals(mode)) {
            sendCullStatus(player, current);
            return true;
        }

        boolean next;
        if ("on".equals(mode) || "enable".equals(mode) || "enabled".equals(mode)) {
            next = true;
        } else if ("off".equals(mode) || "disable".equals(mode) || "disabled".equals(mode)) {
            next = false;
        } else if (mode.isEmpty()) {
            next = !current;
        } else {
            sender.sendMessage("\u00A75Usage: /nexus cull [on|off|status]");
            return true;
        }

        plugin.getStorageManager().setCullOverflowEnabled(player.getUniqueId(), next);
        sendCullStatus(player, next);
        return true;
    }

    private void sendCullStatus(Player player, boolean enabled) {
        NexusPlugin plugin = NexusPlugin.getInstance();
        int max = plugin == null ? -1 : plugin.getNexusItemMax();
        if (enabled) {
            player.sendMessage("\u00A7aThe Nexus will release excess blocks beyond a full Node.");
        } else {
            player.sendMessage("\u00A75The Nexus will not release excess blocks; what cannot be remembered remains with you.");
        }
        player.sendMessage("\u00A78Current Node limit: " + max + " blocks per material.");
    }

    private boolean handleLeaderboard(CommandSender sender, String[] args) {
        if (!sender.hasPermission(PERM_LEADERBOARD)) {
            sender.sendMessage("\u00A75You do not have permission to view the leaderboard.");
            return true;
        }

        NexusPlugin plugin = NexusPlugin.getInstance();
        if (sender instanceof Player player && !plugin.isWorldGroupLeaderboardAllowed(player)) {
            sender.sendMessage("\u00A75The Nexus's ledger cannot be read in this world group.");
            return true;
        }

        boolean lifetime = args.length == 2 && "lifetime".equalsIgnoreCase(args[1]);
        if (args.length > 1 && !lifetime) {
            sender.sendMessage("Usage: /nexus leaderboard [lifetime]");
            return true;
        }

        StorageManager storage = plugin.getStorageManager();
        if (lifetime) {
            showLeaderboard(sender, storage.getTopLifetimeDeposits(10), "Lifetime Deposits");
        } else {
            storage.getTopTotals(10).whenCompleteAsync((totals, failure) -> {
                if (sender instanceof Player player && (!player.isOnline()
                    || !player.hasPermission(PERM_LEADERBOARD) || !plugin.isWorldGroupLeaderboardAllowed(player))) return;
                if (failure != null) {
                    plugin.getLogger().log(Level.WARNING, "Could not read Nexus current balances", failure);
                    sender.sendMessage("\u00A75The Nexus's current balances are unavailable.");
                    return;
                }
                showLeaderboard(sender, totals, "Current Net Balance");
            }, task -> Bukkit.getScheduler().runTask(plugin, task));
        }
        return true;
    }

    private void showLeaderboard(CommandSender sender, List<Map.Entry<UUID, Long>> sorted, String title) {
        sender.sendMessage("\u00A76\u00A7l--- Nexus Ledger (" + title + ") ---");
        if (sorted.isEmpty()) {
            sender.sendMessage("\u00A77The ledger is blank.");
            return;
        }

        for (int i = 0; i < sorted.size(); i++) {
            var entry = sorted.get(i);
            UUID uuid = entry.getKey();
            long total = entry.getValue();

            OfflinePlayer player = Bukkit.getOfflinePlayer(uuid);
            String name = player.getName() != null ? player.getName() : uuid.toString();
            sender.sendMessage("\u00A7e#" + (i + 1) + " \u00A7a" + name + " \u00A77- \u00A7b" + total);
        }
    }

    private boolean handleGive(CommandSender sender, String[] args) {
        Player target = null;

        // /nexus give -> self (players only)
        if (args.length < 2) {
            if (!(sender instanceof Player)) {
                sender.sendMessage("\u00A75Console must specify a player: /nexus give <player>");
                return true;
            }
            if (!sender.hasPermission(PERM_GIVE_SELF)) {
                sender.sendMessage("\u00A75You don't have permission to do that.");
                return true;
            }
            target = (Player) sender;
        } else {
            // /nexus give <player>
            if (!sender.hasPermission(PERM_GIVE_OTHERS)) {
                sender.sendMessage("\u00A75You don't have permission to do that.");
                return true;
            }

            String name = args[1];
            if (name == null || name.isEmpty()) {
                sender.sendMessage("\u00A75Usage: /nexus give <player>");
                return true;
            }
            target = Bukkit.getPlayerExact(name);
            if (target == null) {
                target = Bukkit.getPlayer(name);
            }
            if (target == null || !target.isOnline()) {
                sender.sendMessage("\u00A75That player is not online.");
                return true;
            }
        }

        // Don't spam duplicates: only block if they already have a normal nexus.
        try {
            for (ItemStack stack : target.getInventory().getContents()) {
                if (!NexusItem.isNexusItem(stack)) continue;
                sender.sendMessage("\u00A7e" + target.getName() + " already carries a \u00A75Block Nexus\u00A7e.");
                return true;
            }
        } catch (Throwable ignored) {
        }

        ItemStack nexus = createNexusFor(target.getUniqueId());

        try {
            java.util.Map<Integer, ItemStack> leftover = target.getInventory().addItem(nexus);
            if (!leftover.isEmpty()) {
                // If inventory is full, drop it at their feet.
                for (ItemStack rem : leftover.values()) {
                    if (rem == null) continue;
                    target.getWorld().dropItemNaturally(target.getLocation(), rem);
                }
            }
        } catch (Throwable ignored) {
            // Last resort: drop it.
            try {
                target.getWorld().dropItemNaturally(target.getLocation(), nexus);
            } catch (Throwable ignored2) {
            }
        }

        target.sendMessage("\u00A7aYou received the \u00A75Block Nexus\u00A7a.");
        target.sendMessage("\u00A77Its nodes listen where the End begins.");
        target.sendMessage("\u00A78\u00A7oShift-left-click to open.");

        if (sender instanceof Player) {
            if (((Player) sender).getUniqueId().equals(target.getUniqueId())) {
                sender.sendMessage("\u00A7aNexus given.");
            } else {
                sender.sendMessage("\u00A7aGave a Nexus to \u00A7f" + target.getName() + "\u00A7a.");
            }
        } else {
            sender.sendMessage("\u00A7aGave a Nexus to \u00A7f" + target.getName() + "\u00A7a.");
        }

        return true;
    }

    private ItemStack createNexusFor(UUID playerId) {
        return NexusPlugin.getInstance().createNexusItemFor(playerId);
    }

    @Override
    public List<String> onTabComplete(CommandSender sender, Command command, String alias, String[] args) {
        if (args == null || args.length == 0) return Collections.emptyList();

        if (args.length == 1) {
            List<String> out = new ArrayList<>();
            if (sender.hasPermission(PERM_GIVE_SELF) || sender.hasPermission(PERM_GIVE_OTHERS)) {
                out.add("give");
            }
            if (sender.hasPermission(PERM_LEADERBOARD)) {
                out.add("leaderboard");
            }
            if (sender.hasPermission(PERM_CULL)) {
                out.add("cull");
            }
            if (sender.hasPermission(PERM_SOUND)) {
                out.add("sound");
            }
            if (sender instanceof Player && sender.hasPermission("blocknexus.use")) {
                out.add("recover");
            }
            return filterPrefix(out, args[0]);
        }

        String sub = args[0] == null ? "" : args[0].toLowerCase(java.util.Locale.ROOT);
        if ("recover".equals(sub) && args.length == 2 && sender instanceof Player player
            && player.hasPermission("blocknexus.use")) {
            NexusPlugin plugin = NexusPlugin.getInstance();
            if (plugin.isWorldGroupUseAllowed(player)) return filterPrefix(recoveryMaterials(player, plugin), args[1]);
        }
        if ("leaderboard".equals(sub) && args.length == 2 && sender.hasPermission(PERM_LEADERBOARD)) {
            return filterPrefix(List.of("lifetime"), args[1]);
        }
        if ("give".equals(sub) && args.length == 2 && sender.hasPermission(PERM_GIVE_OTHERS)) {
            return completeOnlinePlayers(args[1]);
        }
        if ("cull".equals(sub) && args.length == 2 && sender.hasPermission(PERM_CULL)) {
            List<String> out = new ArrayList<>();
            out.add("on");
            out.add("off");
            out.add("status");
            return filterPrefix(out, args[1]);
        }

        if (("sound".equals(sub) || "sounds".equals(sub)) && args.length == 2 && sender.hasPermission(PERM_SOUND)) {
            List<String> out = new ArrayList<>();
            out.add("on");
            out.add("off");
            out.add("status");
            return filterPrefix(out, args[1]);
        }

        return Collections.emptyList();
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

    private List<String> filterPrefix(List<String> values, String prefix) {
        if (values == null || values.isEmpty()) return Collections.emptyList();

        String needle = prefix == null ? "" : prefix.toLowerCase(java.util.Locale.ROOT);
        List<String> out = new ArrayList<>();
        for (String value : values) {
            if (value == null) continue;
            if (needle.isEmpty() || value.toLowerCase(java.util.Locale.ROOT).startsWith(needle)) {
                out.add(value);
            }
        }
        java.util.Collections.sort(out, String.CASE_INSENSITIVE_ORDER);
        return out;
    }
}
