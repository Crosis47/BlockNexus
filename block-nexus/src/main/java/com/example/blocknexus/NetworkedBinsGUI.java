package com.example.blocknexus;

import org.bukkit.Bukkit;
import org.bukkit.Material;
import org.bukkit.NamespacedKey;
import org.bukkit.OfflinePlayer;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.Listener;
import org.bukkit.event.inventory.InventoryClickEvent;
import org.bukkit.event.inventory.InventoryDragEvent;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.inventory.Inventory;
import org.bukkit.inventory.InventoryHolder;
import org.bukkit.inventory.InventoryView;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.meta.SkullMeta;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;

final class NetworkedBinsGUI implements Listener {
    private static final int ROW_SIZE = 9;
    private static final int PAGE_SIZE = 5 * ROW_SIZE;
    private static final int INVITATIONS_COLUMN = ROW_SIZE - 1;
    private static final String NETWORKING_TITLE = "Node Networking";
    private static final NamespacedKey BUTTON_MODEL = NexusPlugin.nexusKey("networked_bins");
    private static final List<OverdraftMessage> OVERDRAFT_MESSAGES = List.of(
        new OverdraftMessage("You bailed on the %s share owing %s!",
            "Your friends had to cover your tab.", "spotted you %s"),
        new OverdraftMessage("Deficit alert! Your %s node was %s short!",
            "Your teammates had to crowdfund your survival.", "donated %s to your cause"),
        new OverdraftMessage("%s pool overdrawn by %s!",
            "These hardworking players bailed you out.", "funded %s"),
        new OverdraftMessage("Your %s tab closed %s short. The receipt is unimpressed.",
            "Your friends picked up the check.", "chipped in %s"),
        new OverdraftMessage("%s audit complete. You came up %s short, and the math filed a complaint.",
            "Accounting knows who covered the missing blocks.", "covered %s"),
        new OverdraftMessage("You were %2$s short on %1$s. The block brigade got the call.",
            "These were the first responders.", "hauled in %s")
    );
    private final NexusPlugin plugin;
    private final NetworkedBins bins;
    private final ItemStack playerHeadTemplate;

    NetworkedBinsGUI(NexusPlugin plugin) {
        this.plugin = plugin;
        bins = plugin.getStorageManager().networkedBins();
        playerHeadTemplate = createPlayerHeadTemplate();
        Bukkit.getScheduler().runTaskTimer(plugin, this::checkPendingInvitations, 20L, 20L);
    }

    private static final class Menu implements InventoryHolder {
        private final Inventory inventory;
        private final Map<Integer, Runnable> actions = new HashMap<>();
        private final Runnable refresh;
        private MemberPage memberPage;

        Menu(String title, Runnable refresh) {
            this(title, PAGE_SIZE + ROW_SIZE, refresh);
        }

        Menu(String title, int size, Runnable refresh) {
            inventory = Bukkit.createInventory(this, size, title);
            this.refresh = refresh;
        }

        @Override
        public Inventory getInventory() {
            return inventory;
        }

        void set(int slot, ItemStack item, Runnable action) {
            inventory.setItem(slot, item);
            actions.put(slot, action);
        }

        int footerSlot(int column) {
            return inventory.getSize() - ROW_SIZE + column;
        }

        void setFooter(int column, ItemStack item, Runnable action) {
            set(footerSlot(column), item, action);
        }
    }

    private record Entry(ItemStack icon, Runnable action) {}
    private record MemberPage(Material material, NetworkedBins.Bin bin, UUID network, List<UUID> visibleMembers) {}
    private record OverdraftMessage(String headline, String introduction, String contribution) {}

    static ItemStack button() {
        ItemStack item = icon(Material.LEAD, NETWORKING_TITLE,
            "Connect nodes into a Nexus Node Network.",
            "Link with other players to share stored blocks.");
        var meta = item.getItemMeta();
        meta.setItemModel(BUTTON_MODEL);
        item.setItemMeta(meta);
        return item;
    }

    void openFrom(Player player, InventoryView source) {
        transition(player, source, () -> openBins(player, 0));
    }

    void refreshOpenMembership(Player player) {
        InventoryView source = player.getOpenInventory();
        if (source.getTopInventory().getHolder() instanceof Menu menu) transition(player, source, menu.refresh);
    }

    private void openBins(Player player, int requestedPage) {
        List<Entry> entries = new ArrayList<>();
        UUID id = player.getUniqueId();
        List<Material> materials = plugin.getNexusGUI().networkBinMaterials(player);
        int page = pageIndex(materials.size(), requestedPage);
        for (Material material : materials) {
            NetworkedBins.Bin bin = bins.bin(id, material);
            String name = NexusGUI.prettyName(material);
            boolean connected = bins.linked(id, bin);
            ItemStack node = icon(material, name,
                (connected ? "Network balance: " : "Node balance: ") + bins.total(id, bin),
                connected ? "Your node balance: " + bins.own(id, bin) : "Click to invite players.");
            if (connected) NexusItem.setGlint(node, true);
            entries.add(new Entry(node, () -> {
                if (bins.linked(id, bins.bin(id, material))) {
                    openBin(player, material, 0);
                } else {
                    openPlayers(player, material, 0, () -> openBins(player, page));
                }
            }));
        }
        int entriesOnPage = Math.min(PAGE_SIZE, entries.size() - page * PAGE_SIZE);
        int contentSlots = Math.max(1, Math.ceilDiv(entriesOnPage, ROW_SIZE)) * ROW_SIZE;
        int size = BedrockPlayerDetector.isBedrockPlayer(player)
            ? BedrockNexusView.inventorySize(contentSlots) : contentSlots + ROW_SIZE;
        Menu menu = new Menu(NETWORKING_TITLE, size, () -> openBins(player, page));
        fillPage(menu, entries, page, next -> openBins(player, next));
        menu.setFooter(0, NexusGUI.backButton("Back to Nexus"), () -> plugin.getNexusGUI().openPersonalNexus(player));
        menu.setFooter(INVITATIONS_COLUMN, invitationsButton(bins.invitations(id).size()),
            () -> openInvitations(player, 0));
        player.openInventory(menu.inventory);
    }

    private void openBin(Player player, Material material, int page) {
        UUID id = player.getUniqueId();
        NetworkedBins.Bin bin = bins.bin(id, material);
        if (!bins.linked(id, bin)) {
            openBins(player, 0);
            return;
        }
        List<UUID> memberIds = bins.members(id, bin);
        int currentPage = pageIndex(memberIds.size(), page);
        int start = currentPage * PAGE_SIZE;
        Menu menu = new Menu("Node Network Members", () -> openBin(player, material, currentPage));
        menu.memberPage = new MemberPage(material, bin, bins.networkId(id, bin),
            memberIds.subList(start, Math.min(memberIds.size(), start + PAGE_SIZE)));
        List<Entry> members = memberIds.stream()
            .map(member -> new Entry(memberHead(member, bin), null))
            .toList();
        fillPage(menu, members, currentPage, next -> openBin(player, material, next));
        menu.setFooter(0, NexusGUI.backButton("Back"), () -> openBins(player, 0));
        menu.setFooter(4, icon(Material.EMERALD, "Invite a player"),
            () -> openPlayers(player, material, 0, () -> openBin(player, material, currentPage)));
        UUID expectedNetwork = bins.networkId(id, bin);
        menu.setFooter(8, icon(Material.SHEARS, "Disconnect node", "You keep your remaining balance.",
            "Two-member networks dissolve when one leaves."), () -> disconnect(player, material, bin, expectedNetwork));
        player.openInventory(menu.inventory);
    }

    private void disconnect(Player player, Material material, NetworkedBins.Bin bin, UUID expectedNetwork) {
        UUID id = player.getUniqueId();
        if (!inScope(player, material, bin) || !Objects.equals(expectedNetwork, bins.networkId(id, bin))) return;
        InventoryView source = player.getOpenInventory();
        plugin.settleBinUse(player, material);
        var change = bins.leave(id, bin, expectedNetwork, () -> inScope(player, material, bin), this::onMainThread);
        if (!change.isDone()) player.sendMessage("Disconnecting your " + NexusGUI.prettyName(material) + " node...");
        change.thenAccept(result -> {
            if (result.status() != NetworkedBins.Status.COMMITTED) {
                reportFailure(player, result.status(), "disconnect");
                return;
            }
            if (player.isOnline()) {
                player.sendMessage("Node disconnected. You kept " + bins.own(id, bin) + " blocks.");
                if (result.departure().shortfall() > 0) sendDepartureSummary(player, material, result.departure());
                if (inScope(player, material, bin) && plugin.getNexusModeManager().getPlacementMaterial(id) == material) {
                    plugin.disablePlacementMode(player);
                }
                if (player.getOpenInventory() == source && inScope(player, material, bin)) openBins(player, 0);
            }
            for (UUID member : result.members()) {
                if (member.equals(id)) continue;
                Player online = Bukkit.getPlayer(member);
                if (online == null) continue;
                sendOverdraftNotices(online);
                if (result.members().size() == 2) {
                    online.sendMessage("Your " + NexusGUI.prettyName(material) + " network dissolved. Your balance is now private.");
                }
            }
        });
    }

    private void sendDepartureSummary(Player player, Material material, NetworkedBins.Departure departure) {
        OverdraftMessage message = OVERDRAFT_MESSAGES.get(ThreadLocalRandom.current().nextInt(OVERDRAFT_MESSAGES.size()));
        String debt = "\u00A7c" + blockCount(departure.shortfall()) + "\u00A7e";
        player.sendMessage("\u00A76[Nexus] \u00A7e" + message.headline().formatted(NexusGUI.prettyName(material), debt));

        List<StorageManager.OverdraftNotice> contributors = departure.notices().stream()
            .filter(notice -> notice.amount() > 0)
            .toList();
        if (contributors.isEmpty()) {
            player.sendMessage("\u00A77No blocks were available in the other members' balances to cover it.");
            return;
        }

        player.sendMessage("\u00A77" + message.introduction());
        for (var contributor : contributors) {
            String amount = "\u00A7a" + blockCount(contributor.amount()) + "\u00A77";
            player.sendMessage("\u00A78- \u00A7f" + playerName(contributor.recipient()) + "\u00A77 "
                + message.contribution().formatted(amount) + " from their node balance.");
        }
        long uncovered = departure.shortfall() - contributors.stream().mapToLong(StorageManager.OverdraftNotice::amount).sum();
        if (uncovered > 0) {
            player.sendMessage("\u00A77Still uncovered at disconnect \u00A7c" + blockCount(uncovered) + "\u00A77.");
        }
    }

    private static String blockCount(long amount) {
        return amount + (amount == 1 ? " block" : " blocks");
    }

    private ItemStack memberHead(UUID member, NetworkedBins.Bin bin) {
        return playerHead(Bukkit.getOfflinePlayer(member), "\u00A7r\u00A7e", memberLore(member, bin));
    }

    private List<String> memberLore(UUID member, NetworkedBins.Bin bin) {
        NetworkedBins.Activity activity = bins.activity(member, bin);
        int balance = bins.own(member, bin);
        return List.of(
            "\u00A7r\u00A77Network history (includes merges)",
            "\u00A7r\u00A75Deposited: \u00A7f" + activity.deposited(),
            "\u00A7r\u00A75Withdrawn: \u00A7f" + activity.withdrawn(),
            "\u00A7r\u00A75Balance: " + (balance < 0 ? "\u00A7c" : "\u00A7f") + balance);
    }

    void updateOpenMemberBalances(Player player) {
        if (!(player.getOpenInventory().getTopInventory().getHolder() instanceof Menu menu)) return;
        MemberPage page = menu.memberPage;
        UUID playerId = player.getUniqueId();
        if (page == null || !page.bin().equals(bins.bin(playerId, page.material()))
            || !Objects.equals(page.network(), bins.networkId(playerId, page.bin()))) return;

        for (int slot = 0; slot < page.visibleMembers().size(); slot++) {
            ItemStack head = menu.inventory.getItem(slot);
            if (head == null || !(head.getItemMeta() instanceof SkullMeta meta)) continue;
            List<String> lore = memberLore(page.visibleMembers().get(slot), page.bin());
            if (lore.equals(meta.getLore())) continue;
            meta.setLore(lore);
            head.setItemMeta(meta);
            menu.inventory.setItem(slot, head);
        }
    }

    private void openPlayers(Player player, Material material, int page, Runnable back) {
        UUID id = player.getUniqueId();
        NetworkedBins.Bin bin = bins.bin(id, material);
        UUID network = bins.networkId(id, bin);
        List<Entry> entries = Bukkit.getOnlinePlayers().stream()
            .filter(target -> canManage(target) && player.canSee(target)
                && !target.getUniqueId().equals(id)
                && (network == null || !network.equals(bins.networkId(target.getUniqueId(), bin)))
                && bin.equals(bins.bin(target.getUniqueId(), material)))
            .sorted(Comparator.comparing(Player::getName, String.CASE_INSENSITIVE_ORDER))
            .map(target -> {
                UUID targetNetwork = bins.networkId(target.getUniqueId(), bin);
                String action = connectionAction(network, targetNetwork);
                return new Entry(playerHead(target, "", "Invite to " + action + "."), () -> {
                    if (!canManage(target) || !player.canSee(target) || !bin.equals(bins.bin(id, material))
                        || !bin.equals(bins.bin(target.getUniqueId(), material))
                        || !Objects.equals(network, bins.networkId(id, bin))
                        || !Objects.equals(targetNetwork, bins.networkId(target.getUniqueId(), bin))
                        || (network == null && !plugin.getNexusGUI().hasNetworkBin(player, material))) {
                        player.sendMessage("That player or node changed. Review the available connections.");
                        openPlayers(player, material, page, back);
                        return;
                    }
                    if (bins.invite(id, target.getUniqueId(), bin)) {
                        String materialName = NexusGUI.prettyName(material);
                        player.sendMessage("Sent a " + materialName + " connection invitation to " + target.getName() + ".");
                        updateInvitations(target, bins.invitations(target.getUniqueId()));
                    }
                    back.run();
                });
            }).toList();
        Menu menu = new Menu("Invite to " + NexusGUI.prettyName(material), () -> openPlayers(player, material, page, back));
        fillPage(menu, entries, page, next -> openPlayers(player, material, next, back));
        menu.setFooter(0, NexusGUI.backButton("Back"), back);
        player.openInventory(menu.inventory);
    }

    private void openInvitations(Player player, int page) {
        UUID id = player.getUniqueId();
        List<Entry> entries = new ArrayList<>();
        for (NetworkedBins.Invite invite : bins.invitations(id)) {
            Material material = Material.matchMaterial(invite.bin().material());
            if (material == null) continue;
            entries.add(new Entry(icon(material, NexusGUI.prettyName(material), "From " + playerName(invite.sender()),
                "Review invitation."), () -> openInvitation(player, material, invite, page)));
        }
        Menu menu = new Menu("Node Network Invitations", () -> openInvitations(player, page));
        fillPage(menu, entries, page, next -> openInvitations(player, next));
        menu.setFooter(0, NexusGUI.backButton("Back"), () -> openBins(player, 0));
        player.openInventory(menu.inventory);
    }

    private void openInvitation(Player player, Material material, NetworkedBins.Invite invite, int page) {
        UUID id = player.getUniqueId();
        if (!invite.equals(bins.currentInvite(id, invite.id()))) {
            player.sendMessage("That invitation changed or expired.");
            openInvitations(player, page);
            return;
        }

        UUID receivingNetwork = bins.networkId(id, invite.bin());
        boolean available = inScope(player, material, invite.bin());
        Menu menu = new Menu("Node Network Invitation", 3 * ROW_SIZE, () -> openInvitations(player, page));
        menu.set(13, icon(material, NexusGUI.prettyName(material), "From " + playerName(invite.sender()),
            "Invitations expire five minutes after sending."), null);
        menu.setFooter(0, NexusGUI.backButton("Back"), () -> openInvitations(player, page));
        menu.setFooter(3, icon(available ? Material.LIME_DYE : Material.GRAY_DYE, "Accept",
            available ? "Accept to " + connectionAction(invite.network(), receivingNetwork) + "."
                : "Available in the invitation's world group and tracking mode."),
            available ? () -> acceptInvitation(player, material, invite, receivingNetwork, page) : null);
        menu.setFooter(5, icon(Material.BARRIER, "Decline"), () -> {
            if (bins.dismissInvitation(id, invite.id())) player.sendMessage("Invitation declined.");
            openInvitations(player, page);
        });
        player.openInventory(menu.inventory);
    }

    private void checkPendingInvitations() {
        Map<UUID, List<NetworkedBins.Invite>> pending = bins.pendingInvitations();
        for (Player player : Bukkit.getOnlinePlayers()) {
            updateInvitations(player, pending.getOrDefault(player.getUniqueId(), List.of()));
            updateOpenMemberBalances(player);
        }
    }

    @EventHandler
    public void onJoin(PlayerJoinEvent event) {
        Player player = event.getPlayer();
        Bukkit.getScheduler().runTask(plugin, () -> {
            if (!player.isOnline()) return;
            sendOverdraftNotices(player);
            updateInvitations(player, bins.invitations(player.getUniqueId()));
        });
    }

    private void sendOverdraftNotices(Player player) {
        StorageManager storage = plugin.getStorageManager();
        List<StorageManager.OverdraftNotice> notices = storage.takeOverdraftNotices(player.getUniqueId());
        for (var notice : notices) {
            String material = NexusGUI.prettyName(Material.matchMaterial(notice.material()));
            String blocks = notice.amount() == 1 ? " block was" : " blocks were";
            player.sendMessage(notice.amount() + blocks + " taken from your " + material + " node balance to cover "
                + playerName(notice.departed()) + "'s overdraft after they disconnected.");
        }
        storage.acknowledgeOverdraftNotices(notices);
    }

    private void updateInvitations(Player player, List<NetworkedBins.Invite> pending) {
        InventoryView view = player.getOpenInventory();
        if (view.getTopInventory().getHolder() instanceof Menu menu && NETWORKING_TITLE.equals(view.getTitle())) {
            ItemStack button = invitationsButton(pending.size());
            int slot = menu.footerSlot(INVITATIONS_COLUMN);
            if (!button.equals(menu.inventory.getItem(slot))) {
                menu.inventory.setItem(slot, button);
            }
        }

        UUID id = player.getUniqueId();
        if (pending.isEmpty() || !canManage(player)) return;
        if (!plugin.getNexusGUI().hasNormalNexus(player) && !NexusItem.isNexusItem(plugin.getPlacementNexusSnapshot(id))) return;

        List<NetworkedBins.Invite> unread = bins.takeUnreadInvitations(id);
        if (unread.isEmpty()) return;
        if (unread.size() == 1) {
            NetworkedBins.Invite invite = unread.getFirst();
            String material = NexusGUI.prettyName(Material.valueOf(invite.bin().material()));
            player.sendMessage(playerName(invite.sender()) + " invited you to "
                + connectionAction(invite.network(), bins.networkId(id, invite.bin())) + " for " + material
                + ". Open Node Networking → Invitations.");
        } else {
            player.sendMessage("You have " + unread.size() + " new node network invitations. Open Node Networking → Invitations.");
        }
    }

    private static ItemStack invitationsButton(int pending) {
        ItemStack button = icon(Material.PAPER, "Invitations", "Pending: " + pending);
        if (pending > 0) NexusItem.setGlint(button, true);
        return button;
    }

    private static String connectionAction(UUID sendingNetwork, UUID receivingNetwork) {
        if (sendingNetwork == null && receivingNetwork == null) return "start a Nexus Node Network";
        if (sendingNetwork != null && receivingNetwork != null) return "merge both Nexus Node Networks";
        return "connect the standalone node to the existing network";
    }

    private void acceptInvitation(Player player, Material material, NetworkedBins.Invite displayed,
                                  UUID receivingNetwork, int page) {
        UUID id = player.getUniqueId();
        NetworkedBins.Bin bin = displayed.bin();
        if (!inScope(player, material, bin)) return;
        var invite = bins.currentInvite(id, displayed.id());
        InventoryView source = player.getOpenInventory();
        if (!displayed.equals(invite) || !Objects.equals(receivingNetwork, bins.networkId(id, bin))) {
            reportFailure(player, NetworkedBins.Status.CHANGED, "connect");
            openInvitations(player, page);
            return;
        }

        NexusGUI nexus = plugin.getNexusGUI();
        var scope = new NexusPlugin.AdminScope(bin.worldGroup(), bin.mode());
        plugin.settleBinUse(player, material);
        bins.invitationMembers(invite).stream().map(Bukkit::getPlayer).filter(Objects::nonNull)
            .filter(member -> bin.equals(bins.bin(member.getUniqueId(), material))).findFirst()
            .ifPresent(member -> plugin.settleBinUse(member, material));

        var change = bins.accept(id, invite, receivingNetwork, () -> inScope(player, material, bin),
            () -> nexus.hasBoundNetworkNode(invite.sender(), bin, material),
            () -> nexus.hasNormalNexus(player)
                ? plugin.getNexusTrackingManager().networkBinding(plugin.getStorageManager(), scope, id, material) : null,
            this::onMainThread);
        String materialName = NexusGUI.prettyName(material);
        if (!change.isDone()) player.sendMessage("Connecting your " + materialName + " node...");
        change.thenAccept(result -> {
            if (result.status() != NetworkedBins.Status.COMMITTED) {
                reportFailure(player, result.status(), "connect");
                if (result.status() == NetworkedBins.Status.CHANGED && player.isOnline() && player.getOpenInventory() == source
                    && inScope(player, material, bin)) openInvitations(player, page);
                return;
            }
            if (invite.network() != null && receivingNetwork != null) {
                for (UUID member : result.members()) {
                    Player online = Bukkit.getPlayer(member);
                    if (online != null) online.sendMessage("Your " + materialName + " node networks merged into one Nexus Node Network.");
                }
            } else {
                if (player.isOnline()) player.sendMessage("Connected to the " + materialName + " Nexus Node Network.");
                Player inviter = Bukkit.getPlayer(invite.sender());
                if (inviter != null) inviter.sendMessage("Your " + materialName + " node is now connected with " + player.getName() + ".");
            }
            if (player.isOnline() && player.getOpenInventory() == source && inScope(player, material, bin)) openBin(player, material, 0);
        });
    }

    private boolean inScope(Player player, Material material, NetworkedBins.Bin bin) {
        return canManage(player) && bin.equals(bins.bin(player.getUniqueId(), material));
    }

    private void onMainThread(Runnable task) {
        Bukkit.getScheduler().runTask(plugin, task);
    }

    private static void reportFailure(Player player, NetworkedBins.Status status, String action) {
        if (!player.isOnline()) return;
        String message = switch (status) {
            case CHANGED -> "This connection changed. Review Node Networking before trying again.";
            case NO_NODE -> "You need a node for that material or an empty unlocked node.";
            case BUSY -> "A change to these nodes is still pending. Try again once it finishes.";
            case UNAVAILABLE -> "Could not " + action + " your node. Please try again.";
            case COMMITTED -> throw new IllegalArgumentException("A committed change did not fail");
        };
        player.sendMessage(message);
    }

    private static void fillPage(Menu menu, List<Entry> entries, int requested, java.util.function.IntConsumer open) {
        int page = pageIndex(entries.size(), requested);
        int start = page * PAGE_SIZE;
        int end = Math.min(entries.size(), start + PAGE_SIZE);
        for (int index = start; index < end; index++) {
            Entry entry = entries.get(index);
            menu.set(index - start, entry.icon(), entry.action());
        }
        if (page > 0) menu.setFooter(3, NexusGUI.backButton("Previous page"), () -> open.accept(page - 1));
        if (end < entries.size()) menu.setFooter(5, icon(Material.ARROW, "Next page"), () -> open.accept(page + 1));
    }

    private static int pageIndex(int entryCount, int requested) {
        return Math.min(requested, Math.max(0, (entryCount - 1) / PAGE_SIZE));
    }

    @EventHandler
    public void onClick(InventoryClickEvent event) {
        if (!(event.getView().getTopInventory().getHolder() instanceof Menu menu)) return;
        boolean cancelled = event.isCancelled();
        event.setCancelled(true);
        if (cancelled || !(event.getWhoClicked() instanceof Player player) || !BedrockNexusView.isTap(event)
            || !BedrockNexusView.hasEmptyCursor(event)) return;
        Runnable action = menu.actions.get(event.getRawSlot());
        if (action != null) transition(player, event.getView(), action);
    }

    @EventHandler
    public void onDrag(InventoryDragEvent event) {
        if (event.getView().getTopInventory().getHolder() instanceof Menu) event.setCancelled(true);
    }

    private void transition(Player player, InventoryView source, Runnable open) {
        if (plugin.getBedrockMenuTransitions().schedule(player, source, () -> canManage(player), open)) return;
        Bukkit.getScheduler().runTask(plugin, () -> {
            if (player.getOpenInventory() == source && canManage(player)) open.run();
        });
    }

    private boolean canManage(Player player) {
        return player.isOnline() && player.hasPermission("blocknexus.use") && plugin.isWorldGroupUseAllowed(player);
    }

    private static String playerName(UUID player) {
        String name = Bukkit.getOfflinePlayer(player).getName();
        return name == null ? player.toString() : name;
    }

    private static ItemStack createPlayerHeadTemplate() {
        try {
            return Bukkit.getItemFactory().createItemStack(
                "minecraft:player_head[minecraft:tooltip_display={hidden_components:[\"minecraft:profile\"]}]");
        } catch (IllegalArgumentException unsupportedComponent) {
            return new ItemStack(Material.PLAYER_HEAD);
        }
    }

    private ItemStack playerHead(OfflinePlayer player, String nameColor, String... lore) {
        return playerHead(player, nameColor, List.of(lore));
    }

    private ItemStack playerHead(OfflinePlayer player, String nameColor, List<String> lore) {
        String name = player.getName();
        ItemStack head = playerHeadTemplate.clone();
        SkullMeta meta = (SkullMeta) head.getItemMeta();
        meta.setDisplayName(nameColor + (name == null ? player.getUniqueId() : name));
        meta.setLore(lore);
        meta.setOwningPlayer(player);
        head.setItemMeta(meta);
        return head;
    }

    private static ItemStack icon(Material material, String title, String... lore) {
        ItemStack item = new ItemStack(material);
        var meta = item.getItemMeta();
        meta.setDisplayName(title);
        meta.setLore(List.of(lore));
        item.setItemMeta(meta);
        return item;
    }
}
