package com.example.blocknexus;

import org.bukkit.block.Block;
import org.bukkit.event.Cancellable;
import org.bukkit.event.EventException;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.player.PlayerEvent;

/** Attunes a held Nexus through Paper's native Pick Block action. */
public final class NexusPickerToolListener implements Listener {
    private final NexusPlugin plugin;

    public NexusPickerToolListener(NexusPlugin plugin) {
        this.plugin = plugin;
        registerPaperPickEventIfPresent();
    }

    private void registerPaperPickEventIfPresent() {
        try {
            var type = Class.forName("io.papermc.paper.event.player.PlayerPickBlockEvent").asSubclass(PlayerEvent.class);
            var getBlock = type.getMethod("getBlock");
            plugin.getServer().getPluginManager().registerEvent(type, this, EventPriority.NORMAL, (listener, event) -> {
                // Paper dispatches block and entity picks through the same handler list.
                if (!type.isInstance(event) || !(event instanceof Cancellable pick)) return;
                var player = type.cast(event).getPlayer();
                if (!plugin.isHoldingNexus(player)) return;

                Block block;
                try {
                    block = (Block) getBlock.invoke(event);
                } catch (ReflectiveOperationException failure) {
                    throw new EventException(failure);
                }
                if (block == null) return;

                var material = block.getType();
                var previous = plugin.getValidatedPlacementState(player);
                if (!plugin.tryEnablePlacementMode(player, material)) return;

                pick.setCancelled(true);
                if (previous == null || previous.material() != material) {
                    player.sendMessage("\u00A7aThe Nexus attunes to: \u00A7f" + NexusGUI.prettyName(material));
                }
            }, plugin, true);
        } catch (ClassNotFoundException | NoSuchMethodException | LinkageError unavailable) {
            // Vanilla Pick Block remains available on servers without the Paper block event.
        }
    }
}
