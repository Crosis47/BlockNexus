package com.example.blocknexus;

import org.bukkit.configuration.InvalidConfigurationException;
import org.bukkit.configuration.file.YamlConfiguration;
import org.junit.jupiter.api.Test;

import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class NexusConfigurationTest {
    @Test
    void migratesBothLegacyModesBeforeMergingDefaults() throws Exception {
        for (boolean enabled : List.of(false, true)) {
            for (String mode : List.of("", "    mode: \" \"\n")) {
                var config = yaml("tracking:\n" + mode + "    player-select:\n        enabled: " + enabled + "\n");
                assertTrue(NexusTrackingManager.migrateTrackingMode(config));
                NexusPlugin.mergeMissingConfigSection(config, defaults());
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
        NexusPlugin.mergeMissingConfigSection(config, defaults());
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
        assertThrows(IllegalArgumentException.class, () -> NexusPlugin.mergeMissingConfigSection(invalidCount, defaults()));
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
