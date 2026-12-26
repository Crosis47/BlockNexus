package com.example.blocknexus;

import org.bukkit.Bukkit;
import org.bukkit.Material;
import org.bukkit.NamespacedKey;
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
import java.util.Set;
import java.util.function.BiConsumer;
import java.util.function.IntConsumer;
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
    private final PlayerIdentities identities;
    private final ItemStack playerHeadTemplate;

    NetworkedBinsGUI(NexusPlugin plugin) {
        this.plugin = plugin;
        bins = plugin.getStorageManager().networkedBins();
        identities = plugin.playerIdentities();
        playerHeadTemplate = createPlayerHeadTemplate();
        Bukkit.getScheduler().runTaskTimer(plugin, this::checkPendingInvitations, 20L, 20L);
    }

    private final class Menu implements InventoryHolder {
        private final NexusMenuSession session;
        private final Inventory inventory;
        private final MenuCells cells;
        private final Map<Integer, NetworkAction> actions = new HashMap<>();
        private final Runnable refresh;
        private MemberPage memberPage;
        private List<Material> visibleNodes;

        Menu(Player viewer, String title, Runnable refresh) {
            this(viewer, title, PAGE_SIZE + ROW_SIZE, refresh);
        }

        Menu(Player viewer, String title, int size, Runnable refresh) {
            session = NexusMenuSession.open(plugin, viewer);
            inventory = Bukkit.createInventory(this, size, title);
            cells = new MenuCells(inventory);
            this.refresh = refresh;
        }

        @Override
        public Inventory getInventory() {
            return inventory;
        }

        void set(int slot, ItemStack item, NetworkAction action) {
            inventory.setItem(slot, item);
            if (action != null) actions.put(slot, action);
        }

        int footerSlot(int column) {
            return inventory.getSize() - ROW_SIZE + column;
        }

        void setFooter(int column, ItemStack item, NetworkAction action) {
            set(footerSlot(column), item, action);
        }
    }

    private sealed interface NetworkAction permits Navigate, OpenNode, InvitePlayer, AcceptInvite, DeclineInvite, Disconnect {}

    private record Navigate(Runnable open) implements NetworkAction {}
    private record OpenNode(Material material, Runnable back) implements NetworkAction {}
    private record InvitePlayer(Material material, NetworkedBins.Bin bin, UUID target, UUID sendingNetwork,
                                UUID targetNetwork, Runnable refresh, Runnable back) implements NetworkAction {}
    private record AcceptInvite(Material material, NetworkedBins.Invite displayed, UUID receivingNetwork,
                                Runnable back) implements NetworkAction {}
    private record DeclineInvite(NetworkedBins.Invite displayed, Runnable back) implements NetworkAction {}
    private record Disconnect(Material material, NetworkedBins.Bin bin, UUID network,
                              Runnable back) implements NetworkAction {}

    private record Page<T>(int index, int total, List<T> rows) {
        static <T> Page<T> of(List<T> entries, int requested) {
            int total = Math.max(1, Math.ceilDiv(entries.size(), PAGE_SIZE));
            int page = Math.clamp(requested, 0, total - 1);
            int start = page * PAGE_SIZE;
            return new Page<>(page, total, entries.subList(start, Math.min(entries.size(), start + PAGE_SIZE)));
        }
    }

    private record NodeBalance(boolean linked, long total, int own) {}
    record MemberBalance(NetworkedBins.Activity activity, int own) {
        String adjustments() {
            long difference = own - (activity.deposited() - activity.withdrawn());
            return difference > 0 ? "+" + difference : Long.toString(difference);
        }
    }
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

    void openFrom(Player player, InventoryView source, Runnable backToNexus) {
        transition(player, source, () -> openBins(player, 0, backToNexus));
    }

    static boolean ownsView(InventoryView view) {
        return view.getTopInventory().getHolder() instanceof Menu;
    }

    void refreshOpenMembership(Player player) {
        InventoryView source = player.getOpenInventory();
        if (source.getTopInventory().getHolder() instanceof Menu menu && canUseMenu(player, menu.session)) {
            transition(player, source, menu.refresh);
        }
    }

    private void openBins(Player player, int requestedPage, Runnable back) {
        UUID id = player.getUniqueId();
        var page = Page.of(plugin.getNexusGUI().networkBinMaterials(player), requestedPage);
        Runnable backToBins = () -> openBins(player, page.index(), back);
        int contentSlots = Math.max(1, Math.ceilDiv(page.rows().size(), ROW_SIZE)) * ROW_SIZE;
        int size = BedrockPlayerDetector.isBedrockPlayer(player)
            ? BedrockNexusView.inventorySize(contentSlots) : contentSlots + ROW_SIZE;
        Menu menu = new Menu(player, NETWORKING_TITLE, size, backToBins);
        menu.visibleNodes = page.rows();
        renderPage(menu, page, next -> openBins(player, next, back), (cell, material) -> {
            menu.actions.put(cell, new OpenNode(material, backToBins));
            renderNodeBalance(menu, cell, id, material);
        });
        menu.setFooter(0, NexusGUI.backButton("Back to Nexus"), new Navigate(back));
        int invites = menu.footerSlot(INVITATIONS_COLUMN);
        menu.actions.put(invites, new Navigate(() -> openInvitations(player, 0, backToBins)));
        renderInvitationCount(menu, bins.invitations(id).size());
        player.openInventory(menu.inventory);
    }

    private void renderNodeBalance(Menu menu, int cell, UUID viewer, Material material) {
        var bin = bins.bin(viewer, material);
        boolean connected = bins.linked(viewer, bin);
        var balance = new NodeBalance(connected, bins.total(viewer, bin), connected ? bins.own(viewer, bin) : 0);
        menu.cells.render(cell, balance, () -> {
            ItemStack node = icon(material, NexusGUI.prettyName(material),
                (connected ? "Network balance: " : "Node balance: ") + balance.total(),
                connected ? "Your node balance: " + balance.own() : "Click to invite players.");
            if (connected) NexusItem.setGlint(node, true);
            return node;
        });
    }

    private void openBin(Player player, Material material, int page, Runnable back) {
        UUID id = player.getUniqueId();
        NetworkedBins.Bin bin = bins.bin(id, material);
        UUID network = bins.networkId(id, bin);
        if (network == null) {
            back.run();
            return;
        }
        var members = Page.of(bins.members(id, bin), page);
        Menu menu = new Menu(player, "Node Network Members", () -> openBin(player, material, members.index(), back));
        menu.memberPage = new MemberPage(material, bin, network, members.rows());
        renderPage(menu, members, next -> openBin(player, material, next, back),
            (cell, member) -> renderMemberBalance(menu, cell, member, bin));
        menu.setFooter(0, NexusGUI.backButton("Back"), new Navigate(back));
        menu.setFooter(4, icon(Material.EMERALD, "Invite a player"),
            new Navigate(() -> openPlayers(player, material, 0, menu.refresh)));
        menu.setFooter(8, icon(Material.SHEARS, "Disconnect node", "You keep your remaining balance.",
            "Two-member networks dissolve when one leaves."), new Disconnect(material, bin, network, back));
        player.openInventory(menu.inventory);
    }

    private void disconnect(Player player, Material material, NetworkedBins.Bin bin, UUID expectedNetwork,
                            Runnable back) {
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
                if (player.getOpenInventory() == source && inScope(player, material, bin)) transition(player, source, back);
            }
            for (UUID member : result.members()) {
                if (member.equals(id)) continue;
                Player online = identities.online(member);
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
            player.sendMessage("\u00A78- \u00A7f" + identities.name(contributor.recipient()) + "\u00A77 "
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

    private void renderMemberBalance(Menu menu, int cell, UUID member, NetworkedBins.Bin bin) {
        var balance = new MemberBalance(bins.activity(member, bin), bins.own(member, bin));
        menu.cells.render(cell, balance, () -> {
            List<String> lore = memberLore(balance);
            ItemStack head = menu.inventory.getItem(cell);
            if (head == null || !(head.getItemMeta() instanceof SkullMeta meta)) {
                return playerHead(member, "\u00A7r\u00A7e", lore);
            }
            meta.setLore(lore);
            head.setItemMeta(meta);
            return head;
        });
    }

    private List<String> memberLore(MemberBalance balance) {
        return List.of(
            "\u00A7r\u00A77Network history (includes merges)",
            "\u00A7r\u00A75Deposited: \u00A7f" + balance.activity().deposited(),
            "\u00A7r\u00A75Withdrawn: \u00A7f" + balance.activity().withdrawn(),
            "\u00A7r\u00A75Adjustments: \u00A7f" + balance.adjustments(),
            "\u00A7r\u00A75Balance: " + (balance.own() < 0 ? "\u00A7c" : "\u00A7f") + balance.own());
    }

    void updateOpenMemberBalances(Player player, Set<String> materials) {
        if (!(player.getOpenInventory().getTopInventory().getHolder() instanceof Menu menu)
            || !canUseMenu(player, menu.session)) return;
        UUID viewer = player.getUniqueId();
        if (menu.visibleNodes != null) {
            for (int slot = 0; slot < menu.visibleNodes.size(); slot++) {
                Material material = menu.visibleNodes.get(slot);
                if (materials.contains(material.name())) renderNodeBalance(menu, slot, viewer, material);
            }
        }
        MemberPage page = menu.memberPage;
        if (page == null || !materials.contains(page.material().name()) || !page.bin().equals(bins.bin(viewer, page.material()))
            || !Objects.equals(page.network(), bins.networkId(viewer, page.bin()))) return;

        for (int cell = 0; cell < page.visibleMembers().size(); cell++) {
            renderMemberBalance(menu, cell, page.visibleMembers().get(cell), page.bin());
        }
    }

    private void openPlayers(Player player, Material material, int requestedPage, Runnable back) {
        UUID id = player.getUniqueId();
        NetworkedBins.Bin bin = bins.bin(id, material);
        UUID network = bins.networkId(id, bin);
        var targets = Bukkit.getOnlinePlayers().stream()
            .filter(target -> canManage(target) && player.canSee(target)
                && !target.getUniqueId().equals(id)
                && (network == null || !network.equals(bins.networkId(target.getUniqueId(), bin)))
                && bin.equals(bins.bin(target.getUniqueId(), material)))
            .sorted(Comparator.comparing(Player::getName, String.CASE_INSENSITIVE_ORDER)).toList();
        var page = Page.of(targets, requestedPage);
        Runnable refresh = () -> openPlayers(player, material, page.index(), back);
        Menu menu = new Menu(player, "Invite to " + NexusGUI.prettyName(material), refresh);
        renderPage(menu, page, next -> openPlayers(player, material, next, back), (cell, target) -> {
            UUID targetId = target.getUniqueId();
            UUID targetNetwork = bins.networkId(targetId, bin);
            String action = connectionAction(network, targetNetwork);
            menu.set(cell, playerHead(targetId, "", "Invite to " + action + "."),
                new InvitePlayer(material, bin, targetId, network, targetNetwork, refresh, back));
        });
        menu.setFooter(0, NexusGUI.backButton("Back"), new Navigate(back));
        player.openInventory(menu.inventory);
    }

    private void invitePlayer(Player player, InvitePlayer offer) {
        UUID id = player.getUniqueId();
        UUID targetId = offer.target();
        Player currentTarget = identities.online(targetId);
        Material material = offer.material();
        NetworkedBins.Bin bin = offer.bin();
        if (currentTarget == null || !canManage(currentTarget) || !player.canSee(currentTarget)
            || !bin.equals(bins.bin(id, material)) || !bin.equals(bins.bin(targetId, material))
            || !Objects.equals(offer.sendingNetwork(), bins.networkId(id, bin))
            || !Objects.equals(offer.targetNetwork(), bins.networkId(targetId, bin))
            || (offer.sendingNetwork() == null && !plugin.getNexusGUI().hasNetworkBin(player, material))) {
            player.sendMessage("That player or node changed. Review the available connections.");
            offer.refresh().run();
            return;
        }
        if (bins.invite(id, targetId, bin)) {
            String materialName = NexusGUI.prettyName(material);
            player.sendMessage("Sent a " + materialName + " connection invitation to " + identities.name(targetId) + ".");
            updateInvitations(currentTarget, bins.invitations(targetId));
        }
        offer.back().run();
    }

    private void openInvitations(Player player, int requestedPage, Runnable back) {
        UUID id = player.getUniqueId();
        List<NetworkedBins.Invite> invitations = bins.invitations(id).stream()
            .filter(invite -> Material.matchMaterial(invite.bin().material()) != null).toList();
        var page = Page.of(invitations, requestedPage);
        Runnable backToInvitations = () -> openInvitations(player, page.index(), back);
        Menu menu = new Menu(player, "Node Network Invitations", backToInvitations);
        renderPage(menu, page, next -> openInvitations(player, next, back), (cell, invite) -> {
            Material material = Material.matchMaterial(invite.bin().material());
            menu.set(cell, icon(material, NexusGUI.prettyName(material), "From " + identities.name(invite.sender()),
                "Review invitation."), new Navigate(() -> openInvitation(player, material, invite, backToInvitations)));
        });
        menu.setFooter(0, NexusGUI.backButton("Back"), new Navigate(back));
        player.openInventory(menu.inventory);
    }

    private void openInvitation(Player player, Material material, NetworkedBins.Invite invite, Runnable back) {
        UUID id = player.getUniqueId();
        if (!invite.equals(bins.currentInvite(id, invite.id()))) {
            player.sendMessage("That invitation changed or expired.");
            back.run();
            return;
        }

        UUID receivingNetwork = bins.networkId(id, invite.bin());
        boolean available = inScope(player, material, invite.bin());
        Menu menu = new Menu(player, "Node Network Invitation", 3 * ROW_SIZE, back);
        menu.set(13, icon(material, NexusGUI.prettyName(material), "From " + identities.name(invite.sender()),
            "Invitations expire five minutes after sending."), null);
        menu.setFooter(0, NexusGUI.backButton("Back"), new Navigate(back));
        menu.setFooter(3, icon(available ? Material.LIME_DYE : Material.GRAY_DYE, "Accept",
            available ? "Accept to " + connectionAction(invite.network(), receivingNetwork) + "."
                : "Available in the invitation's world group and tracking mode."),
            available ? new AcceptInvite(material, invite, receivingNetwork, back) : null);
        menu.setFooter(5, icon(Material.BARRIER, "Decline"), new DeclineInvite(invite, back));
        player.openInventory(menu.inventory);
    }

    private void checkPendingInvitations() {
        Map<UUID, List<NetworkedBins.Invite>> pending = bins.pendingInvitations();
        for (Player player : Bukkit.getOnlinePlayers()) {
            updateInvitations(player, pending.getOrDefault(player.getUniqueId(), List.of()));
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
                + identities.name(notice.departed()) + "'s overdraft after they disconnected.");
        }
        storage.acknowledgeOverdraftNotices(notices);
    }

    private void renderInvitationCount(Menu menu, int count) {
        int cell = menu.footerSlot(INVITATIONS_COLUMN);
        menu.cells.render(cell, count, () -> invitationsButton(count));
    }

    private void updateInvitations(Player player, List<NetworkedBins.Invite> pending) {
        InventoryView view = player.getOpenInventory();
        if (view.getTopInventory().getHolder() instanceof Menu menu && menu.visibleNodes != null
            && canUseMenu(player, menu.session)) {
            renderInvitationCount(menu, pending.size());
        }

        UUID id = player.getUniqueId();
        if (pending.isEmpty() || !canManage(player)) return;
        if (!plugin.getNexusGUI().hasNormalNexus(player) && !NexusItem.isNexusItem(plugin.getPlacementNexusSnapshot(id))) return;

        List<NetworkedBins.Invite> unread = bins.takeUnreadInvitations(id);
        if (unread.isEmpty()) return;
        if (unread.size() == 1) {
            NetworkedBins.Invite invite = unread.getFirst();
            String material = NexusGUI.prettyName(Material.valueOf(invite.bin().material()));
            player.sendMessage(identities.name(invite.sender()) + " invited you to "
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
                                  UUID receivingNetwork, Runnable back) {
        UUID id = player.getUniqueId();
        NetworkedBins.Bin bin = displayed.bin();
        if (!inScope(player, material, bin)) return;
        var invite = bins.currentInvite(id, displayed.id());
        InventoryView source = player.getOpenInventory();
        if (!displayed.equals(invite) || !Objects.equals(receivingNetwork, bins.networkId(id, bin))) {
            reportFailure(player, NetworkedBins.Status.CHANGED, "connect");
            back.run();
            return;
        }

        NexusGUI nexus = plugin.getNexusGUI();
        var scope = new NexusPlugin.AdminScope(bin.worldGroup(), bin.mode());
        plugin.settleBinUse(player, material);
        bins.invitationMembers(invite).stream().map(identities::online).filter(Objects::nonNull)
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
                    && inScope(player, material, bin)) transition(player, source, back);
                return;
            }
            if (invite.network() != null && receivingNetwork != null) {
                for (UUID member : result.members()) {
                    Player online = identities.online(member);
                    if (online != null) online.sendMessage("Your " + materialName + " node networks merged into one Nexus Node Network.");
                }
            } else {
                if (player.isOnline()) player.sendMessage("Connected to the " + materialName + " Nexus Node Network.");
                Player inviter = identities.online(invite.sender());
                if (inviter != null) inviter.sendMessage("Your " + materialName + " node is now connected with " + player.getName() + ".");
            }
            if (player.isOnline() && player.getOpenInventory() == source && inScope(player, material, bin)) {
                transition(player, source, () -> openBin(player, material, 0, back));
            }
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

    private static <T> void renderPage(Menu menu, Page<T> page, IntConsumer open, BiConsumer<Integer, T> render) {
        for (int cell = 0; cell < page.rows().size(); cell++) {
            render.accept(cell, page.rows().get(cell));
        }
        if (page.index() > 0) {
            menu.setFooter(3, NexusGUI.backButton("Previous page"), new Navigate(() -> open.accept(page.index() - 1)));
        }
        if (page.index() + 1 < page.total()) {
            menu.setFooter(5, icon(Material.ARROW, "Next page"), new Navigate(() -> open.accept(page.index() + 1)));
        }
    }

    @EventHandler
    public void onClick(InventoryClickEvent event) {
        if (!(event.getView().getTopInventory().getHolder() instanceof Menu menu)) return;
        boolean cancelled = event.isCancelled();
        event.setCancelled(true);
        InventoryView source = event.getView();
        if (cancelled || !(event.getWhoClicked() instanceof Player player)
            || !NexusMenuSession.isTopSlot(source, event.getRawSlot())
            || !NexusMenuSession.isTap(event.getClick()) || !BedrockNexusView.hasEmptyCursor(event)
            || !menu.session.isCurrent(plugin, player, source, menu.inventory)
            || !canUseMenu(player, menu.session)) return;
        NetworkAction action = menu.actions.get(event.getRawSlot());
        if (action != null) transition(player, source, () -> dispatch(player, action));
    }

    private void dispatch(Player player, NetworkAction action) {
        switch (action) {
            case Navigate(var open) -> open.run();
            case OpenNode(var material, var back) -> {
                UUID id = player.getUniqueId();
                if (bins.linked(id, bins.bin(id, material))) openBin(player, material, 0, back);
                else openPlayers(player, material, 0, back);
            }
            case InvitePlayer invite -> invitePlayer(player, invite);
            case AcceptInvite(var material, var displayed, var network, var back) ->
                acceptInvitation(player, material, displayed, network, back);
            case DeclineInvite(var displayed, var back) -> {
                if (bins.dismissInvitation(player.getUniqueId(), displayed.id())) player.sendMessage("Invitation declined.");
                back.run();
            }
            case Disconnect(var material, var bin, var network, var back) ->
                disconnect(player, material, bin, network, back);
        }
    }

    @EventHandler
    public void onDrag(InventoryDragEvent event) {
        if (event.getView().getTopInventory().getHolder() instanceof Menu) event.setCancelled(true);
    }

    private void transition(Player player, InventoryView source, Runnable open) {
        NexusMenuSession session = source.getTopInventory().getHolder() instanceof Menu menu
            ? menu.session : NexusMenuSession.open(plugin, player);
        plugin.getBedrockMenuTransitions().navigate(player, source, () -> canUseMenu(player, session), open);
    }

    private boolean canUseMenu(Player player, NexusMenuSession session) {
        return canManage(player) && session.revision() == plugin.menuRevision() && session.matchesViewer(plugin, player)
            && session.trackingMode() == NexusTrackingManager.resolveTrackingMode(plugin);
    }

    private boolean canManage(Player player) {
        return player.isOnline() && player.hasPermission("blocknexus.use") && plugin.isWorldGroupUseAllowed(player);
    }

    private static ItemStack createPlayerHeadTemplate() {
        try {
            return Bukkit.getItemFactory().createItemStack(
                "minecraft:player_head[minecraft:tooltip_display={hidden_components:[\"minecraft:profile\"]}]");
        } catch (IllegalArgumentException unsupportedComponent) {
            return new ItemStack(Material.PLAYER_HEAD);
        }
    }

    private ItemStack playerHead(UUID player, String nameColor, String... lore) {
        return playerHead(player, nameColor, List.of(lore));
    }

    private ItemStack playerHead(UUID player, String nameColor, List<String> lore) {
        ItemStack head = playerHeadTemplate.clone();
        SkullMeta meta = (SkullMeta) head.getItemMeta();
        meta.setDisplayName(nameColor + identities.name(player));
        meta.setLore(lore);
        meta.setOwningPlayer(identities.profile(player));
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
