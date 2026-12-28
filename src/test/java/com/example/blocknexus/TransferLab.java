package com.example.blocknexus;

import org.bukkit.Bukkit;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.plugin.java.JavaPlugin;
import org.mockito.MockedStatic;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.SQLException;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/** A fresh plugin facade, lease, outbox and database session on every boot. */
final class TransferLab implements AutoCloseable {
    static final UUID A = new UUID(0, 1), B = new UUID(0, 2), C = new UUID(0, 3);
    static final NetworkedBins.Bin STONE = StorageTestFixture.STONE;
    static final String GROUP = STONE.worldGroup();
    final JavaPlugin plugin;
    final StorageDatabase db;
    final TransferOutbox box;
    private StorageManager manager;
    private final Path root;

    TransferLab(Path root) throws IOException {
        this(root, new YamlConfiguration());
    }

    TransferLab(Path root, YamlConfiguration config) throws IOException {
        this.root = root;
        plugin = StorageTestFixture.plugin(root, config);
        db = spy(new StorageDatabase(plugin));
        box = new TransferOutbox(TransferOutbox.directory(root));
        box.acquire();
    }

    void recover() throws Exception {
        StorageMigration.prepare(plugin, db, box);
    }

    StorageManager start() throws Exception {
        recover();
        manager = new StorageManager(plugin, db, box);
        return manager;
    }

    static MockedStatic<Bukkit> serverThread() {
        var bukkit = mockStatic(Bukkit.class);
        bukkit.when(Bukkit::isPrimaryThread).thenReturn(true);
        return bukkit;
    }

    long sql(String query) throws SQLException {
        try (var c = db.openExistingConnection()) {
            return StorageTestFixture.scalar(c, query);
        }
    }

    long count(String table) throws SQLException {
        return sql("SELECT COUNT(*) FROM nexus_" + table);
    }

    List<Path> files(String suffix) throws IOException {
        try (var files = Files.list(TransferOutbox.directory(root))) {
            return files.filter(p -> p.toString().endsWith(suffix)).sorted().toList();
        }
    }

    void clean() throws IOException {
        assertTrue(files(".intent").isEmpty());
        assertTrue(files(".ready").isEmpty());
        assertTrue(files(".filter").isEmpty());
    }

    static void resolve(Path root, String name, int moved) throws Exception {
        TransferRecovery.main(new String[]{root.toString(), name, Integer.toString(moved)});
    }

    @Override public void close() throws Exception {
        if (manager != null && !manager.databaseWriter().isShutdown()) {
            manager.close();
        }
        if (manager != null) assertTrue(manager.databaseWriter().awaitTermination(10, TimeUnit.SECONDS));
        box.close();
    }
}
