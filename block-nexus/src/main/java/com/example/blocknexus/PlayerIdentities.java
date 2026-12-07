package com.example.blocknexus;

import org.bukkit.OfflinePlayer;
import org.bukkit.Server;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.player.PlayerJoinEvent;

import java.lang.reflect.Method;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

final class PlayerIdentities implements Listener {
    record Match(UUID id, boolean ambiguous) {}

    private final Server server;
    private final Method cachedProfile;
    private final Map<UUID, String> names = new HashMap<>();
    private final Map<String, Set<UUID>> idsByName = new HashMap<>();

    PlayerIdentities(Server server) {
        this.server = server;
        cachedProfile = cachedProfileMethod(server);
        // Snapshot saved player names once. Commands only consult this index and the server's in-memory cache.
        for (OfflinePlayer player : server.getOfflinePlayers()) remember(player);
        rememberOnline();
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onJoin(PlayerJoinEvent event) {
        remember(event.getPlayer());
    }

    Match resolve(String input) {
        if (input == null || input.isBlank()) return new Match(null, false);
        try {
            UUID uuid = UUID.fromString(input);
            return new Match(uuid.toString().equalsIgnoreCase(input) ? uuid : null, false);
        } catch (IllegalArgumentException ignored) {
            // Names must match a complete profile name.
        }

        rememberOnline();
        String key = CommandSyntax.normalize(input);
        Set<UUID> candidates = new HashSet<>(idsByName.getOrDefault(key, Set.of()));
        OfflinePlayer cached = cachedProfile(input);
        if (cached != null && key.equals(CommandSyntax.normalize(cached.getName()))) {
            UUID id = cached.getUniqueId();
            // A current or last-seen name for this UUID supersedes any older cached alias.
            if (!names.containsKey(id) || key.equals(CommandSyntax.normalize(names.get(id)))) candidates.add(id);
        }
        if (candidates.size() != 1) return new Match(null, candidates.size() > 1);
        return new Match(candidates.iterator().next(), false);
    }

    Player online(UUID id) {
        if (id == null) return null;
        Player player = server.getPlayer(id);
        return player != null && player.isOnline() ? player : null;
    }

    String name(UUID id) {
        Player player = online(id);
        return player != null ? player.getName() : names.getOrDefault(id, id.toString());
    }

    OfflinePlayer profile(UUID id) {
        return server.getOfflinePlayer(id);
    }

    List<String> completeOnline(String prefix) {
        rememberOnline();
        var uniqueNames = server.getOnlinePlayers().stream().map(Player::getName)
            .filter(name -> idsByName.getOrDefault(CommandSyntax.normalize(name), Set.of()).size() == 1)
            .toList();
        return CommandSyntax.filterPrefix(uniqueNames, prefix);
    }

    private void rememberOnline() {
        server.getOnlinePlayers().forEach(this::remember);
    }

    private void remember(OfflinePlayer player) {
        String name = player.getName();
        if (name == null || name.isBlank()) return;
        UUID id = player.getUniqueId();
        String old = names.put(id, name);
        if (name.equals(old)) return;
        String key = CommandSyntax.normalize(name);
        if (old != null && !key.equals(CommandSyntax.normalize(old))) {
            String oldKey = CommandSyntax.normalize(old);
            Set<UUID> previous = idsByName.get(oldKey);
            previous.remove(id);
            if (previous.isEmpty()) idsByName.remove(oldKey);
        }
        idsByName.computeIfAbsent(key, ignored -> new HashSet<>()).add(id);
    }

    private static Method cachedProfileMethod(Server server) {
        try {
            return server.getClass().getMethod("getOfflinePlayerIfCached", String.class);
        } catch (NoSuchMethodException ignored) {
            return null;
        }
    }

    private OfflinePlayer cachedProfile(String input) {
        if (cachedProfile == null) return null;
        try {
            return (OfflinePlayer) cachedProfile.invoke(server, input);
        } catch (ReflectiveOperationException | LinkageError ignored) {
            return null;
        }
    }
}
