package com.example.blocknexus.smoke;

import org.junit.jupiter.api.Test;

import java.io.File;
import java.io.IOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.charset.StandardCharsets;
import java.sql.DriverManager;
import java.time.Duration;
import java.util.UUID;
import java.util.List;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.jar.JarEntry;
import java.util.jar.JarOutputStream;

import static org.junit.jupiter.api.Assertions.*;

class PaperSmokeIT {
    private static final String FAILURE = "BLOCK_NEXUS_SMOKE_FAILED";
    private static final byte[] CORRUPT_SAMPLE = {(byte) 0xc3, 0x28, 0x00, 0x5b};
    private static final byte[] CORRUPT_ENCODING = (
        "item:\n  ==: org.bukkit.inventory.ItemStack\n  v: 4189\n  type: GUNPOWDER\n# \u00c3\n"
    ).getBytes(StandardCharsets.ISO_8859_1);
    private static final UUID PLAYER_ID = UUID.nameUUIDFromBytes("OfflinePlayer:NexusProbe".getBytes(StandardCharsets.UTF_8));
    private static final String SQLITE_READY = "DECLARED_SQLITE_STARTUP_PASS";
    private static final Path SQLITE_LIBRARY = Path.of("org/xerial/sqlite-jdbc/3.46.0.1");
    private static final Path MARIADB_LIBRARY = Path.of("org/mariadb/jdbc/mariadb-java-client/4.0.0");

    @Test
    void paperExercisesAdminScopesPickupAndInventoryRecovery() throws Exception {
        assertTrue(Boolean.getBoolean("blocknexus.test.acceptEula"),
            "Read the Minecraft EULA and set -Dblocknexus.test.acceptEula=true to start the test server");
        Path paper = requiredFile("blocknexus.test.paperJar");
        Path geyser = requiredFile("blocknexus.test.geyserJar");
        Path plugin = requiredFile("blocknexus.test.pluginJar");
        Path run = Files.createTempDirectory(Path.of(System.getProperty("blocknexus.test.buildDirectory")), "paper-smoke-");
        System.out.println("Paper smoke logs: " + run);
        var plugins = Files.createDirectory(run.resolve("plugins"));
        var pluginData = Files.createDirectory(plugins.resolve("BlockNexus"));
        Files.copy(plugin, plugins.resolve("BlockNexus.jar"));
        String mysqlMarker = UUID.randomUUID().toString();
        String mariaDbMarker = UUID.randomUUID().toString();
        Path configFile = pluginData.resolve("config.yml");
        String originalConfig = """
            # Keep this comment in the backup.
            tracking:
              player-select:
                enabled: true
            storage:
              type: sqlite
              mysql:
                password: "%s"
              mariadb:
                password: "%s"
            """.formatted(mysqlMarker, mariaDbMarker);
        Files.writeString(configFile, originalConfig);
        Path olderBackup = pluginData.resolve("config.yml.bak-20000101-000000");
        String olderContents = "# Existing backup\n";
        Files.writeString(olderBackup, olderContents);
        Files.writeString(pluginData.resolve("world-groups.yml"), "default-world-group: default\nworld-groups:\n  default: {}\n");
        Files.writeString(pluginData.resolve("resource-packs.yml"), "java:\n  enabled: false\n");
        Path storage = pluginData.resolve("storage.db");
        seedVoidFilter(storage);
        writeProbeJar(plugins.resolve("BlockNexusSmoke.jar"));
        warmPaperCache(run);
        var sqliteJar = run.resolve("libraries").resolve(SQLITE_LIBRARY).resolve("sqlite-jdbc-3.46.0.1.jar");
        var mariaDbJar = run.resolve("libraries").resolve(MARIADB_LIBRARY).resolve("mariadb-java-client-4.0.0.jar");
        assertFalse(Files.exists(sqliteJar));
        assertFalse(Files.exists(mariaDbJar));

        int port;
        try (var socket = new ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))) {
            port = socket.getLocalPort();
        }
        Files.writeString(run.resolve("eula.txt"), "eula=true\n");
        Files.writeString(run.resolve("server.properties"), """
            server-ip=127.0.0.1
            server-port=%d
            online-mode=false
            white-list=false
            difficulty=peaceful
            level-name=smoke-world
            level-type=minecraft:flat
            generator-settings={"layers":[{"block":"minecraft:bedrock","height":1},{"block":"minecraft:grass_block","height":1}],"biome":"minecraft:plains","structure_overrides":[]}
            view-distance=3
            simulation-distance=3
            spawn-protection=0
            """.formatted(port));
        Path serverLog = run.resolve("paper.log");
        var command = List.of(java(), "-Xms384M", "-Xmx1G",
            "-Dblocknexus.test.geyserJar=" + geyser,
            "-Dterminal.jline=false", "-Dterminal.ansi=false",
            "-Dorg.bukkit.plugin.java.LibraryLoader.centralURL=https://repo.maven.apache.org/maven2",
            "-jar", paper.toString(), "nogui");
        Path upgradeBackup;
        Process server = start(run, serverLog, command);
        try {
            await(serverLog, "For help, type \"help\"", Duration.ofMinutes(3), server);
            await(serverLog, SQLITE_READY, Duration.ofSeconds(5), server);
            assertTrue(Files.isRegularFile(pluginData.resolve("storage.db")));
            assertFalse(Files.exists(pluginData.resolve("lib")));
            assertTrue(Files.isRegularFile(sqliteJar));
            assertTrue(Files.isRegularFile(mariaDbJar));
            try (var backups = Files.list(pluginData)) {
                var newBackups = backups.filter(path -> path.getFileName().toString().startsWith("config.yml.bak-"))
                    .filter(path -> !path.equals(olderBackup)).toList();
                assertEquals(1, newBackups.size());
                upgradeBackup = newBackups.getFirst();
            }
            assertTrue(Files.readString(upgradeBackup).equals(originalConfig), "backup must preserve the original config");
            assertEquals(olderContents, Files.readString(olderBackup));
            String upgraded = Files.readString(configFile);
            assertTrue(upgraded.contains(mysqlMarker) && upgraded.contains(mariaDbMarker),
                "upgrade must preserve inactive backend settings");
            String startupLog = Files.readString(serverLog);
            assertTrue(startupLog.contains("Saved a full pre-upgrade config.yml backup as " + upgradeBackup.getFileName()));
            assertTrue(startupLog.contains("It contains a configured database password."));
            assertFalse(startupLog.contains(mysqlMarker) || startupLog.contains(mariaDbMarker),
                "startup log must omit the password values");
            System.out.println("P3_04_CONFIG_BACKUP_PASS");
            System.out.println("SQLITE_COLD_START_PASS");
            Path clientArgs = clientArguments(run, geyser, port);
            for (int join = 1; join <= 3; join++) {
                Path clientLog = run.resolve("client-" + join + ".log");
                String marker = switch (join) {
                    case 1 -> "CUSTODY_RETRY_PASS";
                    case 2 -> "CUSTODY_JOIN_2_PASS";
                    default -> "VOID_FILTER_DEFERRED_RETURN_PASS";
                };
                Path clientFolder = Files.createDirectory(run.resolve("client-" + join));
                Process client = start(clientFolder, clientLog, List.of(java(), "@" + clientArgs));
                try {
                    try {
                        await(serverLog, marker, Duration.ofSeconds(join == 1 ? 95 : 70), server, client);
                    } catch (AssertionError failure) {
                        failure.addSuppressed(new AssertionError(logs(clientLog)));
                        throw failure;
                    }
                    if (join < 3) {
                        assertTrue(client.waitFor(15, TimeUnit.SECONDS), () -> logs(serverLog, clientLog));
                        assertEquals(0, client.exitValue(),
                            () -> logs(serverLog, clientLog));
                    }
                } finally {
                    stop(client);
                }
            }

            String report = Files.readString(serverLog);
            for (String marker : List.of("CONFIG_TRANSACTION_PASS", "P3_02_SHORTCUT_ACCESS_PASS", "P3_01_FEEDBACK_PASS", "COMMAND_IDENTITIES_AND_DELIVERY_PASS", "P1_07_JAVA_LAYOUT_PASS", "P1_07_BEDROCK_LAYOUT_PASS", "P1_11_NAVIGATION_PASS",
                "EMPTY_SERVER_NODES_PASS", "NEXUS_FIRST_PICKUP_PASS", "NEXUS_FIRST_FULL_HOTBAR_PLACEMENT_PASS", "PICKUP_PARTIAL_PASS", "PICKUP_NO_FIT_PASS", "PICKUP_CANCELLED_PASS",
                "PICKUP_NATIVE_ADMISSION_FAILURE_PASS",
                "CUSTODY_DEATH_DROP_PASS", "CUSTODY_KEEP_INVENTORY_PASS", "CUSTODY_LATE_KEEP_PASS", "CUSTODY_MONITOR_KEEP_PASS",
                "CUSTODY_CLEARED_KEEP_PASS", "CUSTODY_FULL_INVENTORY_PASS",
                "CUSTODY_CURSOR_RESTORE_PASS", "CUSTODY_REPLACED_PASS", "CUSTODY_CURSOR_PASS", "CUSTODY_EXTERNAL_PASS",
                "CUSTODY_LATE_EXTERNAL_PASS", "CUSTODY_CANCELLED_PLAYER_DROP_PASS",
                "CUSTODY_CANCELLED_DROP_PASS", "CUSTODY_RETRY_PASS", "CUSTODY_JOIN_2_PASS", "CUSTODY_JOIN_3_PASS",
                "LONG_LEADERBOARD_COMMANDS_PASS", "VOID_FILTER_INACTIVE_PASS", "VOID_FILTER_TYPE_MATCH_PASS", "VOID_FILTER_MATERIAL_BUCKET_PASS",
                "VOID_FILTER_LIVE_POLICY_PASS", "VOID_FILTER_SLOW_SAVE_AND_COMPETING_EDITS_PASS",
                "VOID_FILTER_FAILED_WRITES_PASS", "VOID_FILTER_ROW_CONFLICT_PASS", "VOID_FILTER_SLOW_CLEAR_PASS",
                "VOID_FILTER_CHANGED_GROUP_PASS", "VOID_FILTER_WRITER_QUEUE_AND_CLOSED_MENU_PASS",
                "ADMIN_ONLINE_SCOPE_PASS", "ADMIN_OFFLINE_SCOPE_PASS", "ADMIN_RECONNECT_SCOPE_PASS",
                "ADMIN_MERGE_STALE_AND_REPLAY_PASS", "ADMIN_MERGE_DISCONNECT_PASS",
                "PERSONAL_MENU_DISPATCH_PASS", "ADMIN_MENU_DISPATCH_PASS", "ADMIN_TRANSFER_QUANTITIES_PASS",
                "MENU_VALUES_IN_PLACE_PASS", "NETWORK_MENU_GESTURES_PASS",
                "NEXUS_CREATIVE_GESTURES_PASS", "JAVA_PLAYER_BINDINGS_PASS", "BEDROCK_PLAYER_BINDINGS_PASS",
                "JAVA_SERVER_BINDINGS_PASS", "BEDROCK_SERVER_BINDINGS_PASS", "ORPHAN_BINDING_RECOVERY_PASS",
                "BINDING_REPAIR_AND_CAPACITY_PASS", "P1_10_WORLD_LINKS_WITHOUT_MULTIVERSE_PASS", "P1_14_NATIVE_CRAFT_UPGRADES_PASS", "P1_15_CAPACITY_AUTHORITY_PASS", "P1_15_RAISED_BASE_PICKUP_PASS",
                "P1_15_LINKED_NODE_ACCESS_PASS", "P1_16_PLACEMENT_SCOPE_PASS",
                "P1_17_PICK_STOCKED_PASS", "P1_17_PICK_EMPTY_PASS", "P1_17_PICK_LOOSE_PASS", "P1_17_PICK_DENIED_PASS",
                "P1_17_PICK_UNBOUND_PASS", "P1_17_PICK_ENTITY_PASS", "PROJECTION_COALESCED_CUSTODY_PASS", "P1_02_RELOAD_MENUS_AND_TASKS_PASS",
                "P1_02_RELOAD_PLACEMENT_PASS", "NETWORK_INVITE_DECLINE_PASS", "NETWORK_INVITE_RECONNECT_PASS",
                "NETWORK_CHANGED_GROUP_PASS", "NETWORK_SLOW_JOIN_TICKS_PASS",
                "NETWORK_MERGED_ACTIVITY_PASS", "MENU_ASYNC_DIRTY_CELLS_PASS", "NETWORK_UNAVAILABLE_LEAVE_TICKS_PASS", "NETWORK_LEAVE_RETRY_PASS")) {
                assertTrue(report.contains(marker), () -> logs(serverLog));
                System.out.println(marker);
            }
            assertTrue(Files.readString(run.resolve("client-1.log")).contains("NEXUS_CREATIVE_CLIENT_RESYNC_PASS"),
                () -> logs(run.resolve("client-1.log"), serverLog));
            var clientPackets = Files.readAllLines(run.resolve("client-1.log"));
            assertTrue(clientPackets.contains("NEXUS_INSTRUCTIONS_FALLBACK"), () -> logs(run.resolve("client-1.log")));
            assertEquals(List.of("NEXUS_RECOVERY_LIST GRANITE",
                    "NEXUS_RECOVERY_LIST POLISHED_GRANITE", "NEXUS_RECOVERY_LIST POLISHED_GRANITE"),
                clientPackets.stream().filter(line -> line.startsWith("NEXUS_RECOVERY_LIST")).toList(),
                "Command listings should match the hidden stock, with no listing triggered by the former button");
            var feedback = clientPackets.stream().filter(line -> line.startsWith("P3_01 ")).toList();
            assertEquals(List.of("P3_01 BEGIN", "P3_01 PERSONAL minecraft:block.vault.insert_item",
                    "P3_01 UNLOCK CHAT", "P3_01 UNLOCK CHAT", "P3_01 WORLD minecraft:block.ender_chest.open",
                    "P3_01 WORLD minecraft:block.ender_chest.close",
                    "P3_01 FULL", "P3_01 FULL", "P3_01 FULL", "P3_01 CULL", "P3_01 END"),
                feedback, () -> logs(run.resolve("client-1.log"), serverLog));
            var pickupSounds = clientPackets.stream().filter(line -> line.startsWith("NEXUS_PICKUP_SOUND ")).toList();
            var expectedPickupSounds = new java.util.ArrayList<String>();
            var audiblePickups = Set.of("protected full fit", "protected partial fit", "protected zero fit",
                "protected capped full fit", "protected capped partial fit", "protected capped zero fit",
                "direct full fit", "direct partial fit", "direct zero fit", "direct capped full fit", "retry");
            for (String phase : List.of("protected full fit", "protected partial fit", "protected zero fit",
                "protected capped full fit", "protected capped partial fit", "protected capped zero fit",
                "disabled auto-pickup", "ineligible block metadata", "attempt veto", "late attempt veto", "pickup delay",
                "different owner", "legacy pickup veto with room", "entity pickup veto with room",
                "legacy pickup veto with no room", "entity pickup veto with no room", "mutated zero-fit drop",
                "direct full fit", "direct partial fit", "direct zero fit", "direct capped full fit",
                "Void Filter with room", "Void Filter with zero room", "failed with vanilla room", "failed", "retry", "muted", "end")) {
                expectedPickupSounds.add("NEXUS_PICKUP_SOUND " + phase);
                if (audiblePickups.contains(phase)) expectedPickupSounds.add("NEXUS_PICKUP_SOUND PLAYER 0.2 1.8");
            }
            assertEquals(expectedPickupSounds, pickupSounds, () -> logs(run.resolve("client-1.log"), serverLog));
            var craftPackets = clientPackets.stream().filter(line -> line.startsWith("P1_14_")).toList();
            var expectedCraftPackets = new java.util.ArrayList<String>();
            for (String name : List.of("normal", "shift", "full-inventory", "blocked-cursor", "number-key",
                "blocked-number-key", "drop", "control-drop", "cancelled")) {
                expectedCraftPackets.add("P1_14_BEGIN " + name);
                if (List.of("normal", "shift", "number-key", "drop", "control-drop").contains(name)) {
                    expectedCraftPackets.add("P1_14_SUCCESS");
                }
                expectedCraftPackets.add("P1_14_END " + name);
            }
            assertEquals(expectedCraftPackets, craftPackets, () -> logs(run.resolve("client-1.log"), serverLog));
            var packets = Files.readAllLines(run.resolve("client-1.log")).stream()
                .filter(line -> line.startsWith("VOID_FILTER_PACKET ")).toList();
            int failureStart = packets.indexOf("VOID_FILTER_PACKET FAILURE_CHECK_BEGIN");
            int failureEnd = packets.indexOf("VOID_FILTER_PACKET FAILURE_CHECK_END");
            assertTrue(failureStart >= 0 && failureEnd > failureStart, () -> logs(run.resolve("client-1.log")));
            assertEquals(java.util.Collections.nCopies(3,
                "VOID_FILTER_PACKET FAILURE"),
                packets.subList(failureStart + 1, failureEnd), () -> logs(run.resolve("client-1.log")));
            assertEquals(1, Files.readAllLines(run.resolve("client-1.log")).stream()
                .filter("NEXUS_BASALT_INVITATION"::equals).count(), () -> logs(run.resolve("client-1.log"), serverLog));
            assertFalse(Files.readString(run.resolve("client-2.log")).contains("NEXUS_BASALT_INVITATION"),
                () -> logs(run.resolve("client-2.log"), serverLog));
            assertTrue(report.contains("Could not confirm Nexus Node Network membership: [SQLITE_BUSY]"),
                () -> logs(serverLog));
            assertFalse(report.contains(FAILURE), () -> logs(serverLog));
        } finally {
            stopServer(server);
        }

        Files.createFile(run.resolve("expect-void-filter-restart"));
        Path warmLog = run.resolve("paper-sqlite-warm.log");
        try (var files = Files.list(pluginData.resolve("transfer-outbox"))) {
            assertEquals(1, files.filter(p -> p.toString().endsWith(".filter")).count());
        }
        verifyRestartedFilterReturn(run, warmLog, command);
        try (var files = Files.list(pluginData.resolve("transfer-outbox"))) {
            assertEquals(0, files.filter(p -> p.toString().endsWith(".filter")).count());
        }
        assertVoidFilterRows(storage);
        System.out.println("VOID_FILTER_RESTART_PASS");
        assertFalse(Files.exists(pluginData.resolve("lib")));
        assertFalse(Files.readString(warmLog).contains("Saved a full pre-upgrade config.yml backup"),
            "unchanged config must not create an unnecessary backup");
        assertTrue(Files.readString(upgradeBackup).equals(originalConfig), "restart must preserve the upgrade backup");
        assertEquals(olderContents, Files.readString(olderBackup));
        System.out.println("SQLITE_WARM_START_PASS");

        Path oldLib = Files.createDirectory(pluginData.resolve("lib"));
        Path interruptedJar = oldLib.resolve("sqlite-jdbc-3.46.0.1.jar");
        Path corruptJar = oldLib.resolve("mariadb-java-client-4.0.0.jar");
        byte[] partialZip = {'P', 'K', 3, 4};
        Files.write(interruptedJar, partialZip);
        Files.writeString(corruptJar, "corrupt legacy download");
        var offline = new java.util.ArrayList<>(command);
        // Point the server's library resolver at an unreachable repository for the cached restart.
        int unavailableProxy;
        try (var socket = new ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))) {
            unavailableProxy = socket.getLocalPort();
        }
        offline.addAll(1, List.of("-Dhttp.proxyHost=127.0.0.1", "-Dhttps.proxyHost=127.0.0.1",
            "-Dhttp.proxyPort=" + unavailableProxy, "-Dhttps.proxyPort=" + unavailableProxy));
        offline.set(offline.indexOf("-Dorg.bukkit.plugin.java.LibraryLoader.centralURL=https://repo.maven.apache.org/maven2"),
            "-Dorg.bukkit.plugin.java.LibraryLoader.centralURL=http://127.0.0.1:" + unavailableProxy);
        verifySqliteRestart(run, run.resolve("paper-sqlite-offline.log"), offline);
        assertArrayEquals(partialZip, Files.readAllBytes(interruptedJar));
        assertEquals("corrupt legacy download", Files.readString(corruptJar));
        assertTrue(Files.isRegularFile(sqliteJar));
        assertTrue(Files.isRegularFile(mariaDbJar));
        System.out.println("SQLITE_OFFLINE_LEGACY_CACHE_PASS");

        Files.writeString(pluginData.resolve("world-groups.yml"), """
            default-world-group: default
            world-groups:
              default:
                allow:
                  use: "false"
            """);
        Files.createFile(run.resolve("expect-invalid-policy"));
        Path rejectedLog = run.resolve("paper-invalid-policy.log");
        Process rejected = start(run, rejectedLog, command);
        try {
            await(rejectedLog, "INVALID_POLICY_STARTUP_PASS", Duration.ofMinutes(3), rejected);
            assertTrue(Files.readString(rejectedLog).contains("world-groups.default.allow.use must be a boolean"));
        } finally {
            stopServer(rejected);
        }
        System.out.println("INVALID_POLICY_STARTUP_PASS");
    }

    private static void seedVoidFilter(Path storage) throws Exception {
        try (var connection = DriverManager.getConnection("jdbc:sqlite:" + storage);
             var statement = connection.createStatement()) {
            statement.execute("""
                CREATE TABLE nexus_trash_filter (uuid VARCHAR(36) NOT NULL, slot INTEGER NOT NULL,
                    material VARCHAR(128) NOT NULL, item_stack TEXT, PRIMARY KEY (uuid, slot))
                """);
            try (var row = connection.prepareStatement("INSERT INTO nexus_trash_filter VALUES(?,?,?,?)")) {
                row.setString(1, PLAYER_ID.toString());
                row.setInt(2, 0);
                row.setString(3, "ROTTEN_FLESH");
                row.setBytes(4, CORRUPT_SAMPLE);
                row.executeUpdate();
                row.setInt(2, 1);
                row.setString(3, "STRING");
                row.setString(4, null);
                row.executeUpdate();
                row.setInt(2, 2);
                row.setString(3, "BONE");
                row.setString(4, "item: BONE");
                row.executeUpdate();
                row.setInt(2, 3);
                row.setString(3, "FEATHER");
                row.setString(4, "item:\n  ==: org.bukkit.inventory.ItemStack\n  v: 4189\n  type: FEATHER\n");
                row.executeUpdate();
                row.setInt(2, 52);
                row.setString(3, "BRICK");
                row.setString(4, "item:\n  ==: org.bukkit.inventory.ItemStack\n  v: 4189\n  type: BRICK\n");
                row.executeUpdate();
                row.setInt(2, 4);
                row.setString(3, "GUNPOWDER");
                row.setBytes(4, CORRUPT_ENCODING);
                row.executeUpdate();
                row.setInt(2, 6);
                row.setString(3, "Unknown legacy item");
                row.setBytes(4, CORRUPT_SAMPLE);
                row.executeUpdate();
            }
        }
    }

    private static void assertVoidFilterRows(Path storage) throws Exception {
        try (var connection = DriverManager.getConnection("jdbc:sqlite:" + storage);
             var query = connection.prepareStatement("SELECT slot, item_stack FROM nexus_trash_filter WHERE uuid=? ORDER BY slot")) {
            query.setString(1, PLAYER_ID.toString());
            try (var rows = query.executeQuery()) {
                assertTrue(rows.next());
                assertEquals(0, rows.getInt(1));
                assertTrue(rows.getString(2).contains("item:"));
                assertTrue(rows.next());
                assertEquals(2, rows.getInt(1));
                assertEquals("item: BONE", rows.getString(2));
                assertTrue(rows.next());
                assertEquals(3, rows.getInt(1));
                assertTrue(rows.next());
                assertEquals(4, rows.getInt(1));
                assertArrayEquals(CORRUPT_ENCODING, rows.getBytes(2));
                assertTrue(rows.next());
                assertEquals(6, rows.getInt(1));
                assertArrayEquals(CORRUPT_SAMPLE, rows.getBytes(2));
                assertTrue(rows.next());
                assertEquals(52, rows.getInt(1));
                assertFalse(rows.next());
            }
        }
    }

    @Test
    void paperResolvesWorldFamiliesWithMultiverse() throws Exception {
        String multiverse = System.getProperty("blocknexus.test.multiverseJars");
        org.junit.jupiter.api.Assumptions.assumeTrue(multiverse != null,
            "Set blocknexus.test.multiverseJars to the directory containing the three Multiverse plugin jars");
        assertTrue(Boolean.getBoolean("blocknexus.test.acceptEula"),
            "Read the Minecraft EULA and set -Dblocknexus.test.acceptEula=true to start the test server");
        Path paper = requiredFile("blocknexus.test.paperJar");
        Path geyser = requiredFile("blocknexus.test.geyserJar");
        Path plugin = requiredFile("blocknexus.test.pluginJar");
        Path run = Files.createTempDirectory(Path.of(System.getProperty("blocknexus.test.buildDirectory")), "paper-multiverse-");
        System.out.println("Paper Multiverse logs: " + run);
        var plugins = Files.createDirectory(run.resolve("plugins"));
        for (String name : List.of("multiverse-core.jar", "multiverse-netherportals.jar", "multiverse-inventories.jar")) {
            Files.copy(Path.of(multiverse, name), plugins.resolve(name));
        }
        var data = Files.createDirectory(plugins.resolve("BlockNexus"));
        Files.copy(plugin, plugins.resolve("BlockNexus.jar"));
        Files.writeString(data.resolve("config.yml"), "tracking:\n  player-select:\n    enabled: true\n");
        Files.writeString(data.resolve("world-groups.yml"), "default-world-group: default\nworld-groups:\n  default: {}\n");
        Files.writeString(data.resolve("resource-packs.yml"), "java:\n  enabled: false\n");
        Files.createFile(run.resolve("expect-multiverse-links"));
        writeProbeJar(plugins.resolve("BlockNexusSmoke.jar"));
        warmPaperCache(run);

        int port;
        try (var socket = new ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))) {
            port = socket.getLocalPort();
        }
        Files.writeString(run.resolve("eula.txt"), "eula=true\n");
        Files.writeString(run.resolve("server.properties"), """
            server-ip=127.0.0.1
            server-port=%d
            online-mode=false
            white-list=false
            level-name=smoke-world
            level-type=minecraft:flat
            generator-settings={"layers":[{"block":"minecraft:bedrock","height":1},{"block":"minecraft:grass_block","height":1}],"biome":"minecraft:plains","structure_overrides":[]}
            view-distance=3
            simulation-distance=3
            spawn-protection=0
            """.formatted(port));
        Path serverLog = run.resolve("paper.log");
        Process server = start(run, serverLog, List.of(java(), "-Xms384M", "-Xmx1G",
            "-Dterminal.jline=false", "-Dterminal.ansi=false",
            "-Dorg.bukkit.plugin.java.LibraryLoader.centralURL=https://repo.maven.apache.org/maven2",
            "-jar", paper.toString(), "nogui"));
        try {
            await(serverLog, "For help, type \"help\"", Duration.ofMinutes(3), server);
            Path clientLog = run.resolve("client.log");
            Path clientArgs = clientArguments(run, geyser, port);
            var clientFolder = Files.createDirectory(run.resolve("client"));
            Process client = start(clientFolder, clientLog, List.of(java(), "@" + clientArgs));
            try {
                await(serverLog, "P1_10_MULTIVERSE_WORLD_LINKS_PASS", Duration.ofSeconds(85), server, client);
                assertFalse(Files.readString(serverLog).contains(FAILURE), () -> logs(serverLog, clientLog));
                assertTrue(Files.readString(serverLog).contains("P3_02_UNLOADED_ANCHOR_PASS"), () -> logs(serverLog));
                System.out.println("P3_02_UNLOADED_ANCHOR_PASS");
                System.out.println("P1_10_MULTIVERSE_WORLD_LINKS_PASS");
            } catch (AssertionError failure) {
                failure.addSuppressed(new AssertionError(logs(clientLog)));
                throw failure;
            } finally {
                stop(client);
            }
        } finally {
            stopServer(server);
        }
    }

    private static void verifySqliteRestart(Path run, Path log, List<String> command) throws Exception {
        Process server = start(run, log, command);
        try {
            await(log, "For help, type \"help\"", Duration.ofMinutes(3), server);
            await(log, SQLITE_READY, Duration.ofSeconds(5), server);
        } finally {
            stopServer(server);
        }
    }

    private static void verifyRestartedFilterReturn(Path run, Path log, List<String> command) throws Exception {
        Process server = start(run, log, command);
        try {
            await(log, "For help, type \"help\"", Duration.ofMinutes(3), server);
            await(log, SQLITE_READY, Duration.ofSeconds(5), server);
            await(log, "VOID_FILTER_RESTART_PASS", Duration.ofSeconds(5), server);
            Path clientArgs = run.resolve("client.args");
            for (int attempt = 1; attempt <= 3; attempt++) {
                String marker = attempt == 1 ? "VOID_FILTER_RETURN_ROOM_READY_PASS" : "VOID_FILTER_RETURN_JOIN_" + attempt + "_PASS";
                Path clientLog = run.resolve("client-warm-" + attempt + ".log");
                Process client = start(Files.createDirectory(run.resolve("client-warm-" + attempt)), clientLog,
                    List.of(java(), "@" + clientArgs));
                try {
                    await(log, marker, Duration.ofSeconds(30), server, client);
                    System.out.println(marker);
                } finally {
                    stop(client);
                }
            }
        } finally {
            stopServer(server);
        }
    }

    private static void stopServer(Process server) throws Exception {
        try {
            if (server.isAlive()) {
                var console = server.outputWriter();
                console.write("stop\n");
                console.flush();
                server.waitFor(25, TimeUnit.SECONDS);
            }
        } finally {
            stop(server);
        }
    }

    private static Path requiredFile(String key) {
        String value = System.getProperty(key);
        assertNotNull(value, "Set -D" + key + " to an absolute file path");
        Path path = Path.of(value).toAbsolutePath().normalize();
        assertTrue(Files.isRegularFile(path), () -> key + " does not point to a file: " + path);
        return path;
    }

    private static String java() {
        String binary = File.separatorChar == '\\' ? "java.exe" : "java";
        return Path.of(System.getProperty("java.home"), "bin", binary).toString();
    }

    private static Process start(Path run, Path log, List<String> command) throws IOException {
        var process = new ProcessBuilder(command).directory(run.toFile()).redirectErrorStream(true)
            .redirectOutput(log.toFile());
        process.environment().remove("PAPER_DEFAULT_CENTRAL_REPOSITORY");
        return process.start();
    }

    private static void stop(Process process) throws InterruptedException {
        if (!process.isAlive()) return;
        process.destroy();
        if (!process.waitFor(5, TimeUnit.SECONDS)) {
            process.destroyForcibly();
            assertTrue(process.waitFor(10, TimeUnit.SECONDS), "Unable to stop the smoke test process");
        }
    }

    private static void await(Path log, String marker, Duration timeout, Process server, Process... clients)
        throws IOException, InterruptedException {
        long deadline = System.nanoTime() + timeout.toNanos();
        do {
            String report = Files.readString(log);
            assertFalse(report.contains(FAILURE), () -> logs(log));
            if (report.contains(marker)) return;
            if (!server.isAlive() || (clients.length > 0 && !clients[0].isAlive())) break;
            Thread.sleep(100);
        } while (System.nanoTime() < deadline);
        fail("Missing " + marker + " in " + log + "\n" + logs(log));
    }

    private static String logs(Path... paths) {
        var combined = new StringBuilder();
        for (Path path : paths) {
            try {
                String content = Files.readString(path);
                combined.append(path).append('\n').append(content.substring(Math.max(0, content.length() - 5000)));
            } catch (IOException failure) {
                combined.append(failure.getMessage());
            }
        }
        return combined.toString();
    }

    private static void warmPaperCache(Path run) throws IOException {
        String cache = System.getProperty("blocknexus.test.paperCache");
        if (cache == null) return;
        for (String folder : List.of("cache", "libraries", "versions")) {
            Path source = Path.of(cache, folder);
            if (!Files.isDirectory(source)) continue;
            try (var paths = Files.walk(source)) {
                for (Path path : paths.toList()) {
                    Path relative = source.relativize(path);
                    if (folder.equals("libraries") &&
                        (relative.startsWith(SQLITE_LIBRARY) || relative.startsWith(MARIADB_LIBRARY))) {
                        continue;
                    }
                    Path target = run.resolve(folder).resolve(relative);
                    if (Files.isDirectory(path)) {
                        Files.createDirectories(target);
                    } else if (Files.isRegularFile(path)) {
                        Files.copy(path, target, StandardCopyOption.REPLACE_EXISTING);
                    }
                }
            }
        }
    }

    private static Path clientArguments(Path run, Path geyser, int port) throws IOException {
        String classpath;
        try (var files = Files.walk(run.resolve("libraries"))) {
            var libraries = files.filter(path -> path.toString().endsWith(".jar"))
                .map(path -> path.toAbsolutePath().toString().replace('\\', '/')).sorted().toList();
            classpath = geyser.toString().replace('\\', '/') + File.pathSeparator + String.join(File.pathSeparator, libraries);
        }
        var args = run.resolve("client.args");
        String source = Path.of("src", "test", "paper", "ProbeClient.java").toAbsolutePath().toString().replace('\\', '/');
        Files.writeString(args, "--class-path\n\"" + classpath + "\"\n\"" + source + "\"\n" + port + "\n");
        return args;
    }

    private static void writeProbeJar(Path path) throws IOException {
        try (var jar = new JarOutputStream(Files.newOutputStream(path))) {
            jar.putNextEntry(new JarEntry("plugin.yml"));
            jar.write("""
                name: BlockNexusSmoke
                version: '1'
                main: com.example.blocknexus.smoke.PaperSmokeProbe
                api-version: '1.21'
                depend: [BlockNexus]
                softdepend: [Multiverse-Core, Multiverse-NetherPortals, Multiverse-Inventories]
                """.getBytes(java.nio.charset.StandardCharsets.UTF_8));
            jar.closeEntry();
            addClass(jar, PaperSmokeProbe.class);
            for (Class<?> nested : PaperSmokeProbe.class.getDeclaredClasses()) {
                addClass(jar, nested);
            }
        }
    }

    private static void addClass(JarOutputStream jar, Class<?> type) throws IOException {
        String resource = type.getName().replace('.', '/') + ".class";
        jar.putNextEntry(new JarEntry(resource));
        try (var bytes = type.getResourceAsStream("/" + resource)) {
            if (bytes == null) throw new IOException("Missing test class " + resource);
            bytes.transferTo(jar);
        }
        jar.closeEntry();
    }
}
