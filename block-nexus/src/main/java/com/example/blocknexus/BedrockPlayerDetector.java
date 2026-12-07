package com.example.blocknexus;

import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.Listener;
import org.bukkit.event.server.PluginDisableEvent;
import org.bukkit.event.server.PluginEnableEvent;
import org.bukkit.plugin.Plugin;

import java.lang.reflect.Method;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.function.Consumer;

final class BedrockPlayerDetector implements Listener {
    private record Provider(String plugin, String apiClass, String accessor, String predicate) {}

    private static final List<Provider> PROVIDERS = List.of(
        new Provider("Geyser-Spigot", "org.geysermc.geyser.api.GeyserApi", "api", "isBedrockPlayer"),
        new Provider("floodgate", "org.geysermc.floodgate.api.FloodgateApi", "getInstance", "isFloodgatePlayer")
    );
    private static volatile List<ResolvedProvider> active = List.of();

    private final Map<Provider, ResolvedProvider> resolved = new HashMap<>();

    static void install(NexusPlugin plugin) {
        clear();
        var detector = new BedrockPlayerDetector();
        var manager = plugin.getServer().getPluginManager();
        for (Provider provider : PROVIDERS) {
            Plugin integration = manager.getPlugin(provider.plugin());
            if (integration != null && integration.isEnabled()) detector.resolve(provider, integration);
        }
        detector.publish();
        manager.registerEvents(detector, plugin);
    }

    static void clear() {
        active = List.of();
    }

    static boolean isIntegration(Plugin plugin) {
        return PROVIDERS.stream().anyMatch(provider -> provider.plugin().equalsIgnoreCase(plugin.getName()));
    }

    @EventHandler
    public void enableIntegration(PluginEnableEvent event) {
        Plugin integration = event.getPlugin();
        for (Provider provider : PROVIDERS) {
            if (provider.plugin().equalsIgnoreCase(integration.getName())) {
                resolve(provider, integration);
                publish();
                return;
            }
        }
    }

    @EventHandler
    public void disableIntegration(PluginDisableEvent event) {
        if (resolved.values().removeIf(provider -> provider.plugin() == event.getPlugin())) publish();
    }

    private void resolve(Provider provider, Plugin integration) {
        resolved.remove(provider);
        try {
            ClassLoader loader = integration.getClass().getClassLoader();
            Class<?> api = loader.loadClass(provider.apiClass());
            Method accessor = api.getMethod(provider.accessor());
            Method predicate = api.getMethod(provider.predicate(), UUID.class);
            resolved.put(provider, new ResolvedProvider(integration, accessor, predicate, resolveForms(api, loader)));
        } catch (ReflectiveOperationException | LinkageError incompatible) {
            // The other integration may still provide edition detection.
        }
    }

    private static Forms resolveForms(Class<?> api, ClassLoader loader) {
        try {
            return new Forms(api.getMethod("sendForm", UUID.class, loader.loadClass("org.geysermc.cumulus.form.Form")),
                FormBuilder.resolve(loader));
        } catch (ReflectiveOperationException | LinkageError incompatible) {
            return null;
        }
    }

    private void publish() {
        active = PROVIDERS.stream().map(resolved::get).filter(Objects::nonNull).toList();
    }

    static boolean isBedrockPlayer(Player player) {
        UUID id = player.getUniqueId();
        for (ResolvedProvider provider : active) {
            if (provider.availableFor(id) != null) return true;
        }
        return false;
    }

    static boolean sendTextForm(Player player, String title, String text, Runnable onFinished) {
        UUID id = player.getUniqueId();
        for (ResolvedProvider provider : active) {
            if (provider.forms() == null) continue;
            Object api = provider.availableFor(id);
            if (api == null) continue;
            try {
                Forms forms = provider.forms();
                Object form = forms.builder().build(title, text, onFinished);
                if (Boolean.TRUE.equals(forms.send().invoke(api, id, form))) return true;
            } catch (ReflectiveOperationException | LinkageError unavailable) {
                // A disconnected player or an incompatible form API can still use chat instructions.
            }
        }
        return false;
    }

    private record ResolvedProvider(Plugin plugin, Method accessor, Method predicate, Forms forms) {
        Object availableFor(UUID playerId) {
            try {
                Object api = accessor.invoke(null);
                return api != null && Boolean.TRUE.equals(predicate.invoke(api, playerId)) ? api : null;
            } catch (ReflectiveOperationException | LinkageError unavailable) {
                return null;
            }
        }
    }

    private record Forms(Method send, FormBuilder builder) {}

    private record FormBuilder(Method factory, Method title, Method content, Method button, Method completed,
                               Method closed, Method invalid, Method build) {
        static FormBuilder resolve(ClassLoader loader) throws ReflectiveOperationException {
            Class<?> form = loader.loadClass("org.geysermc.cumulus.form.SimpleForm");
            Class<?> builder = loader.loadClass("org.geysermc.cumulus.form.SimpleForm$Builder");
            return new FormBuilder(form.getMethod("builder"), builder.getMethod("title", String.class),
                builder.getMethod("content", String.class), builder.getMethod("button", String.class),
                builder.getMethod("validResultHandler", Consumer.class),
                builder.getMethod("closedResultHandler", Runnable.class),
                builder.getMethod("invalidResultHandler", Runnable.class), builder.getMethod("build"));
        }

        Object build(String heading, String text, Runnable onFinished) throws ReflectiveOperationException {
            Object target = factory.invoke(null);
            title.invoke(target, heading);
            content.invoke(target, text);
            button.invoke(target, "Close");
            completed.invoke(target, (Consumer<Object>) response -> onFinished.run());
            closed.invoke(target, onFinished);
            invalid.invoke(target, onFinished);
            return build.invoke(target);
        }
    }

    static Object buildTextForm(ClassLoader loader, String title, String text, Runnable onFinished)
        throws ReflectiveOperationException {
        return FormBuilder.resolve(loader).build(title, text, onFinished);
    }
}
