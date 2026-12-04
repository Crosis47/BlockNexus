package com.example.blocknexus;

import org.bukkit.Bukkit;
import org.bukkit.Material;
import org.bukkit.entity.Player;
import org.bukkit.inventory.InventoryView;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.meta.ItemMeta;

import java.util.List;

public class NexusInstructionsGUI {
    private static final String BEDROCK_INSTRUCTIONS = """
        Open or exit
        Use the held Nexus with your other hand empty to open storage when no block or entity interaction takes priority. Sneak and use it to open storage while targeting a container or another interactable block. You can also hold the Nexus, sneak, and attack. While placing blocks, sneak and attack to stop placement.

        Withdraw
        Tap the chest button in the bottom row, then tap a stocked block with an empty cursor to take up to one stack. Tap the grass block button to return to placement selection.

        Deposit
        Pick up a stack in your inventory and tap its matching node or the Nexus. In player tracking mode, offer a block to an unbound node to bind it. Tap Unbind Node to release an empty, private node.

        Place blocks
        The Nexus opens in placement selection. Tap a bound node with an empty cursor to equip its block. An empty node takes matching blocks from your inventory if it can. Place the glinting block as usual to build from storage.

        Void Filter
        Tap the campfire to open Void Filter. Offer one item in an empty slot to filter pickups with the same item data in every world group that allows the filter. Tap the saved item with an empty cursor to return it to your inventory. Extra offers that match the sample are voided one item per tap.

        Node Networking
        Use Node Networking to invite another player. Connected nodes glint, and the Invitations paper glints when an invite is pending. Accepting connects both nodes and merges their networks if both are already connected. Any member can send an invitation.
        """;

    private final NexusPlugin plugin;

    public NexusInstructionsGUI(NexusPlugin plugin) {
        this.plugin = plugin;
    }

    void openBedrock(Player player, Runnable reopenNexus) {
        InventoryView view = player.getOpenInventory();
        Runnable onCloseButton = () -> Bukkit.getScheduler().runTask(plugin, () -> {
            if (player.isOnline() && player.getOpenInventory() == view) reopenNexus.run();
        });
        if (BedrockPlayerDetector.sendTextForm(player, "Nexus Instructions", BEDROCK_INSTRUCTIONS, onCloseButton)) {
            NexusSounds.playBookOpen(player);
        } else {
            player.sendMessage(BEDROCK_INSTRUCTIONS);
        }
    }

    ItemStack menuBook(boolean bedrock) {
        ItemStack book = new ItemStack(Material.KNOWLEDGE_BOOK);
        ItemMeta meta = book.getItemMeta();
        meta.setDisplayName("Instructions");
        if (!bedrock) {
            boolean playerMode = plugin.getNexusTrackingManager().isPlayerSelectableTrackingEnabled();
            meta.setLore(List.of(
                "\u00A77Right-click the held Nexus when nothing else can be used.",
                "\u00A77Shift-right-click to open it against a container.",
                "\u00A77Or hold the Nexus and shift-left-click.",
                "\u00A7dPlacement",
                "\u00A77Left-click a bound node to equip its block.",
                "\u00A77An empty node can take matching blocks from your inventory.",
                "\u00A77Right-click to place. Sneak and attack to exit.",
                "\u00A7dWithdraw and deposit",
                "\u00A77Right-click a node to withdraw one stack.",
                "\u00A77Shift-right-click a node to fill your inventory.",
                "\u00A77Shift-left-click an inventory stack to deposit it.",
                "\u00A77Shift-right-click it to deposit all matching stacks.",
                "\u00A77Or drop blocks onto their node or the Nexus.",
                "\u00A7dManage nodes",
                playerMode ? "\u00A77Offer a block to an unbound node to bind it." : "\u00A77Deposit blocks that match a server node.",
                playerMode ? "\u00A77Use Unbind Node for empty, private nodes." : "\u00A77Server nodes are fixed.",
                "\u00A77Upgrade the Nexus to unlock more nodes.",
                "\u00A77Click the campfire to open Void Filter.",
                "\u00A77Offer one sample to filter pickups with matching item data.",
                "\u00A77Click a saved item to take it back.",
                "\u00A7dNode Networking",
                "\u00A77Invite players to connect nodes or merge networks."
            ));
        }
        book.setItemMeta(meta);
        return book;
    }
}
