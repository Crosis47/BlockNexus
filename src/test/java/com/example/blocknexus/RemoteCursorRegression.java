package com.example.blocknexus;

import org.bukkit.configuration.file.YamlConfiguration;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.SQLException;

import static com.example.blocknexus.TransferLab.*;
import static java.util.concurrent.TimeUnit.SECONDS;
import static org.junit.jupiter.api.Assertions.*;

class RemoteCursorRegression {
    @TempDir Path root;

    @ParameterizedTest
    @ValueSource(strings = {"mysql", "mariadb"})
    void remoteClaim(String type) throws Exception {
        String key = "blocknexus.test.gap." + type + ".";
        var config = new YamlConfiguration();
        String prefix = "storage." + type + ".";
        config.set("storage.type", type);
        config.set(prefix + "host", "127.0.0.1");
        config.set(prefix + "port", Integer.parseInt(System.getProperty(key + "port")));
        config.set(prefix + "username", System.getProperty(key + "user", "root"));
        config.set(prefix + "password", System.getProperty(key + "password", ""));
        config.set(prefix + "database", "nexus_gap");
        config.set(prefix + "ssl-mode", type.equals("mysql") ? "DISABLED" : "disable");
        try (var server = serverThread(); var lab = new TransferLab(root, config)) {
            assertEquals(0, lab.sql("SELECT COUNT(*) FROM information_schema.tables WHERE table_schema=DATABASE()"),
                "dedicated empty nexus_gap schema required");
            var manager = lab.start();
            var gap = manager.reserveCraftUpgrade(GROUP, A, 2, "test");
            assertNotNull(gap);
            var later = manager.transfer(B, STONE, 3, -1, "pickup", n -> n);
            assertEquals(3, later.accepted());
            manager.leaveCraftUpgradeUnconfirmed(gap);
            assertThrows(java.util.concurrent.ExecutionException.class,
                () -> later.committed().toCompletableFuture().get(10, SECONDS));
            assertEquals(0, lab.count("transfer_cursors"));
            assertEquals(0, lab.count("storage"));
            assertEquals(1, lab.files(".ready").size());
        }
        String name;
        try (var lab = new TransferLab(root, config)) {
            assertThrows(IOException.class, lab::recover);
            name = lab.box.unconfirmed().getFirst().getFileName().toString();
        }
        resolve(root, name, 1);
        var directory = TransferOutbox.directory(root);
        var upgrade = directory.resolve(name.replace(".intent", ".ready"));
        var upgradeBytes = Files.readAllBytes(upgrade);
        Path pickup;
        try (var lab = new TransferLab(root, config)) {
            assertEquals(2, lab.box.ready().size());
            pickup = lab.box.ready().getLast();
        }
        var pickupBytes = Files.readAllBytes(pickup);
        var slots = new java.util.ArrayList<Integer>();
        for (int i = 0; i < 2; i++) {
            // Repeat the last ready record as if SQL succeeded just before acknowledgment.
            if (i == 1) Files.write(pickup, pickupBytes);
            try (var lab = new TransferLab(root, config)) {
                var manager = lab.start();
                lab.clean();
                assertEquals(3, manager.networkedBins().own(B, STONE));
                assertEquals(3, lab.sql("SELECT SUM(amount) FROM nexus_lifetime_player_totals"));
                assertEquals(2, lab.sql("SELECT last_sequence FROM nexus_transfer_cursors"));
                assertEquals(0, lab.count("admin_audit"));
                slots.add(manager.getUpgradedSlots(GROUP, A));
            }
        }
        assertEquals(java.util.List.of(2, 2), slots);
        try (var lab = new TransferLab(root, config); var c = lab.db.openConnection()) {
            var mismatch = lab.box.entry(B, STONE, null, 5, 1, -1, "stale balance");
            var error = assertThrows(SQLException.class, () -> TransferPersistence.replay(c, type, mismatch));
            assertTrue(error.getMessage().contains("balance mismatch"), error.getMessage());
            assertEquals(1, lab.count("transfer_cursors"));
            assertEquals(3, lab.sql("SELECT SUM(amount) FROM nexus_storage"));
            assertEquals(3, lab.sql("SELECT SUM(amount) FROM nexus_lifetime_player_totals"));
        }
        // A record older than the cursor is indistinguishable from a legacy gap.
        Files.write(upgrade, upgradeBytes);
        try (var lab = new TransferLab(root, config)) {
            var failure = assertThrows(SQLException.class, lab::recover);
            assertTrue(failure.getMessage().contains("behind cursor 2"));
            assertArrayEquals(upgradeBytes, Files.readAllBytes(upgrade));
            assertEquals(2, lab.sql("SELECT last_sequence FROM nexus_transfer_cursors"));
            assertEquals(3, lab.sql("SELECT SUM(amount) FROM nexus_lifetime_player_totals"));
        }
    }
}
