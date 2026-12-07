package com.example.blocknexus;

import org.bukkit.World;
import org.bukkit.plugin.PluginManager;
import org.mvplugins.multiverse.core.MultiverseCoreApi;
import org.mvplugins.multiverse.core.world.MultiverseWorld;
import org.mvplugins.multiverse.inventories.MultiverseInventoriesApi;
import org.mvplugins.multiverse.inventories.share.Sharables;
import org.mvplugins.multiverse.netherportals.MultiverseNetherPortalsApi;
import org.mvplugins.multiverse.netherportals.links.WorldLinkType;

import java.util.Comparator;
import java.util.Map;
import java.util.Objects;
import java.util.function.Function;
import java.util.stream.Stream;

final class MultiverseEnderChestGroups {
    private static final String CORE = "Multiverse-Core";

    record PortalLink(String parent, boolean fallback) {}
    private static final PortalLink NO_OVERRIDE = new PortalLink(null, true);

    private MultiverseEnderChestGroups() {
    }

    static PortalLink portalLink(PluginManager plugins, LinkedWorlds.Identity dimension, Function<String, String> normalWorld) {
        if (!plugins.isPluginEnabled(CORE) || !plugins.isPluginEnabled("Multiverse-NetherPortals")) return NO_OVERRIDE;
        try {
            return NetherPortals.resolve(dimension, normalWorld);
        } catch (IllegalStateException | LinkageError unavailable) {
            return NO_OVERRIDE;
        }
    }

    static String inventoryGroupAnchor(PluginManager plugins, String worldName) {
        if (!plugins.isPluginEnabled(CORE) || !plugins.isPluginEnabled("Multiverse-Inventories")) return null;
        try {
            return Inventories.anchor(worldName);
        } catch (IllegalStateException | LinkageError unavailable) {
            return null;
        }
    }

    static LinkedWorlds.Identity knownWorld(PluginManager plugins, String name) {
        if (!plugins.isPluginEnabled(CORE)) return null;
        try {
            return Core.identity(name);
        } catch (IllegalStateException | LinkageError unavailable) {
            return null;
        }
    }

    // Each adapter is loaded only after the checks for the plugins whose types it uses.
    private static final class NetherPortals {
        static PortalLink resolve(LinkedWorlds.Identity dimension, Function<String, String> normalWorld) {
            if (!MultiverseNetherPortalsApi.isLoaded()) return NO_OVERRIDE;
            var portals = MultiverseNetherPortalsApi.get();
            boolean nether = dimension.environment() == World.Environment.NETHER;
            WorldLinkType type = nether ? WorldLinkType.NETHER : WorldLinkType.END;
            Map<String, String> links = portals.getLinksManager().getLinksMapForType(type);

            var outgoing = links.entrySet().stream().filter(entry -> matches(entry.getKey(), dimension))
                .map(Map.Entry::getValue).map(normalWorld).distinct().toList();
            if (!outgoing.isEmpty()) return new PortalLink(outgoing.size() == 1 ? outgoing.getFirst() : null, false);

            var incoming = links.entrySet().stream().filter(entry -> matches(entry.getValue(), dimension))
                .map(Map.Entry::getKey).toList();
            if (!incoming.isEmpty()) {
                var parents = incoming.stream().map(normalWorld).filter(Objects::nonNull).distinct().toList();
                return new PortalLink(parents.size() == 1 ? parents.getFirst() : null, false);
            }

            var config = portals.getNetherPortalsConfig();
            String prefix = nether ? config.getNetherPrefix() : config.getEndPrefix();
            String suffix = nether ? config.getNetherSuffix() : config.getEndSuffix();
            String name = dimension.name();
            if (name.length() <= prefix.length() + suffix.length()
                || !name.startsWith(prefix) || !name.endsWith(suffix)) return NO_OVERRIDE;
            String parent = normalWorld.apply(name.substring(prefix.length(), name.length() - suffix.length()));
            return parent == null ? NO_OVERRIDE : new PortalLink(parent, false);
        }

        private static boolean matches(String name, LinkedWorlds.Identity world) {
            return world.name().equalsIgnoreCase(name)
                || (world.key() != null && world.key().toString().equalsIgnoreCase(name));
        }
    }

    private static final class Inventories {
        static String anchor(String worldName) {
            var groups = MultiverseInventoriesApi.get().getWorldGroupManager().getGroupsForWorld(worldName);
            for (var group : groups) {
                if (!group.getApplicableWorlds().contains(worldName)
                    || !group.getApplicableShares().isSharing(Sharables.ENDER_CHEST)) continue;

                String anchor = Stream.concat(group.getConfigWorlds().stream(), group.getApplicableWorlds().stream())
                    .map(Core::managedWorld)
                    .filter(Objects::nonNull)
                    .min(Comparator.comparing((MultiverseWorld world) -> world.getEnvironment() != World.Environment.NORMAL)
                        .thenComparing(MultiverseWorld::getName, String.CASE_INSENSITIVE_ORDER))
                    .map(MultiverseWorld::getName)
                    .orElse(null);
                if (anchor != null) return anchor;
            }
            return null;
        }
    }

    private static final class Core {
        static MultiverseWorld managedWorld(String name) {
            if (!MultiverseCoreApi.isLoaded()) return null;
            var worlds = MultiverseCoreApi.get().getWorldManager();
            MultiverseWorld direct = worlds.getWorld(name).getOrNull();
            if (direct != null || !name.contains(":")) return direct;
            return worlds.getWorlds().stream()
                .filter(world -> world.getKey() != null && world.getKey().toString().equalsIgnoreCase(name))
                .findFirst().orElse(null);
        }

        static LinkedWorlds.Identity identity(String name) {
            MultiverseWorld world = managedWorld(name);
            return world == null ? null : new LinkedWorlds.Identity(world.getName(), world.getKey(), world.getEnvironment());
        }
    }
}
