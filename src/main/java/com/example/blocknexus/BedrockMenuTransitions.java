package com.example.blocknexus;

import org.bukkit.Bukkit;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.inventory.InventoryOpenEvent;
import org.bukkit.event.inventory.InventoryType;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.event.player.PlayerTeleportEvent;
import org.bukkit.inventory.InventoryView;
import org.bukkit.plugin.Plugin;
import org.bukkit.scheduler.BukkitRunnable;
import org.bukkit.scheduler.BukkitTask;

import java.lang.reflect.Method;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.function.BooleanSupplier;

final class BedrockMenuTransitions implements Listener {
    private static final long AFTER_ACK_TICKS = 6L;
    private static final long PROXY_CLOSE_TICKS = 14L;
    private static final long CLOSE_CHECK_INTERVAL_TICKS = 2L;
    private static final int MAX_CLOSE_CHECKS = 20;

    private final NexusPlugin plugin;
    private final Map<UUID, BukkitTask> pending = new HashMap<>();
    private final Map<UUID, Object> pendingForms = new HashMap<>();

    BedrockMenuTransitions(NexusPlugin plugin) {
        this.plugin = plugin;
    }

    void navigate(Player player, InventoryView source, BooleanSupplier canOpen, Runnable open) {
        if (!schedule(player, source, canOpen, open)) updateNextTick(player, source, canOpen, open);
    }

    void updateNextTick(Player player, InventoryView source, BooleanSupplier allowed, Runnable update) {
        Bukkit.getScheduler().runTask(plugin, () -> {
            if (canReplace(player, source, allowed)) update.run();
        });
    }

    Runnable resumeAfterForm(Player player, BooleanSupplier canOpen, Runnable reopen) {
        UUID playerId = player.getUniqueId();
        InventoryView source = player.getOpenInventory();
        Object ticket = new Object();
        pendingForms.put(playerId, ticket);
        // Geyser or Floodgate can deliver form results from a thread other than Bukkit's main thread.
        return () -> {
            if (!plugin.isEnabled()) return;
            Bukkit.getScheduler().runTask(plugin, () -> {
                if (pendingForms.remove(playerId, ticket) && canReplace(player, source, canOpen)) reopen.run();
            });
        };
    }

    private static boolean canReplace(Player player, InventoryView source, BooleanSupplier canOpen) {
        return player.isOnline() && player.getOpenInventory() == source && canOpen.getAsBoolean();
    }

    boolean schedule(Player player, InventoryView source, Runnable open) {
        return schedule(player, source, () -> true, open);
    }

    boolean schedule(Player player, InventoryView source, BooleanSupplier canOpen, Runnable open) {
        if (!BedrockPlayerDetector.isBedrockPlayer(player)) return false;

        UUID playerId = player.getUniqueId();
        if (pending.containsKey(playerId)) return true;

        pending.put(playerId, Bukkit.getScheduler().runTask(plugin, () -> {
            pending.remove(playerId);
            if (!canReplace(player, source, canOpen)) return;
            pendingForms.remove(playerId);
            if (isPlayerInventory(source)) {
                open.run();
                return;
            }

            // Send the old container's close before requesting a new Bedrock menu.
            player.closeInventory();
            InventoryView closed = player.getOpenInventory();
            if (!isPlayerInventory(closed)) return;

            GeyserCloseState geyser = GeyserCloseState.forPlayer(playerId);
            if (geyser == null) {
                openLater(player, closed, canOpen, open, PROXY_CLOSE_TICKS);
            } else {
                waitForClose(player, closed, canOpen, open, geyser);
            }
        }));
        return true;
    }

    private void waitForClose(Player player, InventoryView closed, BooleanSupplier canOpen, Runnable open,
                              GeyserCloseState geyser) {
        UUID playerId = player.getUniqueId();
        pending.put(playerId, new BukkitRunnable() {
            private int checks;
            private CompletableFuture<Boolean> status;

            @Override
            public void run() {
                if (!canReplace(player, closed, canOpen)) {
                    BedrockMenuTransitions.this.cancel(playerId);
                    return;
                }
                if (status != null && status.isDone()) {
                    if (status.isCompletedExceptionally()) {
                        BedrockMenuTransitions.this.cancel(playerId);
                        openLater(player, closed, canOpen, open, PROXY_CLOSE_TICKS);
                        return;
                    }
                    if (status.getNow(false)) {
                        BedrockMenuTransitions.this.cancel(playerId);
                        // Bedrock can acknowledge the close while the old screen is still disappearing.
                        openLater(player, closed, canOpen, open, AFTER_ACK_TICKS);
                        return;
                    }
                }
                if (++checks > MAX_CLOSE_CHECKS) {
                    BedrockMenuTransitions.this.cancel(playerId);
                    player.sendMessage("\u00A77The previous menu is still closing. Open the Nexus to try again.");
                    return;
                }
                if (status == null || status.isDone()) status = geyser.checkClosed();
            }
        }.runTaskTimer(plugin, 1L, CLOSE_CHECK_INTERVAL_TICKS));
    }

    private void openLater(Player player, InventoryView closed, BooleanSupplier canOpen, Runnable open, long delay) {
        UUID playerId = player.getUniqueId();
        pending.put(playerId, Bukkit.getScheduler().runTaskLater(plugin, () -> {
            pending.remove(playerId);
            if (canReplace(player, closed, canOpen)) open.run();
        }, delay));
    }

    private static boolean isPlayerInventory(InventoryView view) {
        InventoryType type = view.getTopInventory().getType();
        return type == InventoryType.CRAFTING || type == InventoryType.CREATIVE;
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onInventoryOpen(InventoryOpenEvent event) {
        cancel(event.getPlayer().getUniqueId());
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onTeleport(PlayerTeleportEvent event) {
        cancel(event.getPlayer().getUniqueId());
    }

    @EventHandler
    public void onQuit(PlayerQuitEvent event) {
        cancel(event.getPlayer().getUniqueId());
    }

    private void cancel(UUID playerId) {
        BukkitTask task = pending.remove(playerId);
        if (task != null) task.cancel();
        pendingForms.remove(playerId);
    }

    void cancelAll() {
        pending.values().forEach(BukkitTask::cancel);
        pending.clear();
        pendingForms.clear();
    }

    private record GeyserCloseState(Object session, Method execute, Method closing, Method currentInventory) {
        static GeyserCloseState forPlayer(UUID playerId) {
            Plugin integration = Bukkit.getPluginManager().getPlugin("Geyser-Spigot");
            if (integration == null || !integration.isEnabled()) return null;

            try {
                Class<?> apiClass = integration.getClass().getClassLoader().loadClass("org.geysermc.geyser.api.GeyserApi");
                Object api = apiClass.getMethod("api").invoke(null);
                Object session = apiClass.getMethod("connectionByUuid", UUID.class).invoke(api, playerId);
                if (session == null) return null;

                Class<?> sessionType = session.getClass();
                return new GeyserCloseState(session, sessionType.getMethod("executeInEventLoop", Runnable.class),
                    sessionType.getMethod("isClosingInventory"), sessionType.getMethod("getInventoryHolder"));
            } catch (ReflectiveOperationException | LinkageError ignored) {
                return null;
            }
        }

        CompletableFuture<Boolean> checkClosed() {
            CompletableFuture<Boolean> result = new CompletableFuture<>();
            try {
                execute.invoke(session, (Runnable) () -> {
                    try {
                        result.complete(!Boolean.TRUE.equals(closing.invoke(session)) && currentInventory.invoke(session) == null);
                    } catch (ReflectiveOperationException | LinkageError e) {
                        result.completeExceptionally(e);
                    }
                });
            } catch (ReflectiveOperationException | LinkageError e) {
                result.completeExceptionally(e);
            }
            return result;
        }
    }
}
