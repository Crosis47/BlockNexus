package com.example.blocknexus;

import org.bukkit.configuration.ConfigurationSection;

record NexusCapacity(int base, int max) {
    static final int TAG_LIMIT = 54;

    NexusCapacity {
        max = Math.clamp(max, 1, NexusTrackingManager.PERSONAL_NODE_LIMIT);
        base = Math.clamp(base, 1, max);
    }

    static NexusCapacity from(ConfigurationSection settings) {
        return new NexusCapacity(settings.getInt("nexus.bins.base", 1), settings.getInt("nexus.bins.max", 9));
    }

    int unlocked(int stored) {
        return Math.clamp(stored, base, max);
    }

    int upgraded(int stored, int added) {
        return (int) Math.min(max, (long) unlocked(stored) + added);
    }

}
