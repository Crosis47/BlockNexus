package com.example.blocknexus;

import org.bukkit.SoundCategory;
import org.bukkit.entity.Player;

final class NexusSounds {
    private static final String SOUL_ESCAPE = "minecraft:particle.soul_escape";
    private static final String ENDER_EYE_DEATH = "minecraft:entity.ender_eye.death";
    private static final String BUNDLE_INSERT = "minecraft:item.bundle.insert";
    private static final String BUNDLE_REMOVE = "minecraft:item.bundle.remove_one";
    private static final String ITEM_PICKUP = "minecraft:entity.item.pickup";
    private static final String NEXUS_BIND = "minecraft:block.enchantment_table.use";
    private static final String NEXUS_RELEASE = "minecraft:block.respawn_anchor.deplete";
    private static final String VAULT_KEY_INSERT = "minecraft:block.vault.insert_item";
    private static final String ENDER_CHEST_OPEN = "minecraft:block.ender_chest.open";
    private static final float VOLUME = 10.0f;
    private static final float BUNDLE_VOLUME = 2.0f;
    private static final float NEXUS_SLOT_VOLUME = 1.5f;
    private static final float[] BUNDLE_PITCH_LAYERS = {0.92f, 1.0f, 1.08f};
    private static final float[] SOUL_PITCH_LAYERS = {0.85f, 0.95f, 1.0f, 1.08f, 1.18f};

    private NexusSounds() {
    }

    static boolean isEnabled(Player player, StorageManager storage) {
        return player != null && storage != null && storage.isSoundEffectsEnabled(player.getUniqueId());
    }

    static void playBookOpen(Player player) {
        playBundleInsert(player);
    }

    static void playNexusOpen(Player player) {
        playBundleInsert(player);
    }

    static void playGuiClose(Player player) {
        playBundleRemove(player);
    }

    static void playPlacementSelect(Player player) {
        playSoulEscape(player);
    }

    static void playPlacementExit(Player player) {
        playSoulEscape(player);
    }

    static void playNexusOffer(Player player) {
        playSoulEscape(player);
    }

    static void playNexusPickup(Player player) {
        play(player, ITEM_PICKUP, 0.2f, 1.8f);
    }

    static void playNexusBind(Player player) {
        play(player, NEXUS_BIND, NEXUS_SLOT_VOLUME, 1.0f);
    }

    static void playNexusRelease(Player player) {
        play(player, NEXUS_RELEASE, NEXUS_SLOT_VOLUME, 1.0f);
    }

    static void playUpgrade(Player player) {
        play(player, ENDER_EYE_DEATH);
    }

    static void playEnderChestUnlock(Player player) {
        NexusPlugin plugin = NexusPlugin.getInstance();
        if (plugin == null || !play(player, VAULT_KEY_INSERT, 0.76f, 1.0f)) return;

        playLater(plugin, player, ENDER_CHEST_OPEN, 0.39f, 0.92f, 8L);
        playLater(plugin, player, SOUL_ESCAPE, 0.91f, 1.08f, 12L);
        playLater(plugin, player, SOUL_ESCAPE, 0.47f, 1.08f, 23L);
    }

    private static void playLater(NexusPlugin plugin, Player player, String soundKey, float volume, float pitch, long delay) {
        // Play through the same preference check when the layer is due.
        plugin.getServer().getScheduler().runTaskLater(plugin, () -> play(player, soundKey, volume, pitch), delay);
    }

    private static void playSoulEscape(Player player) {
        if (player == null) return;
        for (float pitch : SOUL_PITCH_LAYERS) {
            play(player, SOUL_ESCAPE, pitch);
        }
    }

    private static void playBundleInsert(Player player) {
        playBundleLayers(player, BUNDLE_INSERT);
    }

    private static void playBundleRemove(Player player) {
        playBundleLayers(player, BUNDLE_REMOVE);
    }

    private static void playBundleLayers(Player player, String soundKey) {
        if (player == null) return;
        for (float pitch : BUNDLE_PITCH_LAYERS) {
            play(player, soundKey, BUNDLE_VOLUME, pitch);
        }
    }

    private static void play(Player player, String soundKey) {
        play(player, soundKey, VOLUME, 1.0f);
    }

    private static void play(Player player, String soundKey, float pitch) {
        play(player, soundKey, VOLUME, pitch);
    }

    private static boolean play(Player player, String soundKey, float volume, float pitch) {
        NexusPlugin plugin = NexusPlugin.getInstance();
        if (plugin == null || !isEnabled(player, plugin.getStorageManager()) || !player.isOnline()) return false;
        try {
            player.playSound(player.getLocation(), soundKey, SoundCategory.PLAYERS, volume, pitch);
            return true;
        } catch (Throwable ignored) {
            return false;
        }
    }
}
