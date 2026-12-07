package com.example.blocknexus;

import com.example.blocknexus.StorageManager.LedgerKey;

import org.bukkit.Material;

import java.sql.Connection;
import java.sql.SQLException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Objects;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;
import java.util.function.BooleanSupplier;
import java.util.function.LongSupplier;
import java.util.function.Supplier;

final class NetworkedBins {
    record Bin(String worldGroup, NexusTrackingManager.TrackingMode mode, String material) {}
    record Departure(long shortfall, List<StorageManager.OverdraftNotice> notices) {}
    enum Status { COMMITTED, CHANGED, NO_NODE, BUSY, UNAVAILABLE }

    record Result(Status status, List<UUID> members, Departure departure) {
        static Result rejected(Status status) {
            return new Result(status, List.of(), null);
        }
    }

    record Change(UUID network, Bin bin, List<UUID> players, boolean active, UUID absorbed,
                  List<UUID> affected, Map<UUID, UUID> expectedMemberships,
                  Map<UUID, Integer> balances, List<StorageManager.OverdraftNotice> notices) {}

    // Only the server thread prepares and publishes membership changes.
    private record Remainder(UUID member, long numerator) {}
    // Transfers while linked to this network or one absorbed into it, including earlier memberships.
    record Activity(long deposited, long withdrawn) {
        private static final Activity NONE = new Activity(0, 0);

        Activity add(Activity change) {
            return new Activity(deposited + change.deposited, withdrawn + change.withdrawn);
        }
    }
    private record Network(UUID id, Bin bin, TreeSet<UUID> members, Map<UUID, Activity> activity) {
        Network(UUID id, Bin bin) {
            this(id, bin, new TreeSet<>(), new HashMap<>());
        }
    }
    record Invite(UUID id, UUID network, Bin bin, UUID sender, long expiresAt) {
        Invite connectTo(UUID destination) {
            return new Invite(id, destination, bin, sender, expiresAt);
        }

        OfferSource source() {
            return new OfferSource(bin, network, network == null ? sender : null);
        }
    }

    private record OfferSource(Bin bin, UUID network, UUID standaloneSender) {}

    private static final class PendingInvite {
        private Invite offer;
        private boolean notified;
        private boolean committing;

        private PendingInvite(Invite offer) {
            this.offer = offer;
        }
    }

    static final String ACTIVE_HISTORY_SQL = """
        SELECT history.network_id, history.player_uuid, history.world_group, history.mode, history.material,
               history.active, history.deposited, history.withdrawn
        FROM (SELECT DISTINCT network_id FROM nexus_network_members WHERE active=1) active_networks
        JOIN nexus_network_members history ON history.network_id=active_networks.network_id
        """;

    private static final String ACTIVE_HISTORY_INDEX = "nexus_active_networks";
    private static final long INVITE_DURATION = Duration.ofMinutes(5).toNanos();
    static final int MAX_INVITES_PER_RECIPIENT = 32;
    static final int MAX_PENDING_INVITES = 4096;
    private final StorageManager storage;
    private final LongSupplier nanoTime;
    private final Map<UUID, Network> networks = new HashMap<>();
    private final Map<LedgerKey, Map<String, Network>> memberships = new HashMap<>();
    private final Map<UUID, List<PendingInvite>> invitations = new HashMap<>();

    NetworkedBins(StorageManager storage, StorageDatabase database) throws SQLException {
        this(storage, database, System::nanoTime);
    }

    NetworkedBins(StorageManager storage, StorageDatabase database, LongSupplier nanoTime) throws SQLException {
        this.storage = storage;
        this.nanoTime = nanoTime;
        try (Connection conn = database.openConnection(); var st = conn.createStatement()) {
            ensureSchema(conn, database);
            // Retain prior activity for members who may rejoin an active network.
            try (var rows = st.executeQuery(ACTIVE_HISTORY_SQL)) {
                while (rows.next()) {
                    UUID id = UUID.fromString(rows.getString(1));
                    UUID player = UUID.fromString(rows.getString(2));
                    Bin bin = new Bin(rows.getString(3), NexusTrackingManager.TrackingMode.valueOf(rows.getString(4)), rows.getString(5));
                    Network network = networks.computeIfAbsent(id, key -> new Network(key, bin));
                    if (rows.getBoolean(6)) network.members().add(player);
                    network.activity().put(player, new Activity(rows.getLong(7), rows.getLong(8)));
                }
            }
            // Earlier builds could leave a network active with only one member. Keep its history and stock.
            List<UUID> singletons = networks.values().stream()
                .filter(network -> network.members().size() == 1).map(Network::id).toList();
            if (!singletons.isEmpty()) {
                conn.setAutoCommit(false);
                try (var deactivate = conn.prepareStatement("UPDATE nexus_network_members SET active=0 WHERE network_id=? AND active=1")) {
                    for (UUID id : singletons) {
                        deactivate.setString(1, id.toString());
                        deactivate.addBatch();
                    }
                    deactivate.executeBatch();
                    conn.commit();
                } catch (SQLException error) {
                    conn.rollback();
                    throw error;
                }
                singletons.forEach(networks::remove);
            }
            for (Network network : networks.values()) {
                for (UUID player : network.members()) indexMember(network, player);
            }
        }
    }

    static void ensureSchema(Connection conn, StorageDatabase database) throws SQLException {
        try (var st = conn.createStatement()) {
            st.execute("""
                CREATE TABLE IF NOT EXISTS nexus_network_members (
                    network_id VARCHAR(36) NOT NULL,
                    player_uuid VARCHAR(36) NOT NULL,
                    world_group VARCHAR(512) NOT NULL,
                    mode VARCHAR(16) NOT NULL,
                    material VARCHAR(128) NOT NULL,
                    active INTEGER NOT NULL,
                    deposited BIGINT NOT NULL,
                    withdrawn BIGINT NOT NULL,
                    PRIMARY KEY (network_id, player_uuid)
                )
                """ + database.tableOptions());
            if (!database.isRemote()) {
                st.execute("""
                    CREATE UNIQUE INDEX IF NOT EXISTS nexus_one_active_membership
                    ON nexus_network_members (player_uuid, world_group, mode, material) WHERE active=1
                    """);
                st.execute("""
                    CREATE INDEX IF NOT EXISTS nexus_active_networks
                    ON nexus_network_members (network_id) WHERE active=1
                    """);
                return;
            }
            Set<String> indexes = new HashSet<>();
            try (var rows = conn.getMetaData().getIndexInfo(conn.getCatalog(), null, "nexus_network_members", false, false)) {
                while (rows.next()) indexes.add(rows.getString("INDEX_NAME"));
            }
            if (!indexes.contains("nexus_one_active_membership")) {
                // Inactive rows retain activity history. A NULL generated key leaves them outside uniqueness.
                st.execute("""
                    ALTER TABLE nexus_network_members
                    ADD COLUMN active_player_uuid VARCHAR(36)
                        GENERATED ALWAYS AS (CASE WHEN active=1 THEN player_uuid ELSE NULL END) VIRTUAL,
                    ADD UNIQUE INDEX nexus_one_active_membership (active_player_uuid, world_group, mode, material)
                    """);
            }
            if (!indexes.contains(ACTIVE_HISTORY_INDEX)) {
                st.execute("CREATE INDEX " + ACTIVE_HISTORY_INDEX + " ON nexus_network_members (active, network_id)");
            }
        } catch (SQLException failure) {
            if (failure.getErrorCode() == 19 || failure.getErrorCode() == 2067 || failure.getErrorCode() == 1062) {
                throw new SQLException("Duplicate active Nexus memberships must be resolved before loading this ledger.", failure);
            }
            throw failure;
        }
    }

    Bin bin(UUID player, Material material) {
        return storage.networkBin(player, material.name());
    }

    synchronized boolean linked(UUID player, Bin bin) {
        return networkFor(player, bin) != null;
    }

    synchronized boolean allowsAdminEdit(UUID player, NexusPlugin.AdminScope scope, String material) {
        Bin bin = new Bin(scope.worldGroup(), scope.mode(), material);
        return material == null ? !memberships.containsKey(ledger(player, bin)) : !linked(player, bin);
    }

    synchronized UUID networkId(UUID player, Bin bin) {
        Network network = networkFor(player, bin);
        return network == null ? null : network.id();
    }

    synchronized List<UUID> members(UUID player, Bin bin) {
        Network network = networkFor(player, bin);
        return network == null ? List.of() : List.copyOf(network.members());
    }

    synchronized Activity activity(UUID player, Bin bin) {
        Network network = networkFor(player, bin);
        return network == null ? Activity.NONE : network.activity().getOrDefault(player, Activity.NONE);
    }

    synchronized Set<String> materials(UUID player, Bin scope) {
        return new TreeSet<>(memberships.getOrDefault(ledger(player, scope), Map.of()).keySet());
    }

    private static LedgerKey ledger(UUID player, Bin bin) {
        return new LedgerKey(bin.mode(), bin.worldGroup(), player);
    }

    private Network networkFor(UUID player, Bin bin) {
        var entries = memberships.get(ledger(player, bin));
        return entries == null ? null : entries.get(bin.material());
    }

    synchronized long total(UUID player, Bin bin) {
        Network network = networkFor(player, bin);
        if (network == null) return own(player, bin);
        long total = 0;
        for (UUID member : network.members()) total += own(member, bin);
        return total;
    }

    int own(UUID player, Bin bin) {
        return storage.getAmount(bin.mode(), bin.worldGroup(), player, bin.material());
    }

    synchronized boolean invite(UUID sender, UUID target, Bin bin) {
        UUID networkId = networkId(sender, bin);
        if (sender.equals(target) || (networkId != null && networkId.equals(networkId(target, bin)))) return false;
        pruneInvitations();
        List<PendingInvite> pending = invitations.getOrDefault(target, List.of());
        var source = new OfferSource(bin, networkId, networkId == null ? sender : null);
        if (pending.size() >= MAX_INVITES_PER_RECIPIENT
            || pending.stream().anyMatch(invite -> source.equals(invite.offer.source()))
            || invitations.values().stream().mapToInt(List::size).sum() >= MAX_PENDING_INVITES) return false;
        var offer = new Invite(UUID.randomUUID(), networkId, bin, sender, nanoTime.getAsLong() + INVITE_DURATION);
        invitations.computeIfAbsent(target, ignored -> new ArrayList<>()).add(new PendingInvite(offer));
        return true;
    }

    synchronized List<Invite> invitations(UUID player) {
        pruneInvitations();
        return invitations.getOrDefault(player, List.of()).stream().map(invite -> invite.offer).toList();
    }

    synchronized Map<UUID, List<Invite>> pendingInvitations() {
        pruneInvitations();
        Map<UUID, List<Invite>> pending = new HashMap<>();
        invitations.forEach((recipient, invites) -> pending.put(recipient, invites.stream().map(invite -> invite.offer).toList()));
        return pending;
    }

    synchronized Invite currentInvite(UUID player, UUID inviteId) {
        var pending = findInvitation(player, inviteId);
        return pending == null ? null : pending.offer;
    }

    synchronized boolean dismissInvitation(UUID player, UUID inviteId) {
        var pending = findInvitation(player, inviteId);
        if (pending == null || pending.committing) return false;
        List<PendingInvite> offers = invitations.get(player);
        offers.remove(pending);
        if (offers.isEmpty()) invitations.remove(player);
        return true;
    }

    synchronized List<Invite> takeUnreadInvitations(UUID player) {
        pruneInvitations();
        List<Invite> unread = new ArrayList<>();
        for (var pending : invitations.getOrDefault(player, List.of())) {
            if (pending.notified) continue;
            pending.notified = true;
            unread.add(pending.offer);
        }
        return unread;
    }

    private synchronized PendingInvite findInvitation(UUID player, UUID inviteId) {
        pruneInvitations();
        return invitations.getOrDefault(player, List.of()).stream()
            .filter(invite -> invite.offer.id().equals(inviteId)).findFirst().orElse(null);
    }

    synchronized List<UUID> invitationMembers(Invite invite) {
        if (invite.network() == null) return List.of(invite.sender());
        Network network = networks.get(invite.network());
        return network == null ? List.of() : List.copyOf(network.members());
    }

    CompletableFuture<Result> accept(UUID player, Invite invite, UUID receivingNetwork, BooleanSupplier inScope,
                                     BooleanSupplier senderHasNode, Supplier<NexusTrackingManager.NetworkBinding> recipientNode,
                                     Executor main) {
        Bin bin = invite.bin();
        PendingInvite pending = findInvitation(player, invite.id());
        BooleanSupplier stillInvited = () -> inScope.getAsBoolean()
            && invite.equals(currentInvite(player, invite.id()))
            && Objects.equals(invite.network(), networkId(invite.sender(), bin))
            && Objects.equals(receivingNetwork, networkId(player, bin))
            && (invite.network() != null || senderHasNode.getAsBoolean());
        if (pending == null || !stillInvited.getAsBoolean()) return rejected(Status.CHANGED);
        if (pending.committing) return rejected(Status.BUSY);
        var binding = recipientNode.get();
        if (binding == null) return rejected(Status.NO_NODE);

        Network sender = networks.get(invite.network());
        Network recipient = networks.get(receivingNetwork);
        Network destination = sender != null ? sender : recipient;
        if (destination == null) destination = new Network(UUID.randomUUID(), bin);
        Network network = destination;

        List<UUID> joining = new ArrayList<>();
        if (sender == null) joining.add(invite.sender());
        if (recipient == null) joining.add(player);
        else if (sender != null) joining.addAll(recipient.members());
        UUID absorbed = sender != null && recipient != null ? recipient.id() : null;
        Set<UUID> affected = new TreeSet<>(network.members());
        affected.addAll(joining);
        var members = List.copyOf(affected);
        var change = new Change(network.id(), bin, joining, true, absorbed, members,
            expectedMemberships(members, bin), Map.of(), List.of());
        List<UUID> layouts = sender == null ? List.of(player, invite.sender()) : List.of(player);
        return storage.saveNetworkChange(change, player, binding, layouts, main, () -> {
            synchronized (this) {
                if (!stillInvited.getAsBoolean()) return Status.CHANGED;
                if (!binding.equals(recipientNode.get())) return Status.NO_NODE;
                pending.committing = true;
                return Status.COMMITTED;
            }
        }, () -> {
            networks.put(network.id(), network);
            for (UUID member : joining) addMember(network, member);
            if (sender == null) promoteStandaloneInvites(invite.sender(), network);
            if (absorbed != null) {
                recipient.activity().forEach((member, activity) -> network.activity().merge(member, activity, Activity::add));
                networks.remove(absorbed);
                redirectNetworkInvites(absorbed, network.id());
            }
            pruneInvitations();
            if (sender == null || absorbed != null) collapseEquivalentInvitations();
            return new Result(Status.COMMITTED, members, null);
        }).whenComplete((result, failure) -> {
            synchronized (this) {
                pending.committing = false;
            }
        });
    }

    CompletableFuture<Result> leave(UUID player, Bin bin, UUID expectedNetwork, BooleanSupplier inScope, Executor main) {
        BooleanSupplier stillLinked = () -> inScope.getAsBoolean() && expectedNetwork != null
            && expectedNetwork.equals(networkId(player, bin));
        if (!stillLinked.getAsBoolean()) return rejected(Status.CHANGED);
        Network network = networks.get(expectedNetwork);
        List<UUID> previousMembers = List.copyOf(network.members());
        List<UUID> others = previousMembers.stream().filter(member -> !member.equals(player)).toList();
        List<UUID> leaving = others.size() == 1 ? previousMembers : List.of(player);
        Map<UUID, Integer> balances = new LinkedHashMap<>();
        List<StorageManager.OverdraftNotice> notices = new ArrayList<>();
        int owned = own(player, bin);
        long shortfall = Math.max(0L, -(long) owned);
        Map<UUID, Long> weights = new HashMap<>();
        for (UUID member : others) {
            int balance = own(member, bin);
            long weight = owned < 0 ? balance : -(long) balance;
            if (weight > 0) weights.put(member, weight);
        }
        if (shortfall > 0) {
            Map<UUID, Long> charges = distributeProportionally(weights, shortfall);
            for (UUID member : others) {
                int charge = Math.toIntExact(charges.getOrDefault(member, 0L));
                if (charge > 0) balances.put(member, own(member, bin) - charge);
                notices.add(new StorageManager.OverdraftNotice(UUID.randomUUID(), member, player, bin.material(), charge));
            }
            balances.put(player, 0);
        } else {
            // A departing creditor can take only stock that is free of the remaining members' overdrafts.
            int kept = (int) Math.min(owned, Math.max(0L, total(player, bin)));
            for (var entry : distributeProportionally(weights, owned - kept).entrySet()) {
                UUID member = entry.getKey();
                long covered = entry.getValue();
                if (covered > 0) balances.put(member, Math.toIntExact(own(member, bin) + covered));
            }
            if (kept != owned) balances.put(player, kept);
        }
        if (others.size() == 1) {
            UUID remaining = others.getFirst();
            // An admin can remove the backing stock. Private nodes cannot carry an uncovered overdraft.
            if (balances.getOrDefault(remaining, own(remaining, bin)) < 0) balances.put(remaining, 0);
        }
        var change = new Change(network.id(), bin, leaving, false, null, previousMembers,
            expectedMemberships(previousMembers, bin), balances, notices);
        return storage.saveNetworkChange(change, player, null, List.of(), main,
            () -> stillLinked.getAsBoolean() ? Status.COMMITTED : Status.CHANGED, () -> {
                for (UUID member : leaving) {
                    removeMember(network, member);
                }
                if (network.members().isEmpty()) networks.remove(network.id());
                pruneInvitations();
                return new Result(Status.COMMITTED, previousMembers, new Departure(shortfall, List.copyOf(notices)));
            });
    }

    private Map<UUID, UUID> expectedMemberships(List<UUID> members, Bin bin) {
        Map<UUID, UUID> expected = new HashMap<>();
        for (UUID member : members) {
            UUID network = networkId(member, bin);
            if (network != null) expected.put(member, network);
        }
        return expected;
    }

    static CompletableFuture<Result> rejected(Status status) {
        return CompletableFuture.completedFuture(Result.rejected(status));
    }

    private static Map<UUID, Long> distributeProportionally(Map<UUID, Long> weights, long requested) {
        long totalWeight = weights.values().stream().mapToLong(Long::longValue).sum();
        long amount = Math.min(requested, totalWeight);
        if (amount == 0) return Map.of();

        Map<UUID, Long> shares = new HashMap<>();
        List<Remainder> remainders = new ArrayList<>();
        long unallocated = amount;
        for (var entry : weights.entrySet()) {
            long numerator = amount * entry.getValue();
            long share = numerator / totalWeight;
            shares.put(entry.getKey(), share);
            remainders.add(new Remainder(entry.getKey(), numerator % totalWeight));
            unallocated -= share;
        }
        if (unallocated > 0) {
            // Award the remaining whole blocks to the closest shares, with a lottery for exact ties.
            Collections.shuffle(remainders);
            remainders.sort(Comparator.comparingLong(Remainder::numerator).reversed());
            for (var remainder : remainders.subList(0, Math.toIntExact(unallocated))) {
                shares.merge(remainder.member(), 1L, Long::sum);
            }
        }
        return shares;
    }

    private void promoteStandaloneInvites(UUID sender, Network network) {
        for (var offers : invitations.values()) {
            for (var pending : offers) {
                Invite invite = pending.offer;
                if (invite.network() == null && invite.sender().equals(sender) && invite.bin().equals(network.bin())) {
                    pending.offer = invite.connectTo(network.id());
                }
            }
        }
    }

    private void redirectNetworkInvites(UUID previousNetwork, UUID mergedNetwork) {
        for (var offers : invitations.values()) {
            for (var pending : offers) {
                if (previousNetwork.equals(pending.offer.network())) pending.offer = pending.offer.connectTo(mergedNetwork);
            }
        }
    }

    private void addMember(Network network, UUID player) {
        network.members().add(player);
        indexMember(network, player);
    }

    private void indexMember(Network network, UUID player) {
        Bin bin = network.bin();
        memberships.computeIfAbsent(ledger(player, bin), key -> new HashMap<>()).put(bin.material(), network);
    }

    private void removeMember(Network network, UUID player) {
        Bin bin = network.bin();
        LedgerKey key = ledger(player, bin);
        var entries = memberships.get(key);
        entries.remove(bin.material(), network);
        if (entries.isEmpty()) memberships.remove(key);
        network.members().remove(player);
    }

    private void collapseEquivalentInvitations() {
        for (var offers : invitations.values()) {
            Map<OfferSource, PendingInvite> sources = new HashMap<>();
            offers.removeIf(pending -> {
                var earlier = sources.putIfAbsent(pending.offer.source(), pending);
                if (earlier == null) return false;
                earlier.notified |= pending.notified;
                return true;
            });
        }
    }

    private void pruneInvitations() {
        long now = nanoTime.getAsLong();
        invitations.entrySet().removeIf(entry -> {
            List<PendingInvite> pending = entry.getValue();
            pending.removeIf(offer -> {
                Invite invite = offer.offer;
                return now - invite.expiresAt() >= 0
                    || !Objects.equals(invite.network(), networkId(invite.sender(), invite.bin()))
                    || (invite.network() != null && invite.network().equals(networkId(entry.getKey(), invite.bin())));
            });
            return pending.isEmpty();
        });
    }

    synchronized void publishTransfer(UUID player, Bin bin, int delta) {
        Network network = networkFor(player, bin);
        if (network == null) return;
        network.activity().merge(player, new Activity(Math.max(0, delta), Math.max(0L, -(long) delta)), Activity::add);
        storage.networkDisplaysChanged(network.members(), bin.material());
    }

    synchronized int available(UUID player, Bin bin) {
        long balance = own(player, bin);
        long available = Math.min(total(player, bin), balance - Integer.MIN_VALUE);
        return (int) Math.clamp(available, 0L, Integer.MAX_VALUE);
    }

}
