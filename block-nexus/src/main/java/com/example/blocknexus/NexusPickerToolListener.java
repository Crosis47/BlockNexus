package com.example.blocknexus;

import org.bukkit.GameMode;
import org.bukkit.Material;
import org.bukkit.block.Block;
import org.bukkit.entity.Player;
import org.bukkit.event.Event;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;

import java.lang.reflect.Method;
import java.util.UUID;

/**
 * Paper-only feature (registered via reflection): middle-click pick-block while holding a nexus
 * switches placement mode to the targeted block if its node can supply it.
 *
 * On non-Paper servers this listener does nothing.
 */
public final class NexusPickerToolListener implements Listener {

    private static final int TARGET_RANGE_FALLBACK_BLOCKS = 64;

    private final NexusPlugin plugin;

    public NexusPickerToolListener(NexusPlugin plugin) {
        this.plugin = plugin;
        registerPaperPickEventIfPresent();
    }

    @SuppressWarnings("unchecked")
    private void registerPaperPickEventIfPresent() {
        String[] candidateEventClassNames = new String[]{
                // Older Paper API package
                "com.destroystokyo.paper.event.player.PlayerPickBlockEvent",
            "com.destroystokyo.paper.event.player.PlayerPickItemEvent",
                // Newer Paper API package
            "io.papermc.paper.event.player.PlayerPickBlockEvent",
            "io.papermc.paper.event.player.PlayerPickItemEvent"
        };

        Class<? extends Event> eventClass = null;
        for (String className : candidateEventClassNames) {
            try {
                Class<?> raw = Class.forName(className);
                if (!Event.class.isAssignableFrom(raw)) continue;
                eventClass = (Class<? extends Event>) raw;
                break;
            } catch (Throwable ignored) {
            }
        }

        if (eventClass == null) {
            return;
        }

        try {
            Class<? extends Event> finalEventClass = eventClass;
            plugin.getServer().getPluginManager().registerEvent(
                    finalEventClass,
                    this,
                    EventPriority.NORMAL,
                    (listener, event) -> {
                        try {
                            handlePickEvent(event);
                        } catch (Throwable ignored) {
                        }
                    },
                    plugin,
                    true
            );
        } catch (Throwable ignored) {
        }
    }

    private void handlePickEvent(Event event) {
        if (event == null) return;

        Player player = getPlayerFromEvent(event);
        if (player == null) return;

        if (!plugin.isHoldingNexus(player)) return;

        Block target = resolveTargetBlock(event, player);

        if (target == null) return;

        Material mat = target.getType();
        if (mat == null || mat == Material.AIR) return;
        if (!NexusPlacementListener.isPlacementMaterial(mat)) return;

        UUID playerId = player.getUniqueId();
        if (playerId == null) return;

        if (player.getGameMode() == GameMode.CREATIVE) {
            if (!plugin.isPlacementNodeTracked(player, mat)) return;
        } else if (plugin.getStorageManager().getBinAmount(playerId, mat.name()) <= 0) return;
        cancelIfPossible(event);
        if (plugin.getNexusModeManager().getPlacementMaterial(playerId) == mat) return;

        plugin.enablePlacementMode(player, mat);
        if (plugin.getNexusModeManager().getPlacementMaterial(playerId) == mat) {
            player.sendMessage("\u00A7aThe Nexus attunes to: \u00A7f" + prettyName(mat));
        }
    }

    private Player getPlayerFromEvent(Event event) {
        try {
            Method m = event.getClass().getMethod("getPlayer");
            Object result = m.invoke(event);
            if (result instanceof Player p) return p;
        } catch (Throwable ignored) {
        }
        return null;
    }

    private Block resolveTargetBlock(Event event, Player player) {
        Block target = getBlockFromEvent(event, "getBlock");
        if (target != null) return target;

        target = getBlockFromEvent(event, "getTargetBlock");
        if (target != null) return target;

        target = getBlockFromEvent(event, "getPickedBlock");
        if (target != null) return target;

        try {
            return player.getTargetBlockExact(TARGET_RANGE_FALLBACK_BLOCKS);
        } catch (Throwable ignored) {
            return null;
        }
    }

    private Block getBlockFromEvent(Event event, String methodName) {
        try {
            Method method = event.getClass().getMethod(methodName);
            Object result = method.invoke(event);
            if (result instanceof Block block) {
                return block;
            }
        } catch (Throwable ignored) {
        }
        return null;
    }

    private void cancelIfPossible(Event event) {
        try {
            Method setCancelled = event.getClass().getMethod("setCancelled", boolean.class);
            setCancelled.invoke(event, true);
        } catch (Throwable ignored) {
        }
    }

    private static String prettyName(Material material) {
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
}
