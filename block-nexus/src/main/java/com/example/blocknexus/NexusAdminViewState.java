package com.example.blocknexus;

import org.bukkit.entity.Player;
import org.bukkit.metadata.FixedMetadataValue;
import org.bukkit.metadata.MetadataValue;

import java.util.List;
import java.util.UUID;

public record NexusAdminViewState(UUID targetUuid, int page) {
    private static final String KEY = "blocknexus_admin_view";

    public MetadataValue toMetadataValue(NexusPlugin plugin) {
        return new FixedMetadataValue(plugin, this);
    }

    public static NexusAdminViewState from(Player player, NexusPlugin plugin) {
        if (player == null || plugin == null) return null;
        List<MetadataValue> values = player.getMetadata(KEY);
        if (values == null || values.isEmpty()) return null;
        for (MetadataValue v : values) {
            if (v == null) continue;
            if (v.getOwningPlugin() != plugin) continue;
            Object o = v.value();
            if (o instanceof NexusAdminViewState) return (NexusAdminViewState) o;
        }
        return null;
    }
}
