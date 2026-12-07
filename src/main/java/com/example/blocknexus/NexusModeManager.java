package com.example.blocknexus;

import org.bukkit.GameMode;
import org.bukkit.Material;

import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

public class NexusModeManager {
    public record PlacementState(Material material, UUID worldId, GameMode gameMode,
                                 StorageManager.PlacementLedger ledger) {}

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

    void armPlacement(UUID playerId, PlacementState state) {
        placementStateByPlayer.put(playerId, state);
    }

    public void clearPlacementMode(UUID playerId) {
        if (playerId == null) return;
        placementStateByPlayer.remove(playerId);
    }
}
