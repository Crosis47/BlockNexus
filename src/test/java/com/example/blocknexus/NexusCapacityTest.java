package com.example.blocknexus;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

class NexusCapacityTest {
    @Test
    void clampsStoredSlotsToValidatedBounds() {
        var capacity = new NexusCapacity(3, 8);
        assertEquals(3, capacity.unlocked(0));
        assertEquals(3, capacity.unlocked(1));
        assertEquals(5, capacity.unlocked(5));
        assertEquals(8, capacity.unlocked(99));
        assertEquals(1, new NexusCapacity(20, 0).unlocked(200));
        assertEquals(45, new NexusCapacity(-1, 200).unlocked(200));
    }

    @Test
    void upgradeStartsAtEffectiveCapacityAndCapsWithoutOverflow() {
        var capacity = new NexusCapacity(3, 8);
        assertEquals(4, capacity.upgraded(1, 1));
        assertEquals(6, capacity.upgraded(5, 1));
        assertEquals(8, capacity.upgraded(8, 1));
        assertEquals(8, capacity.upgraded(1, Integer.MAX_VALUE));
        assertEquals(45, new NexusCapacity(1, 54).upgraded(45, 1));
    }
}
