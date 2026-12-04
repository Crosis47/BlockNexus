package com.example.blocknexus;

import org.bukkit.command.Command;
import org.bukkit.command.CommandExecutor;
import org.bukkit.command.CommandSender;

public class ReloadGuiCommand implements CommandExecutor {
    private final NexusPlugin plugin;

    public ReloadGuiCommand(NexusPlugin plugin) {
        this.plugin = plugin;
    }

    @Override
    public boolean onCommand(CommandSender sender, Command command, String label, String[] args) {
        if (!sender.hasPermission("blocknexus.reload")
            && !sender.hasPermission("blocknexus.admin.reload")
            && !sender.hasPermission("blocknexus.reload")) {
            sender.sendMessage("\u00A75You don't have permission to do that.");
            return true;
        }

        sender.sendMessage("\u00A7eListening for the Nexus... (reloading GUI)");
        boolean ok = plugin.reloadGui();
        if (ok) {
            sender.sendMessage("\u00A7aThe Nexus's sigils realign.");
        } else {
            sender.sendMessage("\u00A75Failed to reload Nexus GUI. Check console for details.");
        }
        return true;
    }
}
