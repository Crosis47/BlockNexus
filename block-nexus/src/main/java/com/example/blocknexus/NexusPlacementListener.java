package com.example.blocknexus;

import org.bukkit.GameMode;
import org.bukkit.Material;
import org.bukkit.NamespacedKey;
import org.bukkit.configuration.InvalidConfigurationException;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.entity.Allay;
import org.bukkit.entity.ArmorStand;
import org.bukkit.entity.ItemFrame;
import org.bukkit.entity.Player;
import org.bukkit.event.Cancellable;
import org.bukkit.event.Event;
import org.bukkit.event.EventException;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.block.Action;
import org.bukkit.event.block.BlockBreakEvent;
import org.bukkit.event.block.BlockPlaceEvent;
import org.bukkit.event.entity.EntityDamageByEntityEvent;
import org.bukkit.event.entity.EntityDamageEvent.DamageCause;
import org.bukkit.event.entity.ItemSpawnEvent;
import org.bukkit.event.entity.PlayerDeathEvent;
import org.bukkit.event.hanging.HangingBreakByEntityEvent;
import org.bukkit.event.inventory.ClickType;
import org.bukkit.event.inventory.InventoryAction;
import org.bukkit.event.inventory.InventoryClickEvent;
import org.bukkit.event.inventory.InventoryCloseEvent;
import org.bukkit.event.inventory.InventoryCreativeEvent;
import org.bukkit.event.inventory.InventoryDragEvent;
import org.bukkit.event.player.PlayerAnimationEvent;
import org.bukkit.event.player.PlayerDropItemEvent;
import org.bukkit.event.player.PlayerEvent;
import org.bukkit.event.player.PlayerInteractAtEntityEvent;
import org.bukkit.event.player.PlayerInteractEntityEvent;
import org.bukkit.event.player.PlayerInteractEvent;
import org.bukkit.event.player.PlayerItemHeldEvent;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.event.player.PlayerRespawnEvent;
import org.bukkit.event.player.PlayerSwapHandItemsEvent;
import org.bukkit.inventory.EquipmentSlot;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.PlayerInventory;
import org.bukkit.persistence.PersistentDataType;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

public final class NexusPlacementListener implements Listener {
    private static final int OFFHAND_SLOT = 40;
    private static final int NO_MOVE = -1;
    private static final int CURSOR = -2;
    private static final long BEDROCK_SWING_GRACE_TICKS = 2L;
    private static final NamespacedKey STORED_NEXUS = NamespacedKey.fromString("blocknexus:placement_nexus");
    private static final NamespacedKey PLACEMENT_PREVIEW = NamespacedKey.fromString("blocknexus:placement_preview");
    private static final NamespacedKey DEATH_DROP = NamespacedKey.fromString("blocknexus:placement_death_drop");
    private final NexusPlugin plugin;
    private final Map<UUID, HeldNexus> equipped = new HashMap<>();
    private final Map<UUID, PlacementDrop> pendingDrops = new HashMap<>();
    private final Map<String, DeathDrop> pendingDeathDrops = new HashMap<>();
    private long placementTick;

    private record SavedNexus(int slot, ItemStack projection, ItemStack book) {}

    private record DeathDrop(PlayerDeathEvent event, ItemStack offered) {}

    private record PlacementDrop(Player player, HeldNexus held, NexusModeManager.PlacementState state,
                                 NetworkedBins.Bin bin) {}

    private static final class HeldNexus {
        // Keep the last inventory slot as a return point while the projection is on the cursor.
        private int slot;
        private boolean onCursor;
        private final ItemStack book;
        private final boolean bedrock;
        private NexusModeManager.PlacementState displayed;
        private int displayedBalance;
        private boolean displayedUnlimited;
        private ItemStack template;
        private int amount;
        private DurableTransfers.Observation itemUse;
        private long lastUseTick = -BEDROCK_SWING_GRACE_TICKS - 1;
        private boolean pendingBedrockSwing;
        private PlayerDeathEvent death;
        private ItemStack deathOffer;

        private HeldNexus(int slot, ItemStack book, boolean bedrock) {
            this.slot = slot;
            this.book = book;
            this.bedrock = bedrock;
        }

        private boolean matches(ItemStack item) {
            return template != null && template.isSimilar(item);
        }
    }

    public NexusPlacementListener(NexusPlugin plugin) {
        this.plugin = plugin;
    }

    static boolean isPlacementMaterial(Material material) {
        return material != null && !material.isAir() && material.isBlock() && material.isItem();
    }

    ItemStack equippedBook(UUID playerId) {
        HeldNexus held = equipped.get(playerId);
        return held == null ? null : held.book;
    }

    void syncCapacity(Player player, int slots) {
        HeldNexus held = equipped.get(player.getUniqueId());
        if (held != null && NexusItem.syncSlots(held.book, slots)) saveBook(player, held);
    }

    boolean isHoldingBlock(Player player) {
        HeldNexus held = equipped.get(player.getUniqueId());
        return held != null && !held.onCursor && isHandSlot(player.getInventory(), held.slot)
            && held.matches(player.getInventory().getItem(held.slot));
    }

    void start() {
        registerPaperAttackGuard();
        registerPaperPickGuard();
        plugin.getServer().getScheduler().runTaskTimer(plugin, () -> {
            placementTick++;
            // A later drop listener can cancel before the item reaches the spawn event.
            pendingDrops.clear();
            for (DeathDrop drop : pendingDeathDrops.values()) {
                finishUnspawnedDeathDrop(drop);
            }
            pendingDeathDrops.clear();
            for (Player player : plugin.getServer().getOnlinePlayers()) {
                NexusItem.migrateLegacyHeldItems(player);
                if (plugin.getNexusModeManager().isPlacementModeEnabled(player.getUniqueId())) refresh(player, false);
            }
        }, 1L, 1L);
    }

    private void registerPaperAttackGuard() {
        try {
            Class<? extends PlayerEvent> attack = Class.forName("io.papermc.paper.event.player.PrePlayerAttackEntityEvent")
                .asSubclass(PlayerEvent.class);
            plugin.getServer().getPluginManager().registerEvent(attack, this, EventPriority.HIGHEST, (listener, event) -> {
                if (event instanceof PlayerEvent playerEvent && event instanceof Cancellable cancellable
                    && consumeExitAttack(playerEvent.getPlayer())) cancellable.setCancelled(true);
            }, plugin);
        } catch (ClassNotFoundException ignored) {
            // Spigot exposes the damage and hanging-break events instead.
        }
    }

    private void registerPaperPickGuard() {
        try {
            Class<? extends PlayerEvent> pick = Class.forName("io.papermc.paper.event.player.PlayerPickItemEvent")
                .asSubclass(PlayerEvent.class);
            var targetSlot = pick.getMethod("getTargetSlot");
            var sourceSlot = pick.getMethod("getSourceSlot");
            plugin.getServer().getPluginManager().registerEvent(pick, this, EventPriority.HIGHEST, (listener, event) -> {
                if (!(event instanceof PlayerEvent playerEvent) || !(event instanceof Cancellable cancellable)) return;
                HeldNexus held = equipped.get(playerEvent.getPlayer().getUniqueId());
                if (held == null) return;
                try {
                    if ((int) targetSlot.invoke(event) == held.slot || (int) sourceSlot.invoke(event) == held.slot) {
                        cancellable.setCancelled(true);
                    }
                } catch (ReflectiveOperationException e) {
                    throw new EventException(e);
                }
            }, plugin);
        } catch (ReflectiveOperationException ignored) {
            // Inventory and drop guards also cover servers without Paper's pick-item event.
        }
    }

    void refresh(Player player, boolean equipFromInventory) {
        UUID id = player.getUniqueId();
        PlayerInventory inventory = player.getInventory();
        HeldNexus held = equipped.get(id);
        if (held != null) {
            if (!held.onCursor) {
                reconcileUse(player, held);
                returnSurplus(player, held);
            }
            ItemStack current = held.onCursor ? player.getItemOnCursor() : inventory.getItem(held.slot);
            if ((held.onCursor || !empty(current)) && !held.matches(current)) {
                plugin.disablePlacementMode(player);
                return;
            }
        }

        var state = plugin.getValidatedPlacementState(player);
        if (state == null) return;
        int balance = plugin.getPlacementStoredAmount(player, state);
        if (!canUse(player, state, balance)) {
            plugin.disablePlacementMode(player, balance == 0 ? state.material() : null);
            return;
        }

        if (held == null) {
            if (player.getPersistentDataContainer().has(STORED_NEXUS, PersistentDataType.STRING)) {
                recoverInventory(player);
                if (player.getPersistentDataContainer().has(STORED_NEXUS, PersistentDataType.STRING)) {
                    plugin.disablePlacementMode(player);
                    return;
                }
            }
            int slot = findNexusSlot(inventory, equipFromInventory);
            if (slot < 0) {
                plugin.disablePlacementMode(player);
                return;
            }
            held = new HeldNexus(slot, inventory.getItem(slot).clone(), BedrockPlayerDetector.isBedrockPlayer(player));
            equipped.put(id, held);
        }
        showBlock(player, held, state, balance);
    }

    private int findNexusSlot(PlayerInventory inventory, boolean equipFromInventory) {
        int selected = inventory.getHeldItemSlot();
        if (NexusItem.isNexusItem(inventory.getItemInMainHand())) return selected;
        if (NexusItem.isNexusItem(inventory.getItemInOffHand())) return OFFHAND_SLOT;
        if (!equipFromInventory) return -1;

        ItemStack[] storage = inventory.getStorageContents();
        for (int slot = 0; slot < storage.length; slot++) {
            if (!NexusItem.isNexusItem(storage[slot])) continue;
            if (slot < 9) {
                inventory.setHeldItemSlot(slot);
                return slot;
            }
            inventory.setItem(slot, inventory.getItem(selected));
            inventory.setItem(selected, storage[slot]);
            return selected;
        }
        return -1;
    }

    private void showBlock(Player player, HeldNexus held, NexusModeManager.PlacementState state, int balance) {
        boolean unlimited = player.getGameMode() == GameMode.CREATIVE;
        if (!state.equals(held.displayed) || (held.bedrock &&
            (unlimited != held.displayedUnlimited || (!unlimited && balance != held.displayedBalance)))) {
            held.template = placementBlock(state, balance, held.bedrock, unlimited);
            held.displayed = state;
            held.displayedBalance = balance;
            held.displayedUnlimited = unlimited;
            saveBook(player, held);
        }
        var inventory = player.getInventory();
        ItemStack current = held.onCursor ? player.getItemOnCursor() : inventory.getItem(held.slot);
        if (!held.matches(current) || current.getAmount() != 1) {
            if (held.onCursor) player.setItemOnCursor(held.template.clone());
            else inventory.setItem(held.slot, held.template.clone());
        }
        held.amount = 1;
    }

    private static ItemStack placementBlock(NexusModeManager.PlacementState state, int balance, boolean bedrock,
                                            boolean unlimited) {
        ItemStack block = new ItemStack(state.material());
        var meta = block.getItemMeta();
        // The Java item stays identical across placements. Its live balance is shown in the action bar.
        NexusItem.applyPlacementAppearance(meta, state.material(), balance, false, bedrock, unlimited);
        meta.setItemModel(null);
        meta.setEnchantmentGlintOverride(true);
        meta.setMaxStackSize(1);
        meta.getPersistentDataContainer().set(PLACEMENT_PREVIEW, PersistentDataType.BYTE, (byte) 1);
        block.setItemMeta(meta);
        return block;
    }

    private boolean canUse(Player player, NexusModeManager.PlacementState state, int balance) {
        if (state == null || (balance <= 0 && player.getGameMode() != GameMode.CREATIVE) || !isPlacementMaterial(state.material())
            || !plugin.isWorldGroupPlacementAllowed(player)) return false;
        return player.hasPermission("blocknexus.place");
    }

    void restore(Player player) {
        HeldNexus held = equipped.get(player.getUniqueId());
        if (held == null || held.death != null) return;
        transferCustody(player, releaseProjection(player, held), null, null);
    }

    private SavedNexus releaseProjection(Player player, HeldNexus held) {
        if (held.onCursor) {
            finishObservedUse(held, false);
        } else {
            reconcileUse(player, held);
            returnSurplus(player, held);
        }
        equipped.remove(player.getUniqueId());
        return new SavedNexus(held.slot, held.template, held.book);
    }

    private void transferCustody(Player player, SavedNexus saved, PlayerDeathEvent death, ItemStack offered) {
        var inventory = player.getInventory();
        int slot = saved == null ? -1 : returnSlot(player, saved);
        for (int i = 0; i < inventory.getSize(); i++) {
            if (isPlacementPreview(inventory.getItem(i))) inventory.clear(i);
        }
        if (isPlacementPreview(player.getItemOnCursor())) player.setItemOnCursor(null);
        if (saved == null) return;

        var data = player.getPersistentDataContainer();
        if (death != null) {
            List<ItemStack> drops = death.getDrops();
            int offeredIndex = findDeathOffer(drops, offered);
            boolean cancelled = death instanceof Cancellable cancellable && cancellable.isCancelled();
            if (!cancelled && !death.getKeepInventory()) {
                if (offered != null && offeredIndex < 0) {
                    // A death listener took or replaced the real Nexus in the drop list.
                    data.remove(STORED_NEXUS);
                    return;
                }
                ItemStack drop = offered == null ? idleBook(saved.book().clone()) : offered;
                String token = UUID.randomUUID().toString();
                var meta = drop.getItemMeta();
                meta.getPersistentDataContainer().set(DEATH_DROP, PersistentDataType.STRING, token);
                drop.setItemMeta(meta);
                if (offeredIndex < 0) drops.add(drop);
                pendingDeathDrops.put(token, new DeathDrop(death, drop));
                // The snapshot remains authoritative until the drop reaches ItemSpawnEvent.
                return;
            }

            if (offeredIndex >= 0) drops.remove(offeredIndex);
        }

        if (slot < 0) slot = inventory.firstEmpty();
        if (slot < 0) return;

        inventory.setItem(slot, idleBook(saved.book().clone()));
        data.remove(STORED_NEXUS);
    }

    private static int returnSlot(Player player, SavedNexus saved) {
        var inventory = player.getInventory();
        int original = saved.slot();
        ItemStack projection = saved.projection();
        ItemStack originalItem = isPlacementSlot(original) ? inventory.getItem(original) : null;
        if (isPlacementPreview(originalItem) && (projection == null || projection.isSimilar(originalItem))) return original;

        if (projection != null && !projection.isSimilar(player.getItemOnCursor())) {
            for (int slot = 0; slot < inventory.getSize(); slot++) {
                if (isPlacementSlot(slot) && isPlacementPreview(inventory.getItem(slot))
                    && projection.isSimilar(inventory.getItem(slot))) return slot;
            }
        }
        return isPlacementSlot(original) && (empty(originalItem) || isPlacementPreview(originalItem)) ? original : -1;
    }

    private static int findDeathOffer(List<ItemStack> drops, ItemStack offered) {
        if (offered != null) {
            for (int i = 0; i < drops.size(); i++) {
                if (drops.get(i) == offered) return i;
            }
        }
        return -1;
    }

    private static void finishUnspawnedDeathDrop(DeathDrop drop) {
        var event = drop.event();
        ItemStack item = drop.offered();
        var meta = item.getItemMeta();
        if (meta != null && meta.getPersistentDataContainer().has(DEATH_DROP, PersistentDataType.STRING)) {
            meta.getPersistentDataContainer().remove(DEATH_DROP);
            item.setItemMeta(meta);
        }
        if (event.getKeepInventory() || (event instanceof Cancellable cancellable && cancellable.isCancelled())) return;
        if (findDeathOffer(event.getDrops(), item) < 0) {
            // A later death handler took the offer and prevented the vanilla spawn.
            event.getEntity().getPersistentDataContainer().remove(STORED_NEXUS);
        }
    }

    static boolean isPlacementPreview(ItemStack item) {
        return !empty(item) && item.hasItemMeta()
            && item.getItemMeta().getPersistentDataContainer().has(PLACEMENT_PREVIEW, PersistentDataType.BYTE);
    }

    private static boolean empty(ItemStack item) {
        return item == null || item.getType().isAir() || item.getAmount() <= 0;
    }

    private static boolean isPlacementSlot(int slot) {
        return slot >= 0 && slot < 9 || slot == OFFHAND_SLOT;
    }

    private static boolean isHandSlot(PlayerInventory inventory, int slot) {
        return slot == OFFHAND_SLOT || slot == inventory.getHeldItemSlot();
    }

    private static void saveBook(Player player, HeldNexus held) {
        YamlConfiguration snapshot = new YamlConfiguration();
        snapshot.set("slot", held.slot);
        snapshot.set("projection", held.template);
        snapshot.set("nexus", held.book);
        player.getPersistentDataContainer().set(STORED_NEXUS, PersistentDataType.STRING, snapshot.saveToString());
    }

    private YamlConfiguration readBook(String packed) {
        if (packed == null) return null;
        try {
            YamlConfiguration snapshot = new YamlConfiguration();
            snapshot.loadFromString(packed);
            if (NexusItem.isNexusItem(snapshot.getItemStack("nexus"))) return snapshot;
        } catch (InvalidConfigurationException | IllegalArgumentException e) {
            plugin.getLogger().warning("Could not read a saved placement Nexus: " + e.getClass().getSimpleName());
        }
        return null;
    }

    @EventHandler(priority = EventPriority.LOWEST)
    public void onJoin(PlayerJoinEvent event) {
        recoverInventory(event.getPlayer());
    }

    @EventHandler
    public void onRespawn(PlayerRespawnEvent event) {
        recoverInventory(event.getPlayer());
    }

    private void recoverInventory(Player player) {
        if (equipped.containsKey(player.getUniqueId())) return;
        pendingDeathDrops.values().removeIf(drop -> {
            if (!drop.event().getEntity().getUniqueId().equals(player.getUniqueId())) return false;
            finishUnspawnedDeathDrop(drop);
            return true;
        });
        var data = player.getPersistentDataContainer();
        YamlConfiguration snapshot = readBook(data.get(STORED_NEXUS, PersistentDataType.STRING));
        SavedNexus saved = snapshot == null ? null : new SavedNexus(snapshot.getInt("slot", -1),
            snapshot.getItemStack("projection"), snapshot.getItemStack("nexus"));
        transferCustody(player, saved, null, null);

        // Recover placement stacks saved by the previous build, which embedded the Nexus in the item.
        var inv = player.getInventory();
        for (int slot = 0; slot < inv.getSize(); slot++) {
            ItemStack item = inv.getItem(slot);
            if (empty(item) || !item.hasItemMeta()) continue;
            String packed = item.getItemMeta().getPersistentDataContainer().get(STORED_NEXUS, PersistentDataType.STRING);
            if (packed == null) continue;
            YamlConfiguration prior = readBook(packed);
            if (prior != null) inv.setItem(slot, idleBook(prior.getItemStack("nexus")));
        }
    }

    private static ItemStack idleBook(ItemStack book) {
        NexusItem.setGlint(book, false);
        BedrockNexusAppearance.clearAttunement(book);
        return book;
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onQuit(PlayerQuitEvent event) {
        if (plugin.getNexusModeManager().isPlacementModeEnabled(event.getPlayer().getUniqueId())) {
            plugin.disablePlacementMode(event.getPlayer());
        }
    }

    @EventHandler(priority = EventPriority.LOWEST)
    public void onDeath(PlayerDeathEvent event) {
        HeldNexus held = equipped.get(event.getEntity().getUniqueId());
        if (held == null) return;
        held.death = event;
        if (event instanceof Cancellable cancellable && cancellable.isCancelled()) return;

        // Give grave and keep-item plugins the real item in the same death-drop list they already process.
        var drops = event.getDrops();
        if (event.getKeepInventory()) {
            drops.removeIf(NexusPlacementListener::isPlacementPreview);
            return;
        }
        ItemStack book = idleBook(held.book.clone());
        boolean offered = false;
        var iterator = drops.listIterator();
        while (iterator.hasNext()) {
            ItemStack item = iterator.next();
            if (!isPlacementPreview(item)) continue;
            if (!offered && held.matches(item)) {
                iterator.set(book);
                offered = true;
            } else {
                iterator.remove();
            }
        }
        if (!offered) drops.add(book);
        held.deathOffer = book;
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void finishDeath(PlayerDeathEvent event) {
        Player player = event.getEntity();
        HeldNexus held = equipped.get(player.getUniqueId());
        if (held == null || held.death != event) return;

        var drops = event.getDrops();
        drops.removeIf(NexusPlacementListener::isPlacementPreview);
        transferCustody(player, releaseProjection(player, held), event, held.deathOffer);
        plugin.disablePlacementMode(player);
    }

    @EventHandler(ignoreCancelled = true, priority = EventPriority.MONITOR)
    public void onHotbarSwitch(PlayerItemHeldEvent event) {
        Player player = event.getPlayer();
        if (plugin.getNexusModeManager().isPlacementModeEnabled(player.getUniqueId())) refreshSoon(player);
    }

    @EventHandler(priority = EventPriority.HIGH)
    public void onInteract(PlayerInteractEvent event) {
        Action action = event.getAction();
        Player player = event.getPlayer();
        if (action == Action.LEFT_CLICK_BLOCK) {
            if (consumeExitAttack(player)) event.setCancelled(true);
        } else if (action == Action.LEFT_CLICK_AIR) {
            if (consumeExitSwing(player)) event.setCancelled(true);
        } else if (action == Action.RIGHT_CLICK_BLOCK || action == Action.RIGHT_CLICK_AIR) {
            HeldNexus held = heldIn(player, event.getHand(), event.getItem());
            if (held == null) return;
            if (!player.isSneaking() && event.getClickedBlock() != null
                && event.getClickedBlock().getType() == Material.DECORATED_POT) {
                // Pots accept the actual held stack. Sneak-use can still place against the pot.
                event.setCancelled(true);
            } else if ((event.useItemInHand() != Event.Result.DENY || event.useInteractedBlock() != Event.Result.DENY)
                && !observeUse(player, held, interactionLocation(event))) {
                event.setCancelled(true);
            }
        }
    }

    @EventHandler(ignoreCancelled = true, priority = EventPriority.HIGH)
    public void onSwing(PlayerAnimationEvent event) {
        if (consumeExitSwing(event.getPlayer())) event.setCancelled(true);
    }

    @EventHandler(priority = EventPriority.HIGHEST)
    public void onExitBreak(BlockBreakEvent event) {
        if (consumeExitAttack(event.getPlayer())) event.setCancelled(true);
    }

    @EventHandler(priority = EventPriority.HIGHEST)
    public void onExitEntityDamage(EntityDamageByEntityEvent event) {
        DamageCause cause = event.getCause();
        if ((cause == DamageCause.ENTITY_ATTACK || cause == DamageCause.ENTITY_SWEEP_ATTACK)
            && event.getDamager() instanceof Player player && consumeExitAttack(player)) event.setCancelled(true);
    }

    @EventHandler(priority = EventPriority.HIGHEST)
    public void onExitHangingBreak(HangingBreakByEntityEvent event) {
        if (event.getRemover() instanceof Player player && consumeExitAttack(player)) event.setCancelled(true);
    }

    private boolean consumeExitSwing(Player player) {
        if (!player.isSneaking() || !isHoldingBlock(player) || !BedrockPlayerDetector.isBedrockPlayer(player)) {
            return consumeExitAttack(player);
        }

        UUID id = player.getUniqueId();
        HeldNexus held = equipped.get(id);
        long lastUseTick = held.lastUseTick;
        if (held.pendingBedrockSwing || placementTick - lastUseTick <= BEDROCK_SWING_GRACE_TICKS) return false;

        // Geyser can send a punch for a placement swing. The use can arrive on either side of it.
        held.pendingBedrockSwing = true;
        var placement = held.displayed;
        plugin.getServer().getScheduler().runTaskLater(plugin, () -> {
            held.pendingBedrockSwing = false;
            if (equipped.get(id) == held && placement.equals(held.displayed)
                && held.lastUseTick == lastUseTick && isHoldingBlock(player)) {
                plugin.getNexusGUI().exitPlacementFromSneakAttack(player);
            }
        }, BEDROCK_SWING_GRACE_TICKS);
        return false;
    }

    private boolean consumeExitAttack(Player player) {
        NexusGUI gui = plugin.getNexusGUI();
        // The same gesture can report both a swing and a hit after the Nexus is restored.
        if (gui.recentlyExitedPlacement(player)) return plugin.isHoldingNexus(player);
        if (!player.isSneaking() || !isHoldingBlock(player)) return false;
        gui.exitPlacementFromSneakAttack(player);
        return true;
    }

    private HeldNexus heldIn(Player player, EquipmentSlot hand, ItemStack item) {
        HeldNexus held = equipped.get(player.getUniqueId());
        if (held == null || held.onCursor || hand == null) return null;
        int slot = hand == EquipmentSlot.OFF_HAND ? OFFHAND_SLOT : player.getInventory().getHeldItemSlot();
        return held.slot == slot && held.matches(item) ? held : null;
    }

    private static String interactionLocation(PlayerInteractEvent event) {
        var block = event.getClickedBlock();
        if (block == null) return "placement use in " + event.getPlayer().getWorld().getName();
        return "placement use near " + block.getWorld().getName() + " "
            + block.getX() + "," + block.getY() + "," + block.getZ();
    }

    private boolean observeUse(Player player, HeldNexus held, String context) {
        held.lastUseTick = placementTick;
        if (held.displayed != null) {
            plugin.settleBinUse(player, held.displayed.material());
        }
        reconcileUse(player, held);
        var state = plugin.getValidatedPlacementState(player);
        if (!held.displayed.equals(state) || !canUse(player, state, plugin.getPlacementStoredAmount(player, state))) return false;
        if (player.getGameMode() == GameMode.CREATIVE) return true;
        var storage = plugin.getStorageManager();
        var bin = storage.networkBin(player.getUniqueId(), state.material().name());
        held.itemUse = storage.reservePlacementUse(player.getUniqueId(), bin, context);
        return held.itemUse != null;
    }

    @EventHandler(ignoreCancelled = true, priority = EventPriority.HIGH)
    public void onEntityInteract(PlayerInteractEntityEvent event) {
        Player player = event.getPlayer();
        EquipmentSlot hand = event.getHand();
        HeldNexus held = heldIn(player, hand, player.getInventory().getItem(hand));
        if (held == null) return;
        var target = event.getRightClicked();
        if ((target instanceof ItemFrame frame && empty(frame.getItem())) || target instanceof Allay
            || target instanceof ArmorStand || !observeUse(player, held, "placement use on entity " + target.getUniqueId())) {
            event.setCancelled(true);
        }
    }

    @EventHandler(ignoreCancelled = true, priority = EventPriority.HIGH)
    public void onEntityInteractAt(PlayerInteractAtEntityEvent event) {
        onEntityInteract(event);
    }

    @EventHandler(ignoreCancelled = true, priority = EventPriority.HIGHEST)
    public void authorize(BlockPlaceEvent event) {
        Player player = event.getPlayer();
        HeldNexus held = heldIn(player, event.getHand(), event.getItemInHand());
        if (held == null) return;
        var state = plugin.getValidatedPlacementState(player);
        if (!event.canBuild() || !held.displayed.equals(state) || !canUse(player, state, plugin.getPlacementStoredAmount(player, state))) {
            event.setCancelled(true);
        }
    }

    @EventHandler(ignoreCancelled = true, priority = EventPriority.MONITOR)
    public void debit(BlockPlaceEvent event) {
        Player player = event.getPlayer();
        HeldNexus held = heldIn(player, event.getHand(), event.getItemInHand());
        if (held == null || !event.canBuild()) return;
        held.lastUseTick = placementTick;
        if (player.getGameMode() == GameMode.CREATIVE) return;

        var block = event.getBlockPlaced();
        if (held.itemUse != null) {
            finishObservedUse(held, true);
        } else {
            var bin = plugin.getStorageManager().networkBin(player.getUniqueId(), held.displayed.material().name());
            var transfer = plugin.getStorageManager().transfer(player.getUniqueId(), bin, -1, -1,
                "placement " + block.getWorld().getName() + " " + block.getX() + "," + block.getY() + "," + block.getZ(),
                accepted -> accepted);
            if (transfer.accepted() != 1) {
                event.setCancelled(true);
                refreshSoon(player);
                return;
            }
        }
        held.amount--;
        if (plugin.getPlacementStoredAmount(player, held.displayed) > 0) {
            var inventory = player.getInventory();
            ItemStack current = inventory.getItem(held.slot);
            if (empty(current) || held.matches(current)) {
                // Vanilla is about to consume the original stack. Keep a single identical block in the slot.
                inventory.setItem(held.slot, held.template.clone());
                held.amount = 1;
            }
        }
        // Refresh the inventory after vanilla finishes consuming the placed item.
        refreshSoon(player);
    }

    private void reconcileUse(Player player, HeldNexus held) {
        if (held.itemUse == null) return;
        ItemStack current = player.getInventory().getItem(held.slot);
        int remaining = empty(current) ? 0 : held.matches(current) ? current.getAmount() : held.amount - 1;
        // Some native item interactions can consume the preview without a block placement event.
        finishObservedUse(held, remaining < held.amount);
        held.amount = Math.clamp(remaining, 0, held.amount);
    }

    private void finishObservedUse(HeldNexus held, boolean used) {
        var reservation = held.itemUse;
        held.itemUse = null;
        if (reservation != null) plugin.getStorageManager().settlePlacementUse(reservation, used);
    }

    void settleBinUse(Player player, Material material) {
        HeldNexus held = equipped.get(player.getUniqueId());
        if (held != null && held.displayed != null && held.displayed.material() == material) {
            reconcileUse(player, held);
        }
    }

    private void returnSurplus(Player player, HeldNexus held) {
        var inventory = player.getInventory();
        var current = inventory.getItem(held.slot);
        if (!held.matches(current) || current.getAmount() <= held.amount) return;

        // A genuine matching stack may have merged into the temporary slot.
        ItemStack surplus = current.clone();
        surplus.setAmount(current.getAmount() - held.amount);
        ItemStack claimedSlot = current.clone();
        claimedSlot.setAmount(current.getMaxStackSize());
        inventory.setItem(held.slot, claimedSlot);
        var leftovers = inventory.addItem(surplus);
        if (held.amount == 0) {
            inventory.setItem(held.slot, null);
        } else {
            current.setAmount(held.amount);
            inventory.setItem(held.slot, current);
        }
        leftovers.values().forEach(leftover -> player.getWorld().dropItemNaturally(player.getLocation(), leftover));
    }

    private void refreshSoon(Player player) {
        plugin.getServer().getScheduler().runTask(plugin, () -> {
            if (!player.isOnline() || !plugin.getNexusModeManager().isPlacementModeEnabled(player.getUniqueId())) return;
            refresh(player, false);
            if (!plugin.getNexusModeManager().isPlacementModeEnabled(player.getUniqueId())) return;
            if (plugin.isHoldingNexus(player)) plugin.showPlacementActionBar(player);
            else plugin.clearActionBar(player);
        });
    }

    @EventHandler(priority = EventPriority.LOWEST)
    public void onInventoryClick(InventoryClickEvent event) {
        HeldNexus held = equipped.get(event.getWhoClicked().getUniqueId());
        if (held != null && clickDestination(event, held) != NO_MOVE) return;
        if (isPlacementPreview(event.getCursor()) || isPlacementPreview(event.getCurrentItem())
            || (held != null && ((event.getClickedInventory() instanceof PlayerInventory && event.getSlot() == held.slot)
                || swapKeySlot(event) == held.slot))) {
            event.setCancelled(true);
        }
    }

    @EventHandler(ignoreCancelled = true, priority = EventPriority.MONITOR)
    public void trackInventoryClick(InventoryClickEvent event) {
        if (!(event.getWhoClicked() instanceof Player player)) return;
        HeldNexus held = equipped.get(player.getUniqueId());
        if (held != null) trackMove(player, held, clickDestination(event, held));
    }

    private static int clickDestination(InventoryClickEvent event, HeldNexus held) {
        if (event instanceof InventoryCreativeEvent || !(event.getClickedInventory() instanceof PlayerInventory inventory)) {
            return NO_MOVE;
        }
        int slot = event.getSlot();
        if (!isPlacementSlot(slot)) return NO_MOVE;

        ClickType click = event.getClick();
        InventoryAction action = event.getAction();
        if (click == ClickType.LEFT || click == ClickType.RIGHT) {
            if (held.onCursor && held.matches(event.getCursor()) && !isPlacementPreview(event.getCurrentItem())) {
                return switch (action) {
                    case PLACE_ALL, PLACE_ONE, SWAP_WITH_CURSOR -> slot;
                    default -> NO_MOVE;
                };
            }
            if (!held.onCursor && slot == held.slot && held.matches(event.getCurrentItem())
                && !isPlacementPreview(event.getCursor())) {
                return switch (action) {
                    case PICKUP_ALL, PICKUP_HALF, PICKUP_ONE, SWAP_WITH_CURSOR -> CURSOR;
                    default -> NO_MOVE;
                };
            }
            return NO_MOVE;
        }

        int swapSlot = swapKeySlot(event);
        if (held.onCursor || action != InventoryAction.HOTBAR_SWAP || !isPlacementSlot(swapSlot) || slot == swapSlot
            || !held.matches(inventory.getItem(held.slot))) return NO_MOVE;
        if (slot == held.slot && !isPlacementPreview(inventory.getItem(swapSlot))) return swapSlot;
        if (swapSlot == held.slot && !isPlacementPreview(event.getCurrentItem())) return slot;
        return NO_MOVE;
    }

    private static int swapKeySlot(InventoryClickEvent event) {
        return event.getClick() == ClickType.SWAP_OFFHAND ? OFFHAND_SLOT : event.getHotbarButton();
    }

    @EventHandler(ignoreCancelled = true, priority = EventPriority.LOWEST)
    public void onDrag(InventoryDragEvent event) {
        HeldNexus held = equipped.get(event.getWhoClicked().getUniqueId());
        if (held != null && dragDestination(event, held) != NO_MOVE) return;
        var view = event.getView();
        if (isPlacementPreview(event.getOldCursor()) || (held != null && event.getRawSlots().stream().anyMatch(slot ->
            view.getInventory(slot) instanceof PlayerInventory && view.convertSlot(slot) == held.slot))) {
            event.setCancelled(true);
        }
    }

    @EventHandler(ignoreCancelled = true, priority = EventPriority.MONITOR)
    public void trackDrag(InventoryDragEvent event) {
        if (!(event.getWhoClicked() instanceof Player player)) return;
        HeldNexus held = equipped.get(player.getUniqueId());
        if (held != null) trackMove(player, held, dragDestination(event, held));
    }

    private static int dragDestination(InventoryDragEvent event, HeldNexus held) {
        if (!held.onCursor || !held.matches(event.getOldCursor()) || !empty(event.getCursor())
            || event.getNewItems().size() != 1) return NO_MOVE;
        var entry = event.getNewItems().entrySet().iterator().next();
        int rawSlot = entry.getKey();
        var view = event.getView();
        if (!(view.getInventory(rawSlot) instanceof PlayerInventory) || !held.matches(entry.getValue())
            || entry.getValue().getAmount() != 1) return NO_MOVE;
        int slot = view.convertSlot(rawSlot);
        return isPlacementSlot(slot) ? slot : NO_MOVE;
    }

    private void trackMove(Player player, HeldNexus held, int destination) {
        if (destination == NO_MOVE) return;
        if (!held.onCursor) reconcileUse(player, held);
        held.onCursor = destination == CURSOR;
        if (!held.onCursor) held.slot = destination;
        saveBook(player, held);
        refreshSoon(player);
    }

    @EventHandler(priority = EventPriority.LOWEST)
    public void onInventoryClose(InventoryCloseEvent event) {
        if (!(event.getPlayer() instanceof Player player)) return;
        HeldNexus held = equipped.get(player.getUniqueId());
        if (held == null || held.death != null || !held.onCursor) return;
        if (!held.matches(event.getView().getCursor())) {
            plugin.disablePlacementMode(player);
            return;
        }

        PlayerInventory inventory = player.getInventory();
        int slot = held.slot;
        if (!empty(inventory.getItem(slot))) {
            for (int candidate = 0; candidate < 9; candidate++) {
                if (!empty(inventory.getItem(candidate))) continue;
                slot = candidate;
                break;
            }
            if (slot == held.slot && empty(inventory.getItemInOffHand())) slot = OFFHAND_SLOT;
            if (slot == held.slot) {
                plugin.disablePlacementMode(player);
                return;
            }
        }

        event.getView().setCursor(null);
        inventory.setItem(slot, held.template.clone());
        trackMove(player, held, slot);
    }

    @EventHandler(ignoreCancelled = true, priority = EventPriority.HIGHEST)
    public void onDrop(PlayerDropItemEvent event) {
        ItemStack item = event.getItemDrop().getItemStack();
        if (!isPlacementPreview(item)) {
            if (NexusItem.isNexusItem(item)) event.getItemDrop().setItemStack(idleBook(item));
            return;
        }

        Player player = event.getPlayer();
        HeldNexus held = heldIn(player, EquipmentSlot.HAND, item);
        var state = plugin.getNexusModeManager().getPlacementState(player.getUniqueId());
        if (held == null || item.getAmount() != 1 || !held.displayed.equals(state)
            || !empty(player.getInventory().getItem(held.slot))) {
            event.setCancelled(true);
            return;
        }

        // Vanilla temporarily removes the dropped preview from the hand before this event.
        finishObservedUse(held, false);
        plugin.settleBinUse(player, state.material());
        int balance = plugin.getPlacementStoredAmount(player, state);
        if (balance == 0 || !canUse(player, state, balance) || !plugin.isPlacementNodeTracked(player, state.material())) {
            event.setCancelled(true);
            return;
        }

        // Keep the preview intact until the drop is final so a cancelled drop can restore it.
        var bin = plugin.getStorageManager().networkBin(player.getUniqueId(), state.material().name());
        pendingDrops.put(event.getItemDrop().getUniqueId(), new PlacementDrop(player, held, state, bin));
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onDropSpawn(ItemSpawnEvent event) {
        var entity = event.getEntity();
        ItemStack item = entity.getItemStack();
        if (item.hasItemMeta()) {
            String token = item.getItemMeta().getPersistentDataContainer().get(DEATH_DROP, PersistentDataType.STRING);
            if (token != null) {
                confirmDeathDrop(event, item, token);
                return;
            }
        }
        PlacementDrop drop = pendingDrops.remove(entity.getUniqueId());
        if (drop == null) return;

        Player player = drop.player();
        HeldNexus held = drop.held();
        held.amount = 0;
        if (!event.isCancelled()) {
            var transfer = plugin.getStorageManager().transfer(player.getUniqueId(), drop.bin(), -1, -1,
                "placement drop " + entity.getUniqueId(), accepted -> {
                    entity.setItemStack(new ItemStack(drop.state().material(), accepted));
                    return accepted;
                });
            if (transfer.accepted() != 1) event.setCancelled(true);
        }
        refreshSoon(player);
    }

    private void confirmDeathDrop(ItemSpawnEvent event, ItemStack item, String token) {
        DeathDrop drop = pendingDeathDrops.remove(token);
        var meta = item.getItemMeta();
        meta.getPersistentDataContainer().remove(DEATH_DROP);
        item.setItemMeta(meta);
        event.getEntity().setItemStack(item);
        if (drop == null) return;
        if (drop.event().getKeepInventory()) {
            event.setCancelled(true);
        } else if (!event.isCancelled()) {
            drop.event().getEntity().getPersistentDataContainer().remove(STORED_NEXUS);
        }
    }

    @EventHandler(ignoreCancelled = true, priority = EventPriority.HIGHEST)
    public void onSwap(PlayerSwapHandItemsEvent event) {
        Player player = event.getPlayer();
        HeldNexus held = equipped.get(player.getUniqueId());
        if (held != null && isHandSlot(player.getInventory(), held.slot) && handSwapDestination(event, held) == NO_MOVE) {
            event.setCancelled(true);
        }
    }

    @EventHandler(ignoreCancelled = true, priority = EventPriority.MONITOR)
    public void trackHandSwap(PlayerSwapHandItemsEvent event) {
        Player player = event.getPlayer();
        HeldNexus held = equipped.get(player.getUniqueId());
        if (held != null) trackMove(player, held, handSwapDestination(event, held));
    }

    private static int handSwapDestination(PlayerSwapHandItemsEvent event, HeldNexus held) {
        PlayerInventory inventory = event.getPlayer().getInventory();
        if (held.onCursor || !isHandSlot(inventory, held.slot) || !held.matches(inventory.getItem(held.slot))) {
            return NO_MOVE;
        }
        boolean fromOffhand = held.slot == OFFHAND_SLOT;
        ItemStack moved = fromOffhand ? event.getMainHandItem() : event.getOffHandItem();
        ItemStack other = fromOffhand ? event.getOffHandItem() : event.getMainHandItem();
        if (!held.matches(moved) || isPlacementPreview(other)) return NO_MOVE;
        return fromOffhand ? inventory.getHeldItemSlot() : OFFHAND_SLOT;
    }
}
