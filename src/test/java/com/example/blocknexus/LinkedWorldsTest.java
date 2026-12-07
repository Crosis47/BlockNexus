package com.example.blocknexus;

import org.bukkit.NamespacedKey;
import org.bukkit.Server;
import org.bukkit.World;
import org.bukkit.event.world.WorldLoadEvent;
import org.bukkit.plugin.PluginManager;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class LinkedWorldsTest {
    @Test
    void vanillaKeysTakePrecedenceOverSiblingNamesWithNoMultiverse() {
        World home = world("spawn", "overworld", World.Environment.NORMAL);
        World wrong = world("other", "other", World.Environment.NORMAL);
        World nether = world("other_nether", "the_nether", World.Environment.NETHER);
        World end = world("far_end", "the_end", World.Environment.THE_END);
        var resolver = new LinkedWorlds(server(home, wrong));

        assertEquals("spawn", resolver.overworldName(nether, Set.of("other")));
        assertEquals("spawn", resolver.overworldName(end, Set.of("other")));
        assertNull(resolver.overworldName(wrong, Set.of()));
    }

    @Test
    void remembersUnloadedParentsAndReevaluatesRecreatedWorlds() {
        var server = server();
        var resolver = new LinkedWorlds(server);
        World home = world("Resource", "resource", World.Environment.NORMAL);
        World nether = world("resource_nether", "resource_nether", World.Environment.NETHER);
        assertNull(resolver.overworldName(nether, Set.of()));
        assertEquals("resource", resolver.overworldName(nether, Set.of("resource")));

        resolver.onWorldLoad(new WorldLoadEvent(home));
        assertEquals("Resource", resolver.overworldName(nether, Set.of()));
        var replacement = world("resource", "resource", World.Environment.NETHER);
        when(server.getWorld("resource")).thenReturn(replacement);
        resolver.onWorldLoad(new WorldLoadEvent(replacement));
        assertNull(resolver.overworldName(nether, Set.of("resource")));
    }

    private static Server server(World... worlds) {
        Server server = mock(Server.class);
        when(server.getPluginManager()).thenReturn(mock(PluginManager.class));
        when(server.getWorlds()).thenReturn(List.of(worlds));
        return server;
    }

    private static World world(String name, String key, World.Environment environment) {
        World world = mock(World.class);
        when(world.getName()).thenReturn(name);
        when(world.getKey()).thenReturn(NamespacedKey.minecraft(key));
        when(world.getEnvironment()).thenReturn(environment);
        return world;
    }
}
