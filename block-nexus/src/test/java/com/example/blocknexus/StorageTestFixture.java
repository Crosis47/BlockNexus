package com.example.blocknexus;

import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.plugin.java.JavaPlugin;

import java.nio.file.Path;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.logging.Logger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

final class StorageTestFixture {
    static final NetworkedBins.Bin STONE =
        new NetworkedBins.Bin("builders", NexusTrackingManager.TrackingMode.PLAYER, "STONE");

    private StorageTestFixture() {}

    static JavaPlugin plugin(Path folder, YamlConfiguration config) {
        JavaPlugin plugin = mock(JavaPlugin.class);
        when(plugin.getDataFolder()).thenReturn(folder.toFile());
        when(plugin.getConfig()).thenReturn(config);
        when(plugin.getLogger()).thenReturn(Logger.getLogger("BlockNexus storage tests"));
        return plugin;
    }

    static void seal(TransferOutbox outbox, TransferOutbox.Entry entry) throws Exception {
        outbox.prepare(entry);
        outbox.seal(entry);
    }

    static long scalar(Connection connection, String query) throws SQLException {
        try (var sql = connection.createStatement(); var rows = sql.executeQuery(query)) {
            assertTrue(rows.next(), query);
            return rows.getLong(1);
        }
    }

    static void link(NetworkedBins bins, UUID sender, UUID recipient) throws Exception {
        assertTrue(bins.invite(sender, recipient, STONE));
        assertEquals(NetworkedBins.Status.COMMITTED, accept(bins, recipient, STONE).status());
    }

    static NetworkedBins.Result accept(NetworkedBins bins, UUID recipient, NetworkedBins.Bin bin) throws Exception {
        return bins.accept(recipient, bins.invitations(recipient).getFirst(), bins.networkId(recipient, bin),
            () -> true, () -> true, () -> NexusTrackingManager.NetworkBinding.BOUND, Runnable::run).get(5, TimeUnit.SECONDS);
    }

    static NetworkedBins.Departure leave(NetworkedBins bins, UUID player, NetworkedBins.Bin bin) throws Exception {
        var result = bins.leave(player, bin, bins.networkId(player, bin), () -> true, Runnable::run).get(5, TimeUnit.SECONDS);
        assertEquals(NetworkedBins.Status.COMMITTED, result.status());
        return result.departure();
    }
}
