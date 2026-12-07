package com.example.blocknexus;

import org.bukkit.Bukkit;
import org.bukkit.GameEvent;
import org.bukkit.GameMode;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.NamespacedKey;
import org.bukkit.Sound;
import org.bukkit.SoundCategory;
import org.bukkit.Statistic;
import org.bukkit.World;
import org.bukkit.entity.Entity;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.inventory.InventoryCloseEvent;
import org.bukkit.event.inventory.InventoryType;
import org.bukkit.event.player.PlayerStatisticIncrementEvent;
import org.bukkit.inventory.InventoryView;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.meta.ItemMeta;
import org.bukkit.persistence.PersistentDataType;
import org.bukkit.util.Vector;

import java.lang.reflect.Constructor;
import java.lang.reflect.Method;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;
import java.util.logging.Level;
import java.util.logging.Logger;

final class NexusEnderChest implements Listener {
    static final String VIBRATIONS_PATH = "nexus.ender-chest.vibrations";
    private static final NamespacedKey LOCKED_MODEL = NexusPlugin.nexusKey("locked_ender_chest");
    private static final String UNLOCK_MESSAGE = "\u00A75Deep within the Nexus, a trace of the End lingers.";

    private final Map<UUID, InventoryView> openViews = new HashMap<>();
    private final Logger logger;
    private final String resetId;
    private final VibrationLookup vibrationLookup;
    private boolean vibrationProbed;
    private VibrationEmitter vibrations;

    private enum State { HIDDEN, SPECTATOR, ANCHOR_UNAVAILABLE, VIBRATIONS_UNAVAILABLE, LOCKED, READY }

    private record Shortcut(State state, String anchorName) {}

    NexusEnderChest(Logger logger, UUID reset) {
        this(logger, reset, NexusEnderChest::findVibrationEmitter);
    }

    NexusEnderChest(Logger logger, UUID reset, VibrationLookup vibrationLookup) {
        this.logger = logger;
        this.resetId = reset == null ? null : reset.toString();
        this.vibrationLookup = vibrationLookup;
    }

    boolean canAccess(Player player) {
        return shortcut(player).state() == State.READY;
    }

    ItemStack menuButton(Player player) {
        Shortcut shortcut = shortcut(player);
        if (shortcut.state() == State.HIDDEN) return null;

        ItemStack button = new ItemStack(Material.ENDER_CHEST);
        ItemMeta meta = button.getItemMeta();
        List<String> lore = switch (shortcut.state()) {
            case SPECTATOR -> List.of("\u00A77Leave Spectator mode to use this shortcut.");
            case ANCHOR_UNAVAILABLE -> List.of("\u00A77Load " + shortcut.anchorName() + " to use this shortcut.");
            case VIBRATIONS_UNAVAILABLE -> List.of("\u00A77This server cannot emit the configured sculk vibrations.");
            case LOCKED -> List.of("\u00A77Craft an Ender Chest", "\u00A77to unlock this shortcut.");
            case READY -> vibrationsEnabled()
                ? List.of("\u00A7eOpening or closing this chest", "\u00A7ecan trigger nearby sculk sensors.") : List.of();
            case HIDDEN -> throw new IllegalStateException("Hidden Ender Chest shortcut");
        };
        if (shortcut.state() != State.READY) {
            String label = shortcut.state() == State.LOCKED ? "Ender Chest Locked" : "Ender Chest Unavailable";
            meta.setItemModel(LOCKED_MODEL);
            meta.setDisplayName("\u00A7c\u00A7o" + label);
        }
        if (!lore.isEmpty()) {
            meta.setLore(lore);
            button.setItemMeta(meta);
        }
        return button;
    }

    private Shortcut shortcut(Player player) {
        NexusPlugin plugin = NexusPlugin.getInstance();
        if (!hasPermission(player, plugin)) return new Shortcut(State.HIDDEN, null);
        if (player.getGameMode() == GameMode.SPECTATOR) return new Shortcut(State.SPECTATOR, null);

        var anchor = plugin.getEnderChestAnchor(player.getWorld());
        World unlockWorld = anchor.loadedWorld();
        if (unlockWorld == null) return new Shortcut(State.ANCHOR_UNAVAILABLE, anchor.name());
        if (!vibrationAvailable(vibrationsEnabled())) return new Shortcut(State.VIBRATIONS_UNAVAILABLE, anchor.name());
        return new Shortcut(hasCrafted(player, unlockWorld) ? State.READY : State.LOCKED, anchor.name());
    }

    private static boolean hasPermission(Player player, NexusPlugin plugin) {
        return player.isOnline() && player.hasPermission("blocknexus.enderchest") && player.hasPermission("blocknexus.use")
            && plugin.isWorldGroupUseAllowed(player);
    }

    boolean vibrationAvailable(boolean enabled) {
        if (!enabled) return true;
        if (!vibrationProbed) {
            vibrationProbed = true;
            try {
                vibrations = vibrationLookup.find();
            } catch (ReflectiveOperationException | LinkageError failure) {
                logger.log(Level.WARNING, "This server does not support Nexus Ender Chest vibrations.", failure);
            }
        }
        return vibrations != null;
    }

    private boolean hasCrafted(Player player, World unlockWorld) {
        var data = unlockWorld.getPersistentDataContainer();
        NamespacedKey key = craftKey(player);
        if (resetId == null) return data.has(key, PersistentDataType.BYTE);
        return data.has(key, PersistentDataType.STRING) && resetId.equals(data.get(key, PersistentDataType.STRING));
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onEnderChestCraft(PlayerStatisticIncrementEvent event) {
        if (event.getStatistic() != Statistic.CRAFT_ITEM || event.getMaterial() != Material.ENDER_CHEST
            || event.getNewValue() <= event.getPreviousValue()) return;

        Player player = event.getPlayer();
        NexusPlugin plugin = NexusPlugin.getInstance();
        var anchor = plugin.getEnderChestAnchor(player.getWorld());
        World unlockWorld = anchor.loadedWorld();
        if (unlockWorld == null) {
            if (hasPermission(player, plugin) && vibrationAvailable(vibrationsEnabled())) {
                plugin.sendActionBar(player, "\u00A75Load " + anchor.name() + " to earn the Ender Chest shortcut.");
            }
            return;
        }
        if (hasCrafted(player, unlockWorld)) return;

        var data = unlockWorld.getPersistentDataContainer();
        NamespacedKey key = craftKey(player);
        if (resetId == null) data.set(key, PersistentDataType.BYTE, (byte) 1);
        else data.set(key, PersistentDataType.STRING, resetId);

        if (canAccess(player)) {
            NexusSounds.playEnderChestUnlock(player);
            player.sendMessage(UNLOCK_MESSAGE);
        }
    }

    private static NamespacedKey craftKey(Player player) {
        return NamespacedKey.fromString("blocknexus:ender_chest_crafted/" + player.getUniqueId());
    }

    boolean vibrationsEnabled() {
        return NexusPlugin.getInstance().getConfig().getBoolean(VIBRATIONS_PATH, true);
    }

    void open(Player player) {
        if (!canAccess(player)) return;
        InventoryView view = player.openInventory(player.getEnderChest());
        if (view == null || player.getOpenInventory() != view || view.getTopInventory().getType() != InventoryType.ENDER_CHEST) return;
        // InventoryOpenEvent listeners can change permissions or move the player during the open.
        if (!canAccess(player)) {
            player.closeInventory();
            return;
        }

        UUID playerId = player.getUniqueId();
        openViews.put(playerId, view);
        if (!signal(player, GameEvent.CONTAINER_OPEN, Sound.BLOCK_ENDER_CHEST_OPEN)) {
            openViews.remove(playerId, view);
            if (player.getOpenInventory() == view) player.closeInventory();
        }
    }

    @EventHandler
    public void onClose(InventoryCloseEvent event) {
        if (event.getPlayer() instanceof Player player
            && openViews.remove(player.getUniqueId(), event.getView())
            && player.getGameMode() != GameMode.SPECTATOR) {
            signal(player, GameEvent.CONTAINER_CLOSE, Sound.BLOCK_ENDER_CHEST_CLOSE);
        }
    }

    private boolean signal(Player player, GameEvent event, Sound sound) {
        Location position = player.getLocation();
        Location origin = new Location(position.getWorld(), position.getBlockX() + 0.5,
            position.getBlockY() + 0.5, position.getBlockZ() + 0.5);
        if (vibrationsEnabled() && !emitVibration(player, event, origin)) return false;

        float pitch = 0.9f + ThreadLocalRandom.current().nextFloat() * 0.1f;
        // The shortcut opens a real container. Its world sound is independent of personal Nexus effects.
        origin.getWorld().playSound(origin, sound, SoundCategory.BLOCKS, 0.5f, pitch);
        return true;
    }

    private boolean emitVibration(Player player, GameEvent event, Location origin) {
        if (!vibrationAvailable(true)) return false;
        try {
            vibrations.emit(player, event, origin);
            return true;
        } catch (ReflectiveOperationException | LinkageError e) {
            vibrations = null;
            logger.log(Level.WARNING, "Disabled the Nexus Ender Chest shortcut after a container vibration failed.", e);
            return false;
        }
    }

    private static VibrationEmitter findVibrationEmitter() throws ReflectiveOperationException {
        try {
            Method send = World.class.getMethod("sendGameEvent", Entity.class, GameEvent.class, Vector.class);
            return (player, event, origin) -> send.invoke(origin.getWorld(), player, event, origin.toVector());
        } catch (NoSuchMethodException ignored) {
            // Spigot 26.x has Mojang's game events but does not expose Paper's World method.
            return findNativeVibrationEmitter();
        }
    }

    private static VibrationEmitter findNativeVibrationEmitter() throws ReflectiveOperationException {
        String craftPackage = Bukkit.getServer().getClass().getPackageName();
        Method worldHandle = Class.forName(craftPackage + ".CraftWorld").getMethod("getHandle");
        Method playerHandle = Class.forName(craftPackage + ".entity.CraftEntity").getMethod("getHandle");
        Class<?> positionType = Class.forName("net.minecraft.core.BlockPos");
        Constructor<?> blockPosition = positionType.getConstructor(int.class, int.class, int.class);
        Class<?> events = Class.forName("net.minecraft.world.level.gameevent.GameEvent");
        Object open = events.getField("CONTAINER_OPEN").get(null);
        Object close = events.getField("CONTAINER_CLOSE").get(null);
        Method send = worldHandle.getReturnType().getMethod("gameEvent", playerHandle.getReturnType(),
            Class.forName("net.minecraft.core.Holder"), positionType);
        return (player, event, origin) -> send.invoke(worldHandle.invoke(origin.getWorld()), playerHandle.invoke(player),
            event == GameEvent.CONTAINER_OPEN ? open : close,
            blockPosition.newInstance(origin.getBlockX(), origin.getBlockY(), origin.getBlockZ()));
    }

    @FunctionalInterface
    interface VibrationLookup {
        VibrationEmitter find() throws ReflectiveOperationException;
    }

    @FunctionalInterface
    interface VibrationEmitter {
        void emit(Player player, GameEvent event, Location origin) throws ReflectiveOperationException;
    }
}
