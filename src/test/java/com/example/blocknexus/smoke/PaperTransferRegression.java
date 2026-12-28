package com.example.blocknexus.smoke;

import com.example.blocknexus.TransferRecovery;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.api.io.TempDir;

import java.net.InetAddress;
import java.net.ServerSocket;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.DriverManager;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.jar.JarEntry;
import java.util.jar.JarOutputStream;

import static com.example.blocknexus.smoke.PaperSmokeIT.*;
import static org.junit.jupiter.api.Assertions.*;

class PaperTransferRegression {
    @TempDir Path run;

    @Test void nativeCraftAndCollision() throws Exception {
        var command = setup();
        var log = launch(command, "craft", "TRANSFER_CONFIRMED ground=0 ledger=3 delivered=1", false);
        assertTrue(log.contains("Unconfirmed Nexus inventory effect"));
        assertEquals(0, number("SELECT COUNT(*) FROM nexus_storage WHERE material='COBBLESTONE'"));
        assertEquals(0, number("SELECT COUNT(*) FROM nexus_transfer_cursors"));
        assertEquals(0, number("SELECT count(*) FROM nexus_upgrades"));
        var data = run.resolve("plugins/BlockNexus");
        var directory = data.resolve("transfer-outbox");
        try (var files = Files.list(directory)) {
            var intents = files.filter(f -> f.toString().endsWith(".intent")).sorted().toList();
            assertEquals(2, intents.size());
            var name = intents.getFirst().getFileName().toString();
            assertTrue(Files.exists(directory.resolve(intents.getLast().getFileName().toString().replace(".intent", ".ready"))));
            TransferRecovery.main(new String[]{data.toString(), name, "1"});
        }
        Files.delete(run.resolve("plugins/Probe.jar"));
        for (int boot = 1; boot <= 2; boot++) {
            launch(command, "recovery-" + boot, null, false);
            try (var files = Files.list(directory)) {
                assertFalse(files.anyMatch(p -> p.toString().endsWith(".intent") || p.toString().endsWith(".ready")));
            }
            assertEquals(3, number("SELECT SUM(amount) FROM nexus_storage"));
            assertEquals(3, number("SELECT SUM(amount) FROM nexus_lifetime_player_totals"));
            assertEquals(2, number("SELECT last_sequence FROM nexus_transfer_cursors"));
            assertEquals(2, number("SELECT COALESCE(SUM(slots),0) FROM nexus_upgrades"));
        }
    }

    @Test void concurrentInventoryTransfersSurviveRestart() throws Exception {
        concurrentTransfers(false);
    }

    @Test void concurrentBulkTransfersSurviveRestart() throws Exception {
        concurrentTransfers(true);
    }

    @Test void sustainedMenuOverloadPreservesCustody() throws Exception {
        overload(0);
    }

    @Test void timeLimitedMenuOverloadPreservesCustody() throws Exception {
        overload(18);
    }

    private void overload(int budget) throws Exception {
        var command = setup();
        Files.createFile(run.resolve("burst"));
        if (budget > 0) Files.createFile(run.resolve("timer-check"));
        Files.writeString(run.resolve("concurrent"), "100");
        Files.writeString(run.resolve("bukkit.yml"), "settings:\n  connection-throttle: -1\n");
        Files.writeString(run.resolve("plugins/BlockNexus/config.yml"), "nexus:\n  menu-transfers-per-tick: 2\n"
            + "  menu-transfer-budget-ms: " + budget + "\n",
            java.nio.file.StandardOpenOption.APPEND);
        var before = launch(command, "before", "GROUP_COMMITTED", true);
        if (budget > 0) assertTrue(before.contains("MENU_TIMER_PASS"));
        System.out.println(before.lines().filter(s -> s.contains("TRANSFER_BURST clicks=800 ")).findFirst().orElseThrow());
        for (int boot = 0; boot < 2; boot++) {
            int deposits = 0;
            for (int i = 0; i < 4; i++) {
                String name = "NexusProbe" + i;
                String prefix = "BURST_DEPOSITS " + name + "=";
                String line = before.lines().filter(s -> s.contains(prefix)).findFirst().orElseThrow();
                int count = Integer.parseInt(line.substring(line.indexOf(prefix) + prefix.length()).strip());
                assertTrue(count > 0, "starved " + name);
                deposits += count;
                var id = java.util.UUID.nameUUIDFromBytes(("OfflinePlayer:" + name)
                    .getBytes(java.nio.charset.StandardCharsets.UTF_8));
                assertEquals(3 * count, number("SELECT amount FROM nexus_lifetime_player_totals WHERE uuid='" + id + "'"));
            }
            assertEquals(deposits * 2, number("SELECT last_sequence FROM nexus_transfer_cursors"));
            assertEquals(0, number("SELECT SUM(ABS(amount)) FROM nexus_storage"));
            if (boot == 0) launch(command, "after", "GROUP_RELOADED", false);
        }
    }

    @Test void pacedInventoryTransfersSurviveRestart() throws Exception {
        concurrentTransfers(false, true);
    }

    private void concurrentTransfers(boolean bulk) throws Exception {
        concurrentTransfers(bulk, false);
    }

    private void concurrentTransfers(boolean bulk, boolean paced) throws Exception {
        var command = setup();
        if (paced) {
            Files.createFile(run.resolve("paced"));
            Files.writeString(run.resolve("plugins/BlockNexus/config.yml"), "nexus:\n  menu-transfers-per-tick: 2\n",
                java.nio.file.StandardOpenOption.APPEND);
        }
        if (bulk) Files.createFile(run.resolve("bulk"));
        int rounds = Integer.getInteger("blocknexus.test.rounds", 100);
        assertTrue(rounds >= 100 && rounds <= 500, "Expected 100 to 500 rounds");
        Files.writeString(run.resolve("concurrent"), Integer.toString(rounds));
        Files.writeString(run.resolve("bukkit.yml"), "settings:\n  connection-throttle: -1\n");
        var before = launch(command, "before", "GROUP_COMMITTED", true);
        before.lines().filter(line -> line.contains("TRANSFER_CLICK ")).forEach(System.out::println);
        if (paced) {
            assertTrue(before.contains("PACED_STALE_PASS"));
            System.out.println(before.lines().filter(line -> line.contains("TRANSFER_PACED samples=" + 4 * rounds
                + " movements=" + 8 * rounds + " ")).findFirst().orElseThrow());
        } else {
            System.out.println(before.lines().filter(line -> line.contains("TRANSFER_CYCLES pairs=" + 4 * rounds + " ")).findFirst().orElseThrow());
            System.out.println(before.lines().filter(line -> line.contains("TRANSFER_TICKS samples=" + rounds + " ")).findFirst().orElseThrow());
        }
        for (int boot = 0; boot < 2; boot++) {
            assertEquals(8 * rounds, number("SELECT last_sequence FROM nexus_transfer_cursors"));
            assertEquals(0, number("SELECT SUM(ABS(amount)) FROM nexus_storage"));
            assertEquals(4, number("SELECT COUNT(*) FROM nexus_lifetime_player_totals"));
            for (int i = 0; i < 4; i++) {
                var id = java.util.UUID.nameUUIDFromBytes(("OfflinePlayer:NexusProbe" + i)
                    .getBytes(java.nio.charset.StandardCharsets.UTF_8));
                assertEquals(3 * rounds, number("SELECT amount FROM nexus_lifetime_player_totals WHERE uuid='" + id + "'"));
            }
            if (boot == 0) launch(command, "after", "GROUP_RELOADED", false);
        }
    }

    @Test void sustainedInventoryTransfersSurviveRestart() throws Exception {
        var command = setup();
        Files.createFile(run.resolve("deposit"));
        Files.createFile(run.resolve("sustained"));
        var before = launch(command, "before", "PLAYER_COMMITTED inventory=3 ledger=0", true);
        System.out.println(before.lines().filter(line -> line.contains("TRANSFER_CYCLES pairs=100")).findFirst().orElseThrow());
        for (int boot = 0; boot < 2; boot++) {
            assertEquals(200, number("SELECT last_sequence FROM nexus_transfer_cursors"));
            assertEquals(300, number("SELECT SUM(amount) FROM nexus_lifetime_player_totals"));
            assertEquals(0, number("SELECT SUM(amount) FROM nexus_storage"));
            if (boot == 0) launch(command, "after", "PLAYER_RELOADED inventory=3 ledger=0", false);
        }
    }

    @Test void sustainedWorldPickupsSurviveRestart() throws Exception {
        var command = setup();
        Files.createFile(run.resolve("world-run"));
        int interval = Integer.getInteger("blocknexus.test.worldInterval", 20);
        Files.writeString(run.resolve("plugins/BlockNexus/config.yml"), "nexus:\n  world-save-interval-ticks: "
            + interval + "\n", java.nio.file.StandardOpenOption.APPEND);
        var report = launch(command, "before", "WORLD_BATCH ticks=", true);
        System.out.println(report.lines().filter(s -> s.contains("WORLD_BATCH ticks=")).findFirst().orElseThrow());
        for (int boot = 0; boot < 2; boot++) {
            assertEquals(100, number("SELECT last_sequence FROM nexus_transfer_cursors"));
            assertEquals(300, number("SELECT SUM(amount) FROM nexus_storage"));
            assertEquals(300, number("SELECT SUM(amount) FROM nexus_lifetime_player_totals"));
            if (boot == 0) launch(command, "after", "WORLD_RELOADED ground=0 inventory=0 ledger=300", false);
        }
    }

    @Test void creditedGroundMustNotReappear() throws Exception {
        checkPickup(false);
    }

    @Test void previouslySavedItemFromAnotherChunkMustNotReappear() throws Exception {
        checkPickup(true);
    }

    private void checkPickup(boolean moved) throws Exception {
        var command = setup();
        if (moved) Files.createFile(run.resolve("move-ground"));
        Files.createFile(run.resolve("pickup-skew"));
        launch(command, "before", "TRANSFER_CONFIRMED ground=0 ledger=3 delivered=0", true);
        assertEquals(3, number("SELECT SUM(amount) FROM nexus_storage"));
        var report = launch(command, "after", "RELOADED ground=", false);
        var state = report.lines().filter(line -> line.contains("RELOADED ground=")).findFirst().orElseThrow();
        assertTrue(state.endsWith("RELOADED ground=0 ledger=3"), state);
    }

    @ParameterizedTest
    @CsvSource({"deposit,0,3", "withdrawal,3,0", "upgrade,0,2"})
    void stalePlayerSave(String operation, int inventory, int ledger) throws Exception {
        var command = setup();
        Files.createFile(run.resolve(operation));
        String expected = "inventory=" + inventory + " ledger=" + ledger;
        var before = launch(command, "before", "PLAYER_COMMITTED ", true);
        assertTrue(before.contains("PLAYER_COMMITTED " + expected));
        assertEquals(ledger, number(operation.equals("upgrade") ? "SELECT SUM(slots) FROM nexus_upgrades"
            : "SELECT SUM(amount) FROM nexus_storage"));
        String report = launch(command, "after", "PLAYER_RELOADED ", false);
        String actual = report.lines().filter(s -> s.contains("PLAYER_RELOADED ")).findFirst().orElseThrow();
        assertEquals(expected, actual.split("PLAYER_RELOADED ")[1], operation);
    }

    @ParameterizedTest
    @CsvSource({"place,2", "drop,2", "saved-first,3"})
    void chunkSave(String operation, int preReplay) throws Exception {
        var command = setup();
        Files.createFile(run.resolve(operation));
        launch(command, "before", "CHUNK_BEFORE physical=1 ledger=2", true);
        assertEquals(preReplay, number("SELECT SUM(amount) FROM nexus_storage"));
        var report = launch(command, "after", "CHUNK_RELOADED ", false);
        assertEquals(2, number("SELECT SUM(amount) FROM nexus_storage"));
        assertEquals(1, number("SELECT last_sequence FROM nexus_transfer_cursors"));
        var state = report.lines().filter(s -> s.contains("CHUNK_RELOADED ")).findFirst().orElseThrow();
        assertTrue(state.endsWith("physical=1 ledger=2"), operation + " " + state);
    }

    @ParameterizedTest
    @CsvSource({"sample-insert,0", "sample-return,1"})
    void sampleSave(String operation, int inventory) throws Exception {
        var command = setup();
        Files.createFile(run.resolve(operation));
        launch(command, "before", "FILTER_BEFORE inventory=" + inventory, true);
        assertEquals(1, number("SELECT COUNT(*) FROM nexus_trash_filter_edits"));
        assertEquals(1 - inventory, number("SELECT COUNT(*) FROM nexus_trash_filter WHERE material='FLINT'"));
        try (var files = Files.list(run.resolve("plugins/BlockNexus/transfer-outbox"))) {
            assertFalse(files.anyMatch(p -> p.toString().endsWith(".filter")));
        }
        var report = launch(command, "after", "FILTER_RELOADED ", false);
        var state = report.lines().filter(s -> s.contains("FILTER_RELOADED ")).findFirst().orElseThrow();
        assertTrue(state.endsWith("inventory=" + inventory), operation + " " + state);
    }

    @Test void interruptedCursorRemainderIsRetainedForReview() throws Exception {
        var command = setup();
        Files.createFile(run.resolve("sample-extra"));
        launch(command, "before", "FILTER_BEFORE inventory=0", true);
        assertEquals(1, number("SELECT COUNT(*) FROM nexus_trash_filter WHERE material='FLINT'"));
        launch(command, "after", "FILTER_RELOADED inventory=0", false);
        try (var files = Files.list(run.resolve("plugins/BlockNexus/transfer-outbox"))) {
            var evidence = files.filter(file -> file.toString().endsWith(".review")).toList();
            assertEquals(1, evidence.size());
            String snapshot = Files.readString(evidence.getFirst());
            assertTrue(snapshot.contains("cursor:") && snapshot.toLowerCase(java.util.Locale.ROOT).contains("flint"), snapshot);
        }
    }

    @Test void unloadAndDisableDuringSettlement() throws Exception {
        var command = setup();
        Files.createFile(run.resolve("lifecycle"));
        var report = launch(command, "lifecycle", "writer did not drain", false);
        assertTrue(report.contains("QUIT_UNLOAD_DISABLE"));
        assertEquals(0, number("SELECT COUNT(*) FROM nexus_transfer_cursors"));
        var directory = run.resolve("plugins/BlockNexus/transfer-outbox");
        try (var files = Files.list(directory)) {
            assertEquals(1, files.filter(f -> f.toString().endsWith(".ready")).count());
        }
        Files.delete(run.resolve("plugins/Probe.jar"));
        launch(command, "resume", null, false);
        assertEquals(3, number("SELECT amount FROM nexus_storage WHERE material='COBBLESTONE' AND world_group='default'"));
        assertEquals(3, number("SELECT SUM(amount) FROM nexus_lifetime_player_totals"));
        assertEquals(1, number("SELECT last_sequence FROM nexus_transfer_cursors"));
        try (var files = Files.list(directory)) {
            assertFalse(files.anyMatch(p -> p.toString().endsWith(".ready") || p.toString().endsWith(".intent")));
        }
    }

    private long number(String query) throws Exception {
        try (var c = DriverManager.getConnection("jdbc:sqlite:" + run.resolve("plugins/BlockNexus/storage.db"));
             var s = c.createStatement(); var rows = s.executeQuery(query)) {
            assertTrue(rows.next());
            return rows.getLong(1);
        }
    }

    private int port;
    private final boolean spigot = System.getProperty("blocknexus.test.spigotJar") != null;

    private List<String> setup() throws Exception {
        assertTrue(Boolean.getBoolean("blocknexus.test.acceptEula"));
        try (var socket = new ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))) {
            port = socket.getLocalPort();
        }
        if (!spigot) warmPaperCache(run);
        Files.createFile(run.resolve(".transfer-regression-fixture"));
        var data = Files.createDirectories(run.resolve("plugins/BlockNexus"));
        Files.copy(requiredFile("blocknexus.test.pluginJar"), data.resolveSibling("BlockNexus.jar"));
        Files.writeString(data.resolve("config.yml"), "tracking:\n  player-select:\n    enabled: true\nstorage:\n  type: sqlite\n");
        Files.writeString(data.resolve("world-groups.yml"), "default-world-group: default\nworld-groups:\n  default: {}\n");
        Files.writeString(data.resolve("resource-packs.yml"), "java:\n  enabled: false\n");
        Files.writeString(run.resolve("eula.txt"), "eula=true\n");
        Files.writeString(run.resolve("server.properties"), """
            server-ip=127.0.0.1
            server-port=%d
            online-mode=false
            white-list=false
            difficulty=peaceful
            level-type=minecraft:flat
            generator-settings={"layers":[{"block":"minecraft:bedrock","height":1}],"biome":"minecraft:plains","structure_overrides":[]}
            view-distance=3
            simulation-distance=3
            spawn-protection=0
            """.formatted(port));
        try (var jar = new JarOutputStream(Files.newOutputStream(data.resolveSibling("Probe.jar")))) {
            jar.putNextEntry(new JarEntry("plugin.yml"));
            jar.write("""
                name: TransferProbe
                version: '1'
                main: com.example.blocknexus.smoke.TransferProbe
                api-version: '1.21'
                depend: [BlockNexus]
                """.getBytes(java.nio.charset.StandardCharsets.UTF_8));
            jar.closeEntry();
            addClass(jar, TransferProbe.class);
        }
        return List.of(spigot ? requiredFile("blocknexus.test.spigotJava").toString() : java(),
            "-Xms384M", "-Xmx1G", "-Dterminal.jline=false", "-Dterminal.ansi=false",
            "-Dblocknexus.test.spigot=" + spigot,
            "-Dorg.bukkit.plugin.java.LibraryLoader.centralURL=https://repo.maven.apache.org/maven2",
            "-jar", requiredFile(spigot ? "blocknexus.test.spigotJar" : "blocknexus.test.paperJar").toString(), "nogui");
    }

    private String launch(List<String> command, String phase, String marker, boolean kill) throws Exception {
        var log = run.resolve(phase + ".log");
        var server = start(run, log, command);
        var clients = new java.util.ArrayList<Process>();
        try {
            await(log, "For help, type \"help\"", Duration.ofMinutes(3), server);
            assertTrue(Files.readString(log).contains("Using SQLite for Nexus storage."));
            if (marker != null) {
                var clientCommand = spigot
                    ? List.of("node", Path.of("src/test/paper/SpigotProbeClient.cjs").toRealPath().toString(), Integer.toString(port))
                    : List.of(java(), "@" + clientArguments(run, requiredFile("blocknexus.test.geyserJar"), port));
                int count = Files.exists(run.resolve("concurrent")) ? 4 : 1;
                for (int i = 0; i < count; i++) {
                    var args = new java.util.ArrayList<>(clientCommand);
                    if (count > 1) args.add("NexusProbe" + i);
                    clients.add(start(Files.createDirectory(run.resolve("client-" + phase + i)),
                        run.resolve(phase + "-client" + i + ".log"), args));
                }
                if (phase.equals("lifecycle")) await(log, marker, Duration.ofSeconds(45), server);
                else await(log, marker, Duration.ofSeconds(count == 1 ? 45 : 120), server, clients.toArray(Process[]::new));
                if (kill) {
                    server.destroyForcibly();
                    assertTrue(server.waitFor(20, TimeUnit.SECONDS));
                }
            }
        } finally {
            try {
                for (var client : clients) stop(client);
            } finally {
                stopServer(server);
            }
        }
        var report = Files.readString(log);
        report.lines().filter(s -> s.contains("TRANSFER_CONFIRMED") || s.contains("Unconfirmed Nexus")
            || s.contains("GROUP_COMMITTED")
            || s.contains("RELOADED") || s.contains("PLAYER_COMMITTED") || s.contains("_BEFORE") || s.contains("This server is running"))
            .forEach(System.out::println);
        return report;
    }
}
