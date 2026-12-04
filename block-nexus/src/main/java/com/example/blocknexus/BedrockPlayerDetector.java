package com.example.blocknexus;

import org.bukkit.Bukkit;
import org.bukkit.entity.Player;
import org.bukkit.plugin.Plugin;

import java.util.List;
import java.util.UUID;
import java.util.function.Consumer;

final class BedrockPlayerDetector {
    private record Provider(String plugin, String apiClass, String accessor, String predicate) {}

    private static final List<Provider> PROVIDERS = List.of(
        new Provider("Geyser-Spigot", "org.geysermc.geyser.api.GeyserApi", "api", "isBedrockPlayer"),
        new Provider("floodgate", "org.geysermc.floodgate.api.FloodgateApi", "getInstance", "isFloodgatePlayer")
    );

    private BedrockPlayerDetector() {
    }

    static boolean isBedrockPlayer(Player player) {
        UUID playerId = player.getUniqueId();
        for (Provider provider : PROVIDERS) {
            if (query(provider, playerId, null, null, null)) return true;
        }
        return false;
    }

    static boolean sendTextForm(Player player, String title, String text, Runnable onCloseButton) {
        for (Provider provider : PROVIDERS) {
            if (query(provider, player.getUniqueId(), title, text, onCloseButton)) return true;
        }
        return false;
    }

    private static boolean query(Provider provider, UUID playerId, String title, String text, Runnable onCloseButton) {
        Plugin integration = Bukkit.getPluginManager().getPlugin(provider.plugin());
        if (integration == null || !integration.isEnabled()) return false;

        try {
            ClassLoader loader = integration.getClass().getClassLoader();
            Class<?> apiClass = loader.loadClass(provider.apiClass());
            Object api = apiClass.getMethod(provider.accessor()).invoke(null);
            if (api == null || !Boolean.TRUE.equals(apiClass.getMethod(provider.predicate(), UUID.class).invoke(api, playerId))) {
                return false;
            }
            if (text == null) return true;

            Class<?> form = loader.loadClass("org.geysermc.cumulus.form.Form");
            Class<?> simpleForm = loader.loadClass("org.geysermc.cumulus.form.SimpleForm");
            Class<?> builderType = loader.loadClass("org.geysermc.cumulus.form.SimpleForm$Builder");
            Object builder = simpleForm.getMethod("builder").invoke(null);
            builderType.getMethod("title", String.class).invoke(builder, title);
            builderType.getMethod("content", String.class).invoke(builder, text);
            builderType.getMethod("button", String.class).invoke(builder, "Close");
            builderType.getMethod("validResultHandler", Consumer.class)
                .invoke(builder, (Consumer<Object>) response -> onCloseButton.run());
            Object instructions = builderType.getMethod("build").invoke(builder);
            return Boolean.TRUE.equals(apiClass.getMethod("sendForm", UUID.class, form).invoke(api, playerId, instructions));
        } catch (ReflectiveOperationException | LinkageError ignored) {
            // Try the other provider if this API or its Cumulus classes are unavailable.
            return false;
        }
    }
}
