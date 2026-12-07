package com.example.blocknexus;

import org.bukkit.OfflinePlayer;
import org.bukkit.Server;
import org.bukkit.entity.Player;
import org.bukkit.event.player.PlayerJoinEvent;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

public class PlayerIdentitiesTest {
    public interface CachedServer extends Server {
        OfflinePlayer getOfflinePlayerIfCached(String name);
    }

    @Test
    void acceptsExactOnlineAndOfflineNamesWithoutRemoteLookup() {
        Player online = mock(Player.class);
        UUID onlineId = UUID.randomUUID();
        when(online.getUniqueId()).thenReturn(onlineId);
        when(online.getName()).thenReturn("IronMiner");
        var offline = profile(UUID.randomUUID(), "OldMiner");
        var cached = profile(UUID.randomUUID(), "CachedMiner");
        CachedServer server = mock(CachedServer.class);
        when(server.getOnlinePlayers()).thenAnswer(ignored -> List.of(online));
        when(server.getOfflinePlayers()).thenReturn(new OfflinePlayer[]{offline});
        when(server.getOfflinePlayerIfCached("cachedminer")).thenReturn(cached);
        var identities = new PlayerIdentities(server);

        assertEquals(onlineId, identities.resolve("IRONMINER").id());
        assertEquals(offline.getUniqueId(), identities.resolve("OLDMINER").id());
        assertEquals(cached.getUniqueId(), identities.resolve("cachedminer").id());
        assertNull(identities.resolve("Iron").id());
        assertNull(identities.resolve("1-1-1-1-1").id());
        assertNull(identities.resolve("UnknownMiner").id());
        assertEquals(List.of("IronMiner"), identities.completeOnline("IRON"));
        verify(server, never()).getOfflinePlayer(anyString());
    }

    @Test
    void rejectsAnAmbiguousNameButAcceptsTheExplicitUuid() {
        var first = profile(UUID.randomUUID(), "Miner");
        var second = profile(UUID.randomUUID(), "mInEr");
        Server server = mock(Server.class);
        when(server.getOnlinePlayers()).thenAnswer(ignored -> List.of());
        when(server.getOfflinePlayers()).thenReturn(new OfflinePlayer[]{first, second});

        var identities = new PlayerIdentities(server);
        var ambiguous = identities.resolve("MINER");
        assertTrue(ambiguous.ambiguous());
        assertNull(ambiguous.id());
        assertEquals(first.getUniqueId(), identities.resolve(first.getUniqueId().toString()).id());
    }

    @Test
    void aRenameUpdatesTheNameAndKeepsTheUuidAfterLogout() {
        UUID id = UUID.randomUUID();
        var old = profile(id, "OldMiner");
        CachedServer server = mock(CachedServer.class);
        when(server.getOnlinePlayers()).thenAnswer(ignored -> List.of());
        when(server.getOfflinePlayers()).thenReturn(new OfflinePlayer[]{old});
        when(server.getOfflinePlayerIfCached("OldMiner")).thenReturn(old);
        var identities = new PlayerIdentities(server);
        var renamed = mock(Player.class);
        when(renamed.getUniqueId()).thenReturn(id);
        when(renamed.getName()).thenReturn("NewMiner");
        var joined = mock(PlayerJoinEvent.class);
        when(joined.getPlayer()).thenReturn(renamed);
        identities.onJoin(joined);

        assertNull(identities.resolve("OldMiner").id());
        assertEquals(id, identities.resolve("newminer").id());
        assertEquals("NewMiner", identities.name(id));
        assertFalse(identities.resolve(id.toString()).ambiguous());
        assertEquals(id, identities.resolve(id.toString()).id());
    }

    private static OfflinePlayer profile(UUID id, String name) {
        OfflinePlayer profile = mock(OfflinePlayer.class);
        when(profile.getUniqueId()).thenReturn(id);
        when(profile.getName()).thenReturn(name);
        return profile;
    }
}
