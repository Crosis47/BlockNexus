package com.example.blocknexus;

import org.bukkit.Bukkit;
import org.bukkit.Material;
import org.bukkit.command.*;
import org.bukkit.entity.Player;
import org.bukkit.inventory.ItemStack;

import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.logging.Level;
import java.util.stream.Collectors;

import static com.example.blocknexus.CommandSyntax.filterPrefix;
import static com.example.blocknexus.CommandSyntax.normalize;

public class NexusCommand implements TabExecutor {
    private static final String PERM_GIVE_SELF = "blocknexus.admin.give.self";
    private static final String PERM_GIVE_OTHERS = "blocknexus.admin.give.others";
    private static final String PERM_LEADERBOARD = "blocknexus.leaderboard";
    private static final String PERM_CULL = "blocknexus.cull";
    private static final String PERM_SOUND = "blocknexus.use";
    private enum Subcommand implements CommandSyntax.Subcommand {
        GIVE("[<player|uuid>]"),
        LEADERBOARD("[lifetime]"),
        CULL("[on|off|status]"),
        SOUND("[on|off|status]", "sounds"),
        RECOVER("[material]");

        private final List<String> arguments;
        private final List<String> aliases;

        Subcommand(String arguments, String... aliases) {
            this.arguments = List.of(arguments);
            this.aliases = List.of(aliases);
        }

        public List<String> arguments() { return arguments; }
        public List<String> aliases() { return aliases; }
    }

    private enum Toggle implements CommandSyntax.Subcommand {
        ON("enable", "enabled"),
        OFF("disable", "disabled"),
        STATUS;

        private final List<String> aliases;

        Toggle(String... aliases) {
            this.aliases = List.of(aliases);
        }

        public List<String> arguments() { return List.of(); }
        public List<String> aliases() { return aliases; }
    }

    @Override
    public boolean onCommand(CommandSender sender, Command command, String label, String[] args) {
        Subcommand sub = args.length == 0 ? null : CommandSyntax.find(Subcommand.values(), args[0]);
        if (sub == null) {
            if (args.length > 0) sender.sendMessage("\u00A75Unknown Nexus command.");
            String usage = Arrays.stream(Subcommand.values()).filter(option -> canUse(sender, option))
                .flatMap(option -> option.usage("nexus")).collect(Collectors.joining(" | "));
            if (!usage.isEmpty()) sender.sendMessage("\u00A7dBlock Nexus\u00A77: " + usage);
            return true;
        }

        return switch (sub) {
            case GIVE -> handleGive(sender, args);
            case LEADERBOARD -> handleLeaderboard(sender, args);
            case CULL -> handleCull(sender, args);
            case SOUND -> handleSound(sender, args);
            case RECOVER -> handleRecover(sender, args);
        };
    }

    private static boolean canUse(CommandSender sender, Subcommand subcommand) {
        return switch (subcommand) {
            case GIVE -> sender.hasPermission(PERM_GIVE_OTHERS)
                || sender instanceof Player && sender.hasPermission(PERM_GIVE_SELF);
            case LEADERBOARD -> sender.hasPermission(PERM_LEADERBOARD);
            case CULL -> sender instanceof Player && sender.hasPermission(PERM_CULL);
            case SOUND -> sender instanceof Player && sender.hasPermission(PERM_SOUND);
            case RECOVER -> sender instanceof Player && sender.hasPermission("blocknexus.use");
        };
    }

    private static void usage(CommandSender sender, Subcommand sub) {
        sub.usage("nexus").forEach(line -> sender.sendMessage("\u00A75Usage: " + line));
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

        boolean current = NexusSounds.isEnabled(player, plugin.getStorageManager());
        Toggle mode = args.length > 1 ? CommandSyntax.find(Toggle.values(), args[1]) : null;
        boolean toggle = args.length == 1 || args.length == 2 && normalize(args[1]).isEmpty();
        if (args.length > 2 || !toggle && mode == null) {
            usage(sender, Subcommand.SOUND);
            return true;
        }
        if (mode == Toggle.STATUS) {
            sendSoundStatus(player, current);
            return true;
        }
        boolean next = toggle ? !current : mode == Toggle.ON;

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
        Toggle mode = args.length > 1 ? CommandSyntax.find(Toggle.values(), args[1]) : null;
        boolean toggle = args.length == 1 || args.length == 2 && normalize(args[1]).isEmpty();
        if (args.length > 2 || !toggle && mode == null) {
            usage(sender, Subcommand.CULL);
            return true;
        }
        if (mode == Toggle.STATUS) {
            sendCullStatus(player, current);
            return true;
        }
        boolean next = toggle ? !current : mode == Toggle.ON;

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

        boolean lifetime = args.length == 2 && "lifetime".equals(normalize(args[1]));
        if (args.length > 1 && !lifetime) {
            usage(sender, Subcommand.LEADERBOARD);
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

            String name = NexusPlugin.getInstance().playerIdentities().name(uuid);
            sender.sendMessage("\u00A7e#" + (i + 1) + " \u00A7a" + name + " \u00A77- \u00A7b" + total);
        }
    }

    private boolean handleGive(CommandSender sender, String[] args) {
        boolean self = args.length == 1;
        String permission = self ? PERM_GIVE_SELF : PERM_GIVE_OTHERS;
        if (args.length > 2 || self && !(sender instanceof Player)) {
            usage(sender, Subcommand.GIVE);
            return true;
        }
        if (!sender.hasPermission(permission)) {
            sender.sendMessage("\u00A75You don't have permission to do that.");
            return true;
        }

        NexusPlugin plugin = NexusPlugin.getInstance();
        PlayerIdentities identities = plugin.playerIdentities();
        UUID targetId;
        if (self) {
            targetId = ((Player) sender).getUniqueId();
        } else {
            PlayerIdentities.Match match = identities.resolve(args[1]);
            if (match.ambiguous()) {
                sender.sendMessage("\u00A75That player name is ambiguous. Use the player's UUID.");
                return true;
            }
            targetId = match.id();
        }
        Player target = identities.online(targetId);
        if (target == null) {
            sender.sendMessage("\u00A75Specify the exact name or UUID of a player who is online.");
            return true;
        }
        if (plugin.getNexusGUI().hasNormalNexus(target)) {
            sender.sendMessage("\u00A7e" + target.getName() + " already carries a \u00A75Block Nexus\u00A7e.");
            return true;
        }

        ItemStack nexus = plugin.createNexusItemFor(targetId);
        if (!sender.hasPermission(permission) || sender instanceof Player player && !player.isOnline()) {
            sender.sendMessage("\u00A75You don't have permission to do that.");
            return true;
        }
        if (identities.online(targetId) != target) {
            sender.sendMessage("\u00A75That player is no longer online.");
            return true;
        }

        boolean dropped;
        try {
            Map<Integer, ItemStack> leftovers = target.getInventory().addItem(nexus);
            dropped = !leftovers.isEmpty();
            if (dropped) {
                ItemStack remaining = leftovers.get(0);
                if (remaining == null) return giveFailed(sender);
                var item = target.getWorld().dropItemNaturally(target.getLocation(), remaining);
                if (item == null || !item.isValid() || !NexusItem.isNexusItem(item.getItemStack())) return giveFailed(sender);
            }
        } catch (RuntimeException failure) {
            plugin.getLogger().log(Level.WARNING, "Could not deliver a Block Nexus to " + targetId, failure);
            return giveFailed(sender);
        }

        target.sendMessage(dropped ? "\u00A7aYour inventory was full. A Block Nexus was dropped at your feet."
            : "\u00A7aYou received the \u00A75Block Nexus\u00A7a.");
        target.sendMessage("\u00A77Its nodes listen where the End begins.");
        target.sendMessage("\u00A78\u00A7oShift-left-click to open.");

        if (!(sender instanceof Player player) || !player.getUniqueId().equals(targetId)) {
            sender.sendMessage(dropped ? "\u00A7aDropped a Nexus at " + target.getName() + "'s feet."
                : "\u00A7aGave a Nexus to \u00A7f" + target.getName() + "\u00A7a.");
        }
        return true;
    }

    private static boolean giveFailed(CommandSender sender) {
        sender.sendMessage("\u00A75Could not deliver the Block Nexus.");
        return true;
    }

    @Override
    public List<String> onTabComplete(CommandSender sender, Command command, String alias, String[] args) {
        if (args == null || args.length == 0) return List.of();
        if (args.length == 1) return CommandSyntax.complete(Subcommand.values(), sub -> canUse(sender, sub), args[0]);

        Subcommand sub = CommandSyntax.find(Subcommand.values(), args[0]);
        if (args.length != 2 || sub == null || !canUse(sender, sub)) return List.of();
        NexusPlugin plugin = NexusPlugin.getInstance();
        return switch (sub) {
            case GIVE -> sender.hasPermission(PERM_GIVE_OTHERS) ? plugin.playerIdentities().completeOnline(args[1]) : List.of();
            case LEADERBOARD -> filterPrefix(List.of("lifetime"), args[1]);
            case CULL, SOUND -> CommandSyntax.complete(Toggle.values(), toggle -> true, args[1]);
            case RECOVER -> sender instanceof Player player && plugin.isWorldGroupUseAllowed(player)
                ? filterPrefix(recoveryMaterials(player, plugin), args[1]) : List.of();
        };
    }
}
