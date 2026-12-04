package com.example.blocknexus;

import org.bukkit.Material;

import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

public class NexusModeManager {
    public record PlacementState(Material material) {}

    private final Map<UUID, PlacementState> placementStateByPlayer = new ConcurrentHashMap<>();

    public Material getPlacementMaterial(UUID playerId) {
        PlacementState state = getPlacementState(playerId);
        return state == null ? null : state.material();
    }

    public PlacementState getPlacementState(UUID playerId) {
        if (playerId == null) return null;
        return placementStateByPlayer.get(playerId);
    }

    public boolean isPlacementModeEnabled(UUID playerId) {
        return playerId != null && placementStateByPlayer.containsKey(playerId);
    }

    public void setPlacementMaterial(UUID playerId, Material material) {
        if (playerId == null || material == null) return;
        placementStateByPlayer.put(playerId, new PlacementState(material));
    }

    public void clearPlacementMode(UUID playerId) {
        if (playerId == null) return;
        placementStateByPlayer.remove(playerId);
    }
}
