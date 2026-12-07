package com.example.blocknexus;

import org.bukkit.configuration.InvalidConfigurationException;
import org.bukkit.configuration.file.YamlConfiguration;
import org.junit.jupiter.api.Test;

import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.sql.SQLException;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

class NexusConfigurationTest {
    @Test
    void migratesBothLegacyModesBeforeMergingDefaults() throws Exception {
        for (boolean enabled : List.of(false, true)) {
            for (String mode : List.of("", "    mode: \" \"\n")) {
                var config = yaml("tracking:\n" + mode + "    player-select:\n        enabled: " + enabled + "\n");
                assertTrue(NexusTrackingManager.migrateTrackingMode(config));
                NexusConfiguration.mergeMissingConfigSection(config, defaults());
                assertEquals(enabled ? "player" : "server", config.get("tracking.mode"));
                assertEquals(enabled ? NexusTrackingManager.TrackingMode.PLAYER : NexusTrackingManager.TrackingMode.SERVER,
                    NexusTrackingManager.parseTrackingMode(config));
                assertFalse(NexusTrackingManager.migrateTrackingMode(config));
            }
        }
    }

    @Test
    void defaultsRetainAnExplicitEmptyListAndExplicitTrackingMode() throws Exception {
        var config = yaml("""
            tracking:
              mode: player
              player-select:
                enabled: false
              server-bins:
                materials: []
            """);
        assertFalse(NexusTrackingManager.migrateTrackingMode(config));
        NexusConfiguration.mergeMissingConfigSection(config, defaults());
        assertEquals(List.of(), config.getList("tracking.server-bins.materials"));
        assertEquals(NexusTrackingManager.TrackingMode.PLAYER, NexusTrackingManager.parseTrackingMode(config));
    }

    @Test
    void rejectsMistypedSettingsAndUnknownTrackingModes() throws Exception {
        var config = yaml("tracking:\n  player-select:\n    enabled: 'false'\n");
        assertThrows(IllegalArgumentException.class, () -> NexusTrackingManager.migrateTrackingMode(config));
        var unknownMode = yaml("tracking:\n  mode: unknown\n");
        assertThrows(IllegalArgumentException.class, () -> NexusTrackingManager.parseTrackingMode(unknownMode));
        var invalidCount = yaml("nexus:\n  bins:\n    max: '18'\n");
        assertThrows(IllegalArgumentException.class, () -> NexusConfiguration.mergeMissingConfigSection(invalidCount, defaults()));
    }

    @Test
    void detectsBothRemotePasswordsEvenWhenSqliteIsActive() throws Exception {
        var config = defaults();
        assertEquals("sqlite", config.getString("storage.type"));
        assertFalse(StorageDatabase.hasConfiguredPassword(config));
        for (String backend : List.of("mysql", "mariadb")) {
            String path = "storage." + backend + ".password";
            config.set(path, UUID.randomUUID().toString());
            assertTrue(StorageDatabase.hasConfiguredPassword(config));
            config.set(path, "");
            assertFalse(StorageDatabase.hasConfiguredPassword(config));
        }
        config.set("storage.mysql.password", " ");
        assertTrue(StorageDatabase.hasConfiguredPassword(config));
    }

    @Test
    void configYamlFailureReportsLocationWithoutSourceText() throws Exception {
        String marker = UUID.randomUUID().toString();
        String broken = "storage:\n  mysql:\n    password: \"" + marker + "\\q\"\n";
        var failure = assertThrows(InvalidConfigurationException.class,
            () -> NexusConfiguration.loadSettingsYaml(broken, defaults()));
        assertTrue(failure.getMessage().startsWith("config.yml: invalid YAML at line 3, column "));
        assertFalse(failure.getMessage().contains(marker));
        assertNull(failure.getCause());
    }

    @Test
    void databaseFailuresKeepSqlCodesWithoutDriverText() {
        String marker = UUID.randomUUID().toString();
        var raw = new SQLException(marker, "28000", 1045, new IllegalStateException(marker));
        var safe = StorageDatabase.remoteConnectionFailure("MySQL", raw);
        assertEquals("28000", safe.getSQLState());
        assertEquals(1045, safe.getErrorCode());
        assertNull(safe.getCause());
        assertNull(safe.getNextException());
        String connectionDetail = StorageDatabase.startupFailureDetail(new IllegalStateException(marker, safe));
        assertTrue(connectionDetail.startsWith("Could not connect to MySQL (SQLSTATE 28000, code 1045)"));
        assertFalse(connectionDetail.contains(marker));
        String driverDetail = StorageDatabase.startupFailureDetail(new IllegalStateException(marker, raw));
        assertTrue(driverDetail.startsWith("Database operation failed (SQLSTATE 28000, code 1045)"));
        assertFalse(driverDetail.contains(marker));
        assertFalse(StorageDatabase.startupFailureDetail(new SQLException(marker)).contains(marker));
    }

    @Test
    void unexpectedConfigurationFaultReportsItsOriginWithoutRawMessages() {
        String marker = UUID.randomUUID().toString();
        var failure = new IllegalStateException(marker, new IllegalArgumentException(marker));
        failure.addSuppressed(new IllegalArgumentException(marker));
        String detail = NexusConfiguration.failureDetail(failure);
        assertTrue(detail.startsWith("IllegalStateException at "));
        assertTrue(detail.contains("unexpectedConfigurationFaultReportsItsOriginWithoutRawMessages"));
        assertFalse(detail.contains(marker));
    }

    private static YamlConfiguration defaults() throws Exception {
        var defaults = new YamlConfiguration();
        try (var resource = NexusConfigurationTest.class.getResourceAsStream("/config.yml")) {
            assertNotNull(resource);
            defaults.load(new InputStreamReader(resource, StandardCharsets.UTF_8));
        }
        return defaults;
    }

    private static YamlConfiguration yaml(String text) throws InvalidConfigurationException {
        var yaml = new YamlConfiguration();
        yaml.loadFromString(text);
        return yaml;
    }
}
