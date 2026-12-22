package com.example.blocknexus;

import org.bukkit.Material;
import org.bukkit.entity.Player;
import org.bukkit.inventory.InventoryView;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.meta.ItemMeta;

import java.util.List;
import java.util.function.BooleanSupplier;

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
        Tap the campfire to open Void Filter. Use the arrows with an empty cursor to change pages. All pages work while you carry a Nexus. Offer one item in an empty slot to filter pickups of that type, including damaged and enchanted items, in every world group that allows the filter. Tap the saved item with an empty cursor to return it to your inventory. Extra offers that match the sample are voided one item per tap.

        Node Networking
        Use Node Networking to invite another player. Connected nodes glint, and the Invitations paper glints when an invite is pending. Accepting connects both nodes and merges their networks if both are already connected. Any member can send an invitation.
        """;

    private final NexusPlugin plugin;

    public NexusInstructionsGUI(NexusPlugin plugin) {
        this.plugin = plugin;
    }

    void openBedrock(Player player, InventoryView parent, BooleanSupplier allowed, Runnable reopenNexus) {
        BedrockMenuTransitions transitions = plugin.getBedrockMenuTransitions();
        transitions.navigate(player, parent, allowed, () -> {
            Runnable onFinished = transitions.resumeAfterForm(player, allowed, () -> {
                if (player.getOpenInventory() != parent) reopenNexus.run();
            });
            if (BedrockPlayerDetector.sendTextForm(player, "Nexus Instructions", BEDROCK_INSTRUCTIONS, onFinished)) {
                NexusSounds.playBookOpen(player);
            } else {
                player.sendMessage(BEDROCK_INSTRUCTIONS);
                onFinished.run();
            }
        });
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
                "\u00A77Filter by item type, even damaged or enchanted items.",
                "\u00A77All pages work while you carry a Nexus.",
                "\u00A77Click a saved item to take it back.",
                "\u00A7dNode Networking",
                "\u00A77Invite players to connect nodes or merge networks."
            ));
        }
        book.setItemMeta(meta);
        return book;
    }
}
