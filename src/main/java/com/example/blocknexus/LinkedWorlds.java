package com.example.blocknexus;

import org.bukkit.NamespacedKey;
import org.bukkit.Server;
import org.bukkit.World;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.world.WorldLoadEvent;

import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/** Resolves dimension families for storage, reporting and the Ender Chest shortcut. */
final class LinkedWorlds implements Listener {
    record Identity(String name, NamespacedKey key, World.Environment environment) {
        static Identity of(World world) {
            return new Identity(world.getName(), world.getKey(), world.getEnvironment());
        }
    }

    private static final NamespacedKey OVERWORLD = NamespacedKey.minecraft("overworld");
    private static final NamespacedKey NETHER = NamespacedKey.minecraft("the_nether");
    private static final NamespacedKey END = NamespacedKey.minecraft("the_end");

    private final Server server;
    // Retain names and environments across unloads. Resolve live worlds afresh, including after recreation.
    private final Map<String, Identity> seen = new ConcurrentHashMap<>();

    LinkedWorlds(Server server) {
        this.server = server;
        server.getWorlds().forEach(this::remember);
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onWorldLoad(WorldLoadEvent event) {
        remember(event.getWorld());
    }

    private void remember(World world) {
        seen.put(fold(world.getName()), Identity.of(world));
    }

    String overworldName(World dimension, Set<String> explicitlyAssigned) {
        return overworldName(Identity.of(dimension), explicitlyAssigned);
    }

    String overworldName(String dimension, Set<String> explicitlyAssigned) {
        return overworldName(knownWorld(dimension), explicitlyAssigned);
    }

    private String overworldName(Identity dimension, Set<String> explicitlyAssigned) {
        if (dimension == null) return null;
        boolean nether = dimension.environment() == World.Environment.NETHER;
        if (!nether && dimension.environment() != World.Environment.THE_END) return null;

        var portals = MultiverseEnderChestGroups.portalLink(server.getPluginManager(), dimension, this::normalWorld);
        if (portals.parent() != null || !portals.fallback()) return portals.parent();

        if ((nether ? NETHER : END).equals(dimension.key())) {
            String vanilla = seen.values().stream()
                .filter(world -> OVERWORLD.equals(world.key()) && world.environment() == World.Environment.NORMAL)
                .map(Identity::name)
                .findFirst().orElse(null);
            if (vanilla != null) return vanilla;
        }

        String suffix = nether ? "_nether" : "_the_end";
        String name = dimension.name();
        if (!fold(name).endsWith(suffix) || name.length() <= suffix.length()) return null;
        String parent = name.substring(0, name.length() - suffix.length());
        Identity known = knownWorld(parent);
        if (known != null) return known.environment() == World.Environment.NORMAL ? known.name() : null;
        return explicitlyAssigned.contains(fold(parent)) ? parent : null;
    }

    private String normalWorld(String name) {
        Identity world = knownWorld(name);
        return world != null && world.environment() == World.Environment.NORMAL ? world.name() : null;
    }

    private Identity knownWorld(String name) {
        World loaded = server.getWorld(name);
        if (loaded != null) return Identity.of(loaded);
        Identity remembered = seen.get(fold(name));
        if (remembered != null) return remembered;
        return MultiverseEnderChestGroups.knownWorld(server.getPluginManager(), name);
    }

    private static String fold(String text) {
        return text.toLowerCase(Locale.ROOT);
    }
}
