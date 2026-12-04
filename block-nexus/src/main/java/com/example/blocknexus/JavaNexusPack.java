package com.example.blocknexus;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import org.bukkit.configuration.InvalidConfigurationException;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.event.player.PlayerLoginEvent;
import org.bukkit.event.player.PlayerResourcePackStatusEvent;

import java.io.IOException;
import java.io.InputStream;
import java.lang.reflect.Method;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.URISyntaxException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Arrays;
import java.util.Map;
import java.util.UUID;
import java.util.WeakHashMap;

final class JavaNexusPack implements Listener {
    private static final String FILE_NAME = "block-nexus-java.zip";
    private static final String PACK_PATH = "/" + FILE_NAME;
    private static final String SETTINGS_FILE = "resource-packs.yml";
    private static final int DEFAULT_PORT = 31649;
    private static final UUID PACK_ID = UUID.fromString("a04fc785-5316-4f13-a660-e5900bdb3db1");

    private final NexusPlugin plugin;
    private final URI url;
    private final byte[] hash;
    private final boolean required;
    private final int port;
    private final PaperHost paperHost;
    private final Map<Player, URI> joiningUrls = new WeakHashMap<>();
    private HttpServer server;
    private boolean warnedMissingHost;

    private JavaNexusPack(NexusPlugin plugin, URI url, byte[] hash, boolean required, int port) {
        this.plugin = plugin;
        this.url = url;
        this.hash = hash;
        this.required = required;
        this.port = port;
        this.paperHost = url == null ? PaperHost.find() : null;
    }

    static JavaNexusPack install(NexusPlugin plugin) throws IOException {
        byte[] pack;
        try (InputStream source = plugin.getResource("java/" + FILE_NAME)) {
            if (source == null) throw new IOException("Missing bundled Java resource pack");
            pack = source.readAllBytes();
        }
        Path exported = plugin.getDataFolder().toPath().resolve("resource-packs").resolve(FILE_NAME);
        if (!Files.isRegularFile(exported) || !Arrays.equals(pack, Files.readAllBytes(exported))) {
            Files.createDirectories(exported.getParent());
            Files.write(exported, pack);
        }

        Path settings = plugin.getDataFolder().toPath().resolve(SETTINGS_FILE);
        YamlConfiguration config = new YamlConfiguration();
        if (Files.exists(settings)) {
            try {
                config.load(settings.toFile());
            } catch (InvalidConfigurationException e) {
                throw new IOException("Invalid " + SETTINGS_FILE, e);
            }
        }

        if (!config.getBoolean("java.enabled", true)) return null;
        String configured = config.getString("java.url", "").strip();
        URI url = configured.isEmpty() ? null : URI.create(configured);
        if (url != null && (!("http".equalsIgnoreCase(url.getScheme()) || "https".equalsIgnoreCase(url.getScheme()))
            || url.getHost() == null || url.getUserInfo() != null || url.getFragment() != null)) {
            throw new IllegalArgumentException("java.url in " + SETTINGS_FILE + " must be an HTTP or HTTPS URL");
        }

        int port = config.getInt("java.port", url == null ? DEFAULT_PORT : 0);
        if (port == 0 && url == null) return null;
        if (port < 0 || port > 65535) throw new IllegalArgumentException("java.port must be between 0 and 65535");
        JavaNexusPack delivery = new JavaNexusPack(plugin, url, sha1(pack), config.getBoolean("java.required", true), port);
        if (port != 0) {
            String path = url == null ? PACK_PATH : url.getPath();
            if (!path.endsWith(PACK_PATH)) {
                throw new IllegalArgumentException("The embedded pack URL must end in /" + FILE_NAME);
            }
            String address = config.getString("java.bind-address", url == null ? plugin.getServer().getIp() : "127.0.0.1").strip();
            InetSocketAddress bind = address.isEmpty() ? new InetSocketAddress(port) : new InetSocketAddress(address, port);
            delivery.server = HttpServer.create(bind, 0);
            delivery.server.createContext(path, exchange -> serve(exchange, path, pack));
            delivery.server.start();
            plugin.getLogger().info("Serving the Java Nexus pack at " + bind + path
                + (url == null ? " (using the Java client's connection hostname)" : ""));
        }
        var manager = plugin.getServer().getPluginManager();
        manager.registerEvents(delivery, plugin);
        if (url == null && delivery.paperHost == null) {
            // Register the legacy login event only on Spigot. On Paper it disables reconfiguration support.
            manager.registerEvent(PlayerLoginEvent.class, delivery, EventPriority.MONITOR,
                (listener, event) -> delivery.rememberLogin((PlayerLoginEvent) event), plugin);
        }
        return delivery;
    }

    private void rememberLogin(PlayerLoginEvent event) {
        if (event.getResult() != PlayerLoginEvent.Result.ALLOWED) return;
        String hostname = event.getHostname();
        if (hostname == null || hostname.isBlank()) return;
        try {
            URI address = new URI("http://" + hostname);
            if (address.getHost() == null || address.getRawUserInfo() != null || !address.getRawPath().isEmpty()
                || address.getRawQuery() != null || address.getRawFragment() != null) return;
            joiningUrls.put(event.getPlayer(), automaticUrl(address.getHost()));
        } catch (URISyntaxException ignored) {
            // A failed hostname lookup is handled at join, after identifying Bedrock players.
        }
    }

    @EventHandler
    public void onJoin(PlayerJoinEvent event) {
        Player player = event.getPlayer();
        URI offer = playerUrl(player);
        plugin.getServer().getScheduler().runTaskLater(plugin, () -> {
            if (!player.isOnline() || BedrockPlayerDetector.isBedrockPlayer(player)) return;
            if (offer != null) {
                player.addResourcePack(PACK_ID, offer.toASCIIString(), hash, "Load the Block Nexus resource pack?", required);
            } else if (!warnedMissingHost) {
                warnedMissingHost = true;
                plugin.getLogger().warning("Could not infer a Java pack address from the login hostname. Configure java.url if a proxy hides it.");
            }
        }, 1L);
    }

    @EventHandler
    public void onPackStatus(PlayerResourcePackStatusEvent event) {
        if (!required || !PACK_ID.equals(event.getID()) || BedrockPlayerDetector.isBedrockPlayer(event.getPlayer())) return;
        switch (event.getStatus()) {
            case DECLINED, FAILED_DOWNLOAD, INVALID_URL, FAILED_RELOAD ->
                event.getPlayer().kickPlayer("The Block Nexus resource pack is required to join. Enable server resource packs and reconnect.");
            default -> { }
        }
    }

    private URI playerUrl(Player player) {
        if (url != null) return url;
        if (paperHost == null) return joiningUrls.remove(player);
        try {
            InetSocketAddress host = paperHost.get(player);
            return host == null ? null : automaticUrl(host.getHostString());
        } catch (ReflectiveOperationException | URISyntaxException e) {
            return null;
        }
    }

    private URI automaticUrl(String host) throws URISyntaxException {
        return new URI("http", null, host, port, PACK_PATH, null, null);
    }

    private record PaperHost(Method connection, Method virtualHost) {
        static PaperHost find() {
            try {
                Method connection = Player.class.getMethod("getConnection");
                return new PaperHost(connection, connection.getReturnType().getMethod("getVirtualHost"));
            } catch (NoSuchMethodException e) {
                return null;
            }
        }

        InetSocketAddress get(Player player) throws ReflectiveOperationException {
            return (InetSocketAddress) virtualHost.invoke(connection.invoke(player));
        }
    }

    void close() {
        if (server != null) server.stop(0);
    }

    private static void serve(HttpExchange exchange, String path, byte[] pack) throws IOException {
        try (exchange) {
            if (!path.equals(exchange.getRequestURI().getPath())) {
                exchange.sendResponseHeaders(404, -1);
                return;
            }
            exchange.getResponseHeaders().set("Content-Type", "application/zip");
            switch (exchange.getRequestMethod()) {
                case "GET" -> {
                    exchange.sendResponseHeaders(200, pack.length);
                    exchange.getResponseBody().write(pack);
                }
                case "HEAD" -> {
                    exchange.getResponseHeaders().set("Content-Length", Integer.toString(pack.length));
                    exchange.sendResponseHeaders(200, -1);
                }
                default -> {
                    exchange.getResponseHeaders().set("Allow", "GET, HEAD");
                    exchange.sendResponseHeaders(405, -1);
                }
            }
        }
    }

    private static byte[] sha1(byte[] bytes) {
        try {
            return MessageDigest.getInstance("SHA-1").digest(bytes);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("Java does not provide SHA-1", e);
        }
    }
}
