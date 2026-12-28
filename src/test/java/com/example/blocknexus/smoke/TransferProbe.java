package com.example.blocknexus.smoke;

import com.example.blocknexus.NexusItem;
import com.example.blocknexus.NexusPlugin;
import org.bukkit.Bukkit;
import org.bukkit.GameMode;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.NamespacedKey;
import org.bukkit.entity.Item;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.inventory.CraftItemEvent;
import org.bukkit.event.inventory.ClickType;
import org.bukkit.event.inventory.InventoryAction;
import org.bukkit.event.inventory.InventoryClickEvent;
import org.bukkit.event.inventory.InventoryType;
import org.bukkit.event.player.PlayerDropItemEvent;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.inventory.CraftingInventory;
import org.bukkit.inventory.ItemStack;
import org.bukkit.persistence.PersistentDataType;
import org.bukkit.plugin.java.JavaPlugin;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.UUID;

/** Installed only by PaperTransferRegression in its generated offline server. */
public final class TransferProbe extends JavaPlugin implements Listener {
    private NexusPlugin nexus;
    private Player player;
    private Item ground, result;
    private boolean measuringWorld, saveTick;
    private int worldTicks, slowTicks;
    private double peakMs;
    private final java.util.List<Double> saveTimes = new java.util.ArrayList<>();

    @EventHandler public void saved(org.bukkit.event.world.WorldSaveEvent event) {
        if (measuringWorld && event.getWorld() == player.getWorld()) saveTick = true;
    }
    private final Path saved = Path.of("saved-ground");
    private final boolean skew = Files.exists(Path.of("pickup-skew"));
    private final boolean deposit = Files.exists(Path.of("deposit"));
    private final boolean sustained = Files.exists(Path.of("sustained"));
    private final boolean withdrawal = Files.exists(Path.of("withdrawal"));
    private final boolean upgrade = Files.exists(Path.of("upgrade"));
    private final boolean drop = Files.exists(Path.of("drop"));
    private final boolean savedFirst = Files.exists(Path.of("saved-first"));
    private final boolean sampleReturn = Files.exists(Path.of("sample-return"));
    private final boolean extra = Files.exists(Path.of("sample-extra"));
    private final boolean lifecycle = Files.exists(Path.of("lifecycle"));
    private final boolean bulk = Files.exists(Path.of("bulk"));
    private final boolean paced = Files.exists(Path.of("paced"));
    private boolean pacing;
    private boolean bursting;
    private final boolean[] deposited = new boolean[4];
    private final int[] deposits = new int[4];
    private int tickMoves, burstMoves;

    @Override public void onEnable() {
        if (!Files.isRegularFile(Path.of(".transfer-regression-fixture")))
            throw new IllegalStateException("Only run in a generated transfer test server");
        nexus = (NexusPlugin) Bukkit.getPluginManager().getPlugin("BlockNexus");
        Bukkit.getPluginManager().registerEvents(this, this);
    }

    private final java.util.List<Player> group = new java.util.ArrayList<>();
    private long started, finished;
    private double[] tickMillis;
    private long[][] clickNanos;
    private int rounds, sampled;
    private long drained;

    @EventHandler public void tickEnd(com.destroystokyo.paper.event.server.ServerTickEndEvent event) {
        if (measuringWorld) {
            worldTicks++;
            peakMs = Math.max(peakMs, event.getTickDuration());
            if (event.getTickDuration() > 50) slowTicks++;
            if (saveTick) saveTimes.add(event.getTickDuration());
            saveTick = false;
        }
        if (bursting) {
            if (sampled < tickMillis.length) {
                tickMillis[sampled++] = event.getTickDuration();
                burstMoves += tickMoves;
            }
            tickMoves = 0;
            return;
        }
        if (pacing) {
            checkPacedTick(event.getTickDuration());
            return;
        }
        if (sampled == rounds) return;
        if (sampled + 1 != rounds) throw new AssertionError("Multiple transfer rounds in one tick");
        tickMillis[sampled++] = event.getTickDuration();
        if (sampled == tickMillis.length) {
            Arrays.sort(tickMillis);
            getLogger().info("TRANSFER_TICKS samples=" + sampled + " medianMs=" + tickMillis[(sampled - 1) / 2]
                + " p95Ms=" + tickMillis[(sampled * 95 - 1) / 100] + " maxMs=" + tickMillis[sampled - 1]
                + " over50ms=" + Arrays.stream(tickMillis).filter(ms -> ms > 50).count());
            reportGroup();
        }
    }

    private void reportGroup() {
        if (drained != 0 && sampled == tickMillis.length) {
            getLogger().info("GROUP_COMMITTED elapsedMs=" + (drained - started) / 1_000_000
                + " drainMs=" + (drained - finished) / 1_000_000);
        }
    }

    @EventHandler public void joined(PlayerJoinEvent event) {
        if (Files.exists(Path.of("concurrent"))) {
            if (!event.getPlayer().getName().matches("NexusProbe[0-3]")) return;
            group.add(event.getPlayer());
            if (group.size() == 4) Bukkit.getScheduler().runTaskLater(this, this::setupGroup, 10);
            return;
        }
        if (!event.getPlayer().getName().equals("NexusProbe")) return;
        player = event.getPlayer();
        Bukkit.getScheduler().runTaskLater(this, this::setup, 5);
    }

    private void setup() {
        try {
            var world = lifecycle ? new org.bukkit.WorldCreator("custody").type(org.bukkit.WorldType.FLAT)
                .generateStructures(false).createWorld() : player.getWorld();
            var point = new Location(world, 5.5, 150, 5.5);
            player.teleport(point);
            if (Files.exists(Path.of("world-run-saved"))) {
                player.setCanPickupItems(false);
                Bukkit.getScheduler().runTaskLater(this, () -> {
                    int left = world.getEntitiesByClass(Item.class).stream().map(Item::getItemStack)
                        .filter(stack -> stack.getType() == Material.COBBLESTONE).mapToInt(ItemStack::getAmount).sum();
                    getLogger().info("WORLD_RELOADED ground=" + left + " " + snapshot());
                }, 20);
                return;
            }
            if (Files.exists(Path.of("sample-saved"))) {
                getLogger().info("FILTER_RELOADED inventory=" + samples());
                return;
            }
            if (Files.exists(Path.of("chunk-saved"))) {
                player.setCanPickupItems(false);
                Bukkit.getScheduler().runTaskLater(this, () -> getLogger().info("CHUNK_RELOADED " + chunkState()), 20);
                return;
            }
            if (Files.exists(Path.of("player-saved"))) {
                getLogger().info("PLAYER_RELOADED " + snapshot());
                return;
            }
            if (Files.exists(saved)) {
                player.setCanPickupItems(false);
                if (Files.exists(Path.of("move-ground"))) {
                    world.getChunkAt(-1, 0);
                    if (!world.getBlockAt(21, 150, 5).getType().isAir()) {
                        throw new AssertionError("Unrelated dirty chunk was persisted");
                    }
                }
                var id = UUID.fromString(Files.readString(saved));
                // Check the actual saved entity before it can be collected again.
                Bukkit.getScheduler().runTaskLater(this, () -> {
                    var item = (Item) Bukkit.getEntity(id);
                    int amount = item == null ? 0 : item.getItemStack().getAmount();
                    getLogger().info("RELOADED ground=" + amount + " ledger=" + amount());
                }, 20);
                return;
            }
            world.getBlockAt(5, 149, 5).setType(Material.STONE);
            for (String permission : new String[]{"use", "upgrade", "upgrade.diamond", "autodeposit", "place", "void-filter"})
                player.addAttachment(this, "blocknexus." + permission, true);
            player.setGameMode(GameMode.SURVIVAL);
            player.getInventory().clear();
            player.getInventory().setItem(0, NexusItem.create());
            nexus.getNexusTrackingManager().setSlotMaterial(player.getUniqueId(), 0, Material.COBBLESTONE);
            if (Files.exists(Path.of("world-run"))) {
                player.saveData();
                Files.createFile(Path.of("world-run-saved"));
                Bukkit.getScheduler().runTaskLater(this, () -> worldWave(0), 20);
                return;
            }
            if (lifecycle) {
                blockWriter();
                prepareGround(point);
                touch();
                player.kickPlayer("settlement probe");
                return;
            }
            if (drop || savedFirst || Files.exists(Path.of("place"))) {
                placement();
                return;
            }
            if (sampleReturn || extra || Files.exists(Path.of("sample-insert"))) {
                filter();
                return;
            }
            ItemStack ingredient = NexusItem.create();
            if (deposit || withdrawal || upgrade) {
                if (deposit) player.getInventory().setItem(1, new ItemStack(Material.COBBLESTONE, 3));
                if (withdrawal) nexus.getStorageManager().setAmount(com.example.blocknexus.NexusTrackingManager.TrackingMode.PLAYER,
                    nexus.getWorldGroupName(player), player.getUniqueId(), "COBBLESTONE", 3);
                if (upgrade) player.getInventory().setItem(1, new ItemStack(Material.DIAMOND_BLOCK, 8));
                player.saveData();
                Files.createFile(Path.of("player-saved"));
                if (!upgrade) {
                    nexus.getNexusGUI().openPersonalNexus(player);
                    if (sustained) {
                        cycle(new long[100], 0);
                        return;
                    }
                    var view = player.getOpenInventory();
                    var click = new InventoryClickEvent(view, InventoryType.SlotType.CONTAINER,
                        deposit ? view.getTopInventory().getSize() + 28 : 0, deposit ? ClickType.SHIFT_LEFT : ClickType.RIGHT,
                        deposit ? InventoryAction.MOVE_TO_OTHER_INVENTORY : InventoryAction.PICKUP_HALF, 1);
                    Bukkit.getPluginManager().callEvent(click);
                    if (!click.isCancelled()) throw new AssertionError("menu did not consume click");
                    checkCommit();
                    return;
                }
                ingredient = player.getInventory().getItem(0);
                player.getInventory().clear();
            }
            boolean moved = Files.exists(Path.of("move-ground"));
            if (!upgrade) prepareGround(point);
            if (moved && !ground.teleport(point.clone().subtract(16, 0, 0))) {
                throw new AssertionError("Failed to move item before external save");
            }
            if (skew) {
                world.save(true);
                if (moved) {
                    world.getBlockAt(21, 150, 5).setType(Material.GOLD_BLOCK);
                    if (!ground.teleport(point)) throw new AssertionError("Failed to move pickup");
                }
                Files.writeString(saved, ground.getUniqueId().toString());
                player.saveData();
                touch();
                checkCommit();
                return;
            }
            var table = world.getBlockAt(6, 150, 5);
            table.setType(Material.CRAFTING_TABLE);
            var grid = (CraftingInventory) player.openWorkbench(table.getLocation(), false).getTopInventory();
            var matrix = new ItemStack[9];
            Arrays.setAll(matrix, i -> new ItemStack(Material.DIAMOND_BLOCK));
            matrix[4] = ingredient;
            grid.setMatrix(matrix);
            Bukkit.getScheduler().runTaskLater(this, () -> {
                if (NexusItem.getSlots(grid.getResult()) != 2) throw new AssertionError("upgrade unavailable");
                player.sendMessage(upgrade ? "Nexus craft probe skew shift" : "Nexus craft probe gap drop");
            }, 4);
        } catch (Exception failure) {
            throw new IllegalStateException(failure);
        }
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void quitting(org.bukkit.event.player.PlayerQuitEvent event) {
        if (!lifecycle || !event.getPlayer().equals(player)) return;
        var world = player.getWorld();
        Bukkit.getScheduler().runTaskLater(this, () -> {
            if (player.isOnline() || !Bukkit.unloadWorld(world, true)) throw new AssertionError("unload failed");
            Bukkit.getPluginManager().disablePlugin(nexus);
            getLogger().info("QUIT_UNLOAD_DISABLE");
        }, 1);
    }

    private void placement() throws Exception {
        var world = player.getWorld();
        player.setCanPickupItems(false);
        world.getBlockAt(7, 149, 5).setType(Material.STONE);
        world.save();
        player.saveData();
        Files.createFile(Path.of("chunk-saved"));
        var storage = nexus.getStorageManager();
        storage.setAmount(com.example.blocknexus.NexusTrackingManager.TrackingMode.PLAYER,
            nexus.getWorldGroupName(player), player.getUniqueId(), "COBBLESTONE", 3);
        if (savedFirst) blockWriter();
        player.getInventory().setHeldItemSlot(0);
        nexus.enablePlacementMode(player, Material.COBBLESTONE);
        Bukkit.getScheduler().runTaskLater(this, () -> {
            if (player.getInventory().getItemInMainHand().getType() != Material.COBBLESTONE)
                throw new AssertionError("no placement projection");
            player.sendMessage(drop ? "Nexus placement probe drop" : "Nexus placement probe place 7 149 5");
            checkPlacement();
        }, 4);
    }

    // A test-only barrier before SQL. Only an interrupt or timeout can release this worker.
    private void blockWriter() throws Exception {
        var storage = nexus.getStorageManager();
        var method = storage.getClass().getDeclaredMethod("databaseWriter");
        method.setAccessible(true);
        var writer = (java.util.concurrent.Executor) method.invoke(storage);
        writer.execute(() -> {
            try {
                new java.util.concurrent.CountDownLatch(1).await(60, java.util.concurrent.TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        });
    }

    private String chunkState() {
        var world = player.getWorld();
        int physical = drop ? world.getEntitiesByClass(Item.class).stream().map(Item::getItemStack)
            .filter(stack -> stack.getType() == Material.COBBLESTONE).mapToInt(ItemStack::getAmount).sum()
            : world.getBlockAt(7, 150, 5).getType() == Material.COBBLESTONE ? 1 : 0;
        return "physical=" + physical + " ledger=" + amount();
    }

    private void checkPlacement() {
        try (var files = Files.list(nexus.getDataFolder().toPath().resolve("transfer-outbox"))) {
            long records = files.filter(p -> p.toString().endsWith(".ready") || p.toString().endsWith(".intent")).count();
            if (!chunkState().equals("physical=1 ledger=2") || records != (savedFirst ? 2 : 0)) {
                Bukkit.getScheduler().runTaskLater(this, this::checkPlacement, 1);
                return;
            }
            if (savedFirst) Bukkit.dispatchCommand(Bukkit.getConsoleSender(), "save-all flush");
            getLogger().info("CHUNK_BEFORE " + chunkState());
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private int samples() {
        return player.getInventory().all(Material.FLINT).values().stream().mapToInt(ItemStack::getAmount).sum();
    }

    private void filter() throws Exception {
        player.getInventory().setItem(1, new ItemStack(Material.FLINT, extra ? 2 : 1));
        player.saveData();
        Files.createFile(Path.of("sample-saved"));
        nexus.getNexusGUI().openPersonalNexus(player);
        nexus.getNexusGUI().openTrashFilterPanel(player);
        Bukkit.getScheduler().runTaskLater(this, () -> editSample(false), 4);
    }

    private void editSample(boolean clear) {
        var view = player.getOpenInventory();
        if (!clear) {
            view.setCursor(player.getInventory().getItem(1));
            player.getInventory().setItem(1, null);
        }
        var event = new InventoryClickEvent(view, InventoryType.SlotType.CONTAINER, 0, ClickType.LEFT,
            clear ? InventoryAction.PICKUP_ALL : InventoryAction.SWAP_WITH_CURSOR, 1);
        Bukkit.getPluginManager().callEvent(event);
        if (!event.isCancelled() || (extra ? !view.getCursor().equals(new ItemStack(Material.FLINT))
            : !view.getCursor().getType().isAir())) throw new AssertionError("filter click");
        Bukkit.getScheduler().runTaskLater(this, () -> checkSample(clear), 1);
    }

    private void checkSample(boolean clear) {
        var slot = player.getOpenInventory().getTopInventory().getItem(0);
        if (clear ? samples() != 1 || slot != null : samples() != 0 || slot == null || slot.getType() != Material.FLINT) {
            Bukkit.getScheduler().runTaskLater(this, () -> checkSample(clear), 1);
        } else if (sampleReturn && !clear) {
            player.saveData();
            editSample(true);
        } else {
            getLogger().info("FILTER_BEFORE inventory=" + samples());
        }
    }

    private void prepareGround(Location point) {
        ground = point.getWorld().dropItem(point, new ItemStack(Material.COBBLESTONE, 3));
        ground.setGravity(false);
        ground.setVelocity(new org.bukkit.util.Vector());
        ground.setPickupDelay(3000);
    }

    private String snapshot() {
        var inv = player.getInventory();
        var material = upgrade ? Material.DIAMOND_BLOCK : Material.COBBLESTONE;
        int items = inv.all(material).values().stream().mapToInt(ItemStack::getAmount).sum();
        int ledger = upgrade ? nexus.getStorageManager().getUpgradedSlots(player.getUniqueId()) : amount();
        return "inventory=" + items + " ledger=" + ledger;
    }

    // Schedule an actual collision inside the reserved window, without calling storage or the listener.
    private void worldWave(int wave) {
        measuringWorld = true;
        try {
            for (int i = 1; i <= 2; i++) {
                prepareGround(player.getLocation());
                touch(3 * (wave * 2 + i));
            }
            if (wave == 49) checkCommit();
            else Bukkit.getScheduler().runTaskLater(this, () -> worldWave(wave + 1), 4);
        } catch (Exception failure) {
            throw new IllegalStateException(failure);
        }
    }

    private void touch() throws Exception {
        touch(3);
    }

    private void touch(int expected) throws Exception {
        ground.setPickupDelay(0);
        Object entity = ground.getClass().getMethod("getHandle").invoke(ground);
        Object target = player.getClass().getMethod("getHandle").invoke(player);
        String touch = Boolean.getBoolean("blocknexus.test.spigot") ? "a_" : "playerTouch";
        Arrays.stream(entity.getClass().getMethods())
            .filter(m -> m.getName().equals(touch) && m.getParameterCount() == 1
                && m.getParameterTypes()[0].isInstance(target)).findFirst().orElseThrow().invoke(entity, target);
        if (ground.isValid() || amount() != expected) throw new AssertionError("pickup not admitted");
    }

    private int amount() {
        return nexus.getStorageManager().getAmount(player.getUniqueId(), "COBBLESTONE");
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void craft(CraftItemEvent event) throws Exception {
        if (!event.getWhoClicked().equals(player) || !NexusItem.isNexusItem(event.getCurrentItem())) return;
        if (upgrade) Bukkit.getScheduler().runTaskLater(this, this::checkCommit, 2);
        else touch();
    }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void label(PlayerDropItemEvent event) {
        if (!event.getPlayer().equals(player) || !NexusItem.isNexusItem(event.getItemDrop().getItemStack())) return;
        // A cooperating plugin adds its own provenance tag to the delivered result.
        result = event.getItemDrop();
        var stack = result.getItemStack();
        var meta = stack.getItemMeta();
        meta.getPersistentDataContainer().set(new NamespacedKey(this, "origin"), PersistentDataType.STRING, "workbench");
        stack.setItemMeta(meta);
        result.setItemStack(stack);
        result.setPickupDelay(3000);
        Bukkit.getScheduler().runTaskLater(this, () -> {
            if (!result.isValid() || result.getItemStack().getAmount() != 1 || NexusItem.getSlots(result.getItemStack()) != 2
                || !(player.getOpenInventory().getTopInventory() instanceof CraftingInventory grid)
                || Arrays.stream(grid.getMatrix()).anyMatch(i -> i != null && !i.getType().isAir()))
                throw new AssertionError("craft delivery evidence missing");
            checkCommit();
        }, 2);
    }

    private void checkBulkInventory(boolean deposited) {
        var inventory = player.getInventory();
        var protectedStack = inventory.getItem(2);
        if (protectedStack == null || protectedStack.getType() != Material.COBBLESTONE
            || protectedStack.getAmount() != 7 || !"Reserved".equals(protectedStack.getItemMeta().getDisplayName())
            || !snapshot().equals(deposited ? "inventory=7 ledger=3" : "inventory=10 ledger=0")) {
            throw new AssertionError("Bulk custody failure for " + player.getName() + " " + snapshot());
        }
    }

    private void setupGroup() {
        boolean reload = Files.exists(Path.of("group-saved"));
        int x = 0;
        for (Player participant : group) {
            player = participant;
            if (reload) {
                if (bulk) {
                    if (!player.isOnline()) throw new AssertionError(player.getName());
                    checkBulkInventory(false);
                    continue;
                }
                if (!player.isOnline() || !snapshot().equals("inventory=3 ledger=0"))
                    throw new AssertionError(player.getName() + " " + snapshot());
                continue;
            }
            player.getWorld().getBlockAt(x, 149, 5).setType(Material.STONE);
            player.teleport(new Location(player.getWorld(), x + 0.5, 150, 5.5));
            x += 2;
            player.addAttachment(this, "blocknexus.use", true);
            player.setGameMode(GameMode.SURVIVAL);
            player.getInventory().clear();
            player.getInventory().setItem(0, NexusItem.create());
            player.getInventory().setItem(1, new ItemStack(Material.COBBLESTONE, 3));
            if (bulk) {
                var protectedStack = new ItemStack(Material.COBBLESTONE, 7);
                protectedStack.editMeta(meta -> meta.setDisplayName("Reserved"));
                player.getInventory().setItem(2, protectedStack);
                player.getInventory().setItem(1, new ItemStack(Material.COBBLESTONE, 1));
                player.getInventory().setItem(35, new ItemStack(Material.COBBLESTONE, 2));
            }
            nexus.getNexusTrackingManager().setSlotMaterial(player.getUniqueId(), 0, Material.COBBLESTONE);
            player.saveData();
            nexus.getNexusGUI().openPersonalNexus(player);
        }
        if (reload) getLogger().info("GROUP_RELOADED");
        else {
            try {
                tickMillis = new double[Integer.parseInt(Files.readString(Path.of("concurrent")))];
                clickNanos = new long[2][tickMillis.length * group.size()];
            } catch (java.io.IOException failure) {
                throw new java.io.UncheckedIOException(failure);
            }
            if (Files.exists(Path.of("burst"))) {
                if (Files.exists(Path.of("timer-check"))) checkTimeLimit();
                else startBurst();
            } else if (paced) {
                tickMillis = new double[4 * tickMillis.length];
                staleRequests();
            } else {
                started = System.nanoTime();
                cycle(new long[tickMillis.length], 0);
            }
        }
    }

    private void checkTimeLimit() {
        // Consume one slot with an empty bulk withdrawal. A late deposit must wait
        // even though the count budget still has one slot left.
        pacedClick(group.get(0), false, ClickType.SHIFT_RIGHT);
        long start = System.nanoTime();
        while (System.nanoTime() - start < 20_000_000L) {
            java.util.concurrent.locks.LockSupport.parkNanos(1_000_000L);
        }
        player = group.get(1);
        pacedClick(player, true, ClickType.SHIFT_LEFT);
        if (!snapshot().equals("inventory=3 ledger=0")) throw new AssertionError("Late deposit ran immediately");
        player.closeInventory();
        Bukkit.getScheduler().runTaskLater(this, () -> {
            player = group.get(1);
            if (!snapshot().equals("inventory=3 ledger=0")) throw new AssertionError("Closed view moved items");
            nexus.getNexusGUI().openPersonalNexus(player);
            getLogger().info("MENU_TIMER_PASS");
            startBurst();
        }, 2);
    }

    private void startBurst() {
        started = System.nanoTime();
        bursting = true;
        burstTick(0);
    }

    private void observeBurst(int index) {
        player = group.get(index);
        String state = snapshot();
        boolean inNode = state.equals("inventory=0 ledger=3");
        if (!player.isOnline() || !inNode && !state.equals("inventory=3 ledger=0"))
            throw new AssertionError("Burst custody " + state);
        if (deposited[index] == inNode) return;
        if (++tickMoves > 2) throw new AssertionError("Exceeded two starts per tick");
        deposited[index] = inNode;
        if (inNode) deposits[index]++;
    }

    private void burstTick(int index) {
        for (int i = 0; i < 4; i++) {
            observeBurst(i); // Include work drained before this tick's new clicks.
            if (index < 100) {
                pacedClick(group.get(i), true, ClickType.SHIFT_LEFT);
                observeBurst(i);
                pacedClick(group.get(i), false, ClickType.RIGHT);
                observeBurst(i);
            } else if (index == 104 && deposited[i]) {
                // Finish with empty ledgers after the burst queue has drained.
                pacedClick(group.get(i), false, ClickType.RIGHT);
                observeBurst(i);
            }
        }
        if (index < 108) {
            Bukkit.getScheduler().runTaskLater(this, () -> burstTick(index + 1), 1);
            return;
        }
        bursting = false;
        rounds = sampled;
        finished = System.nanoTime();
        if (sampled != 100 || burstMoves < 100 || burstMoves > 200) throw new AssertionError("Burst progress " + burstMoves);
        for (int i = 0; i < 4; i++) {
            if (deposited[i]) throw new AssertionError("Burst withdrawal missing");
            getLogger().info("BURST_DEPOSITS " + group.get(i).getName() + "=" + deposits[i]);
        }
        Arrays.sort(tickMillis);
        getLogger().info("TRANSFER_BURST clicks=800 movements=" + burstMoves + " medianMs=" + tickMillis[49]
            + " p95Ms=" + tickMillis[94] + " maxMs=" + tickMillis[99]
            + " over50ms=" + Arrays.stream(tickMillis).filter(ms -> ms > 50).count());
        checkCommit();
    }

    private void pacedClick(Player target, boolean offer, ClickType click) {
        var view = target.getOpenInventory();
        var event = new InventoryClickEvent(view, InventoryType.SlotType.CONTAINER,
            offer ? view.getTopInventory().getSize() + 28 : 0, click,
            click == ClickType.RIGHT ? InventoryAction.PICKUP_HALF : InventoryAction.MOVE_TO_OTHER_INVENTORY, 1);
        Bukkit.getPluginManager().callEvent(event);
        if (!event.isCancelled()) throw new AssertionError("Unprotected paced click");
    }

    private void staleRequests() {
        // Use both immediate slots on empty bulk withdrawals, which cannot unbind nodes.
        for (int i = 0; i < 2; i++) pacedClick(group.get(i), false, ClickType.SHIFT_RIGHT);
        for (int i = 2; i < 4; i++) pacedClick(group.get(i), true, ClickType.SHIFT_LEFT);
        group.get(2).getInventory().setItem(1, new ItemStack(Material.COBBLESTONE, 4));
        group.get(3).closeInventory();
        Bukkit.getScheduler().runTaskLater(this, () -> {
            for (int i = 0; i < 4; i++) {
                player = group.get(i);
                if (!snapshot().equals("inventory=" + (i == 2 ? 4 : 3) + " ledger=0"))
                    throw new AssertionError("Stale click moved items " + snapshot());
            }
            group.get(2).getInventory().setItem(1, new ItemStack(Material.COBBLESTONE, 3));
            nexus.getNexusGUI().openPersonalNexus(group.get(3));
            staleBindingsAndCursor();
        }, 2);
    }

    private void staleBindingsAndCursor() {
        for (int i = 0; i < 2; i++) pacedClick(group.get(i), false, ClickType.SHIFT_RIGHT);
        for (int i = 2; i < 4; i++) pacedClick(group.get(i), true, ClickType.SHIFT_RIGHT);
        var owner = group.get(2).getUniqueId();
        nexus.getNexusTrackingManager().setSlotMaterial(owner, 0, Material.DIRT);
        group.get(3).setItemOnCursor(new ItemStack(Material.PAPER, 2));
        Bukkit.getScheduler().runTaskLater(this, () -> {
            for (Player participant : group) {
                player = participant;
                if (!snapshot().equals("inventory=3 ledger=0")) throw new AssertionError("Stale bulk click " + snapshot());
            }
            var cursor = group.get(3).getItemOnCursor();
            if (cursor.getType() != Material.PAPER || cursor.getAmount() != 2) throw new AssertionError("Changed cursor");
            group.get(3).setItemOnCursor(null);
            nexus.getNexusTrackingManager().setSlotMaterial(owner, 0, Material.COBBLESTONE);
            getLogger().info("PACED_STALE_PASS");
            started = System.nanoTime();
            pacing = true;
            pacedWave();
        }, 2);
    }

    private void pacedWave() {
        boolean offer = sampled % 4 == 0;
        for (Player participant : group) pacedClick(participant, offer, offer ? ClickType.SHIFT_LEFT : ClickType.RIGHT);
    }

    private void checkPacedTick(double millis) {
        boolean deposit = sampled % 4 < 2;
        for (int i = 0; i < 4; i++) {
            player = group.get(i);
            boolean moved = i < 2 || sampled % 2 == 1;
            String expected = moved == deposit ? "inventory=0 ledger=3" : "inventory=3 ledger=0";
            if (!player.isOnline() || !snapshot().equals(expected)) {
                pacing = false;
                throw new AssertionError("paced tick=" + sampled + " participant=" + i + " " + snapshot());
            }
        }
        tickMillis[sampled++] = millis;
        if (sampled == tickMillis.length) {
            pacing = false;
            rounds = sampled;
            finished = System.nanoTime();
            Arrays.sort(tickMillis);
            getLogger().info("TRANSFER_PACED samples=" + sampled + " movements=" + sampled * 2
                + " medianMs=" + tickMillis[(sampled - 1) / 2] + " p95Ms=" + tickMillis[(sampled * 95 - 1) / 100]
                + " maxMs=" + tickMillis[sampled - 1] + " over50ms=" + Arrays.stream(tickMillis).filter(ms -> ms > 50).count());
            checkCommit();
        } else if (sampled % 2 == 0) {
            Bukkit.getScheduler().runTask(this, this::pacedWave);
        }
    }

    private void pair(int index, int participant) {
        for (int move = 0; move < 2; move++) {
            boolean offer = move == 0;
            var view = player.getOpenInventory();
            var click = new InventoryClickEvent(view, InventoryType.SlotType.CONTAINER,
                offer ? view.getTopInventory().getSize() + 28 : 0,
                bulk ? ClickType.SHIFT_RIGHT : offer ? ClickType.SHIFT_LEFT : ClickType.RIGHT,
                offer || bulk ? InventoryAction.MOVE_TO_OTHER_INVENTORY : InventoryAction.PICKUP_HALF, 1);
            long before = System.nanoTime();
            Bukkit.getPluginManager().callEvent(click);
            if (clickNanos != null) clickNanos[move][index * group.size() + participant] = System.nanoTime() - before;
            if (bulk) {
                if (!click.isCancelled()) throw new AssertionError("Uncancelled bulk click");
                checkBulkInventory(offer);
                continue;
            }
            String expected = offer ? "inventory=0 ledger=3" : "inventory=3 ledger=0";
            if (!click.isCancelled() || !snapshot().equals(expected)) {
                throw new AssertionError("cycle=" + index + " move=" + move + " " + snapshot());
            }
        }
    }

    private void cycle(long[] times, int index) {
        long start = System.nanoTime();
        if (group.isEmpty()) pair(index, 0);
        int position = 0;
        for (Player participant : group) {
            player = participant;
            if (!player.isOnline()) throw new AssertionError(player.getName());
            pair(index, position++);
        }
        finished = System.nanoTime();
        times[index] = finished - start;
        if (!group.isEmpty()) rounds++;
        if (index + 1 < times.length) {
            Bukkit.getScheduler().runTaskLater(this, () -> cycle(times, index + 1), 1);
        } else {
            Arrays.sort(times);
            if (clickNanos != null) {
                for (int move = 0; move < clickNanos.length; move++) {
                    long[] samples = clickNanos[move];
                    Arrays.sort(samples);
                    int n = samples.length;
                    getLogger().info("TRANSFER_CLICK " + (move == 0 ? "deposit" : "withdraw") + " samples=" + n
                        + " medianNs=" + samples[(n - 1) / 2] + " p95Ns=" + samples[(n * 95 - 1) / 100]
                        + " maxNs=" + samples[n - 1] + " over50ms=" + Arrays.stream(samples).filter(t -> t > 50_000_000).count());
                }
            }
            getLogger().info("TRANSFER_CYCLES pairs=" + times.length * Math.max(1, group.size()) + " medianNs=" + times[(times.length - 1) / 2]
                + " p95Ns=" + times[(times.length * 95 - 1) / 100] + " maxNs=" + times[times.length - 1]
                + " over50ms=" + Arrays.stream(times).filter(n -> n > 50_000_000).count());
            checkCommit();
        }
    }

    private void checkCommit() {
        var dir = nexus.getDataFolder().toPath().resolve("transfer-outbox");
        try (var files = Files.list(dir)) {
            var names = files.map(p -> p.getFileName().toString()).toList();
            if (names.stream().filter(n -> n.endsWith(".ready")).count() != (result == null ? 0 : 1)
                || names.stream().filter(n -> n.endsWith(".intent")).count() != (result == null ? 0 : 2)) {
                Bukkit.getScheduler().runTaskLater(this, this::checkCommit, 1);
                return;
            }
            if (!group.isEmpty()) {
                drained = System.nanoTime();
                Files.createFile(Path.of("group-saved"));
                reportGroup();
                return;
            }
            if (deposit || withdrawal || upgrade) {
                getLogger().info("PLAYER_COMMITTED " + snapshot());
                return;
            }
            if (measuringWorld) {
                if (saveTick) {
                    Bukkit.getScheduler().runTaskLater(this, this::checkCommit, 1);
                    return;
                }
                measuringWorld = false;
                saveTimes.sort(Double::compare);
                if (!snapshot().equals("inventory=0 ledger=300") || !saveTimes.isEmpty()) throw new AssertionError(snapshot() + " unexpected world saves=" + saveTimes.size());
                getLogger().info("WORLD_BATCH ticks=" + worldTicks + " over50=" + slowTicks + " saves=" + saveTimes.size()
                    + " peakMs=" + peakMs + " saveTicksMs=" + saveTimes);
                return;
            }
            if (amount() != 3 || ground.isValid()) throw new AssertionError("unexpected custody");
            getLogger().info("TRANSFER_CONFIRMED ground=0 ledger=3 delivered=" + (result == null ? 0 : 1));
        } catch (Exception failure) {
            throw new IllegalStateException(failure);
        }
    }
}
