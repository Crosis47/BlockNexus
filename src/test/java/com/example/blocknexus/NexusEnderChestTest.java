package com.example.blocknexus;

import org.junit.jupiter.api.Test;

import java.util.concurrent.atomic.AtomicInteger;
import java.util.logging.Level;
import java.util.logging.Logger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isA;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;

class NexusEnderChestTest {
    @Test
    void disabledVibrationsNeverProbeOrLogAndCanBeEnabledLater() {
        var logger = mock(Logger.class);
        var probes = new AtomicInteger();
        var shortcut = new NexusEnderChest(logger, null, () -> {
            probes.incrementAndGet();
            return (player, event, at) -> {};
        });

        assertTrue(shortcut.vibrationAvailable(false));
        assertEquals(0, probes.get());
        verifyNoInteractions(logger);
        assertTrue(shortcut.vibrationAvailable(true));
        assertTrue(shortcut.vibrationAvailable(false));
        assertTrue(shortcut.vibrationAvailable(true));
        assertEquals(1, probes.get());
    }

    @Test
    void unsupportedConfiguredVibrationsLogOnceAndDisabledSettingRemainsUsable() {
        var logger = mock(Logger.class);
        var probes = new AtomicInteger();
        var shortcut = new NexusEnderChest(logger, null, () -> {
            probes.incrementAndGet();
            throw new NoSuchMethodException("unsupported");
        });

        assertFalse(shortcut.vibrationAvailable(true));
        assertFalse(shortcut.vibrationAvailable(true));
        assertTrue(shortcut.vibrationAvailable(false));
        assertEquals(1, probes.get());
        verify(logger).log(eq(Level.WARNING), eq("This server does not support Nexus Ender Chest vibrations."),
            isA(NoSuchMethodException.class));
    }
}
