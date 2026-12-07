package com.example.blocknexus;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import org.bukkit.configuration.ConfigurationSection;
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
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.WeakHashMap;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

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
    private EmbeddedHost host;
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
        Path exported = plugin.getDataFolder().toPath().resolve("resource-packs").resolve(FILE_NAME);
        byte[] pack;
        try (InputStream source = plugin.getResource("java/" + FILE_NAME)) {
            if (source == null) throw new IOException("Missing bundled Java resource pack");
            pack = source.readNBytes(PackArchive.MAX_BYTES + 1);
            PackPublication.publish(exported, pack, JavaNexusPack::validate);
        } catch (IOException failure) {
            plugin.getLogger().warning("Java Nexus pack export failed. The previous export is preserved. Replace the plugin JAR or check permissions for "
                + exported + ": " + failure.getMessage());
            return null;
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

        byte[] hash = sha1(pack);
        String digest = HexFormat.of().formatHex(hash);
        requireSettingType(config, "java", ConfigurationSection.class);
        requireSettingType(config, "java.enabled", Boolean.class);
        if (!config.getBoolean("java.enabled", true)) {
            plugin.getLogger().info("Java Nexus pack exported (SHA-1 " + digest + "). Plugin delivery is disabled.");
            return null;
        }
        requireSettingType(config, "java.url", String.class);
        requireSettingType(config, "java.port", Integer.class);
        requireSettingType(config, "java.required", Boolean.class);
        requireSettingType(config, "java.bind-address", String.class);
        String configured = config.getString("java.url", "").strip();
        URI url = configured.isEmpty() ? null : URI.create(configured);
        if (url != null && (!("http".equalsIgnoreCase(url.getScheme()) || "https".equalsIgnoreCase(url.getScheme()))
            || url.getHost() == null || url.getUserInfo() != null || url.getFragment() != null)) {
            throw new IllegalArgumentException("java.url in " + SETTINGS_FILE + " must be an HTTP or HTTPS URL");
        }

        int port = config.getInt("java.port", url == null ? DEFAULT_PORT : 0);
        if (port == 0 && url == null) {
            plugin.getLogger().warning("Java Nexus pack delivery unavailable. Set java.url for external hosting or enable java.port in " + SETTINGS_FILE + ".");
            return null;
        }
        if (port < 0 || port > 65535) throw new IllegalArgumentException("java.port must be between 0 and 65535");
        JavaNexusPack delivery = new JavaNexusPack(plugin, url, hash, config.getBoolean("java.required", true), port);
        if (port != 0) {
            String path = url == null ? PACK_PATH : url.getPath();
            if (!path.endsWith(PACK_PATH)) {
                throw new IllegalArgumentException("The embedded pack URL must end in /" + FILE_NAME);
            }
            String address = config.getString("java.bind-address", url == null ? plugin.getServer().getIp() : "127.0.0.1").strip();
            InetSocketAddress bind = address.isEmpty() ? new InetSocketAddress(port) : new InetSocketAddress(address, port);
            delivery.host = new EmbeddedHost(bind, path, pack, digest);
            plugin.getLogger().info("Java Nexus pack ready at " + bind + path + " (SHA-1 " + digest + "). "
                + (url == null ? "Offers use each login hostname. Make this HTTP port reachable from clients."
                    : "Offers use the configured URL. Verify the public route from a client."));
        } else {
            plugin.getLogger().info("Java Nexus pack uses external hosting (SHA-1 " + digest
                + "). Serve the exported ZIP at java.url and verify it from a client.");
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

    private static void requireSettingType(YamlConfiguration config, String key, Class<?> type) {
        Object value = config.get(key);
        if (value != null && !type.isInstance(value)) {
            throw new IllegalArgumentException(key + " has the wrong type in " + SETTINGS_FILE);
        }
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
            } else {
                if (!warnedMissingHost) {
                    warnedMissingHost = true;
                    plugin.getLogger().warning("Java Nexus pack offer unavailable because the login hostname is missing. Configure java.url in " + SETTINGS_FILE + ".");
                }
                if (required) player.kickPlayer("The required Block Nexus resource pack is unavailable. Contact a server administrator.");
                else player.sendMessage("The optional Block Nexus resource pack is unavailable.");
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

    static void validate(Path staged) throws IOException {
        var files = PackArchive.read(staged);
        PackArchive.validateAssets(files);
        var metadata = PackArchive.json(PackArchive.require(files, "pack.mcmeta"), "pack.mcmeta").get("pack");
        if (metadata == null || !metadata.isJsonObject() || !metadata.getAsJsonObject().has("min_format")
            || !metadata.getAsJsonObject().has("max_format")) {
            throw new IOException("Missing Java pack format range");
        }
        for (String model : List.of("nexus", "back_arrow", "locked_ender_chest", "networked_bins")) {
            PackArchive.require(files, "assets/blocknexus/items/" + model + ".json");
        }
        for (String asset : List.of("models/item/nexus.json", "models/item/networked_bins.json", "models/item/back_arrow.json",
            "textures/block/nexus_face.png", "textures/block/nexus_side.png", "textures/entity/chest/locked_ender_chest.png",
            "textures/item/back_arrow.png", "textures/item/networked_bins.png")) {
            PackArchive.require(files, "assets/blocknexus/" + asset);
        }
    }

    void close() {
        if (host != null) host.close();
    }

    static final class EmbeddedHost implements AutoCloseable {
        private final HttpServer server;
        private final ThreadPoolExecutor workers;
        private final ScheduledThreadPoolExecutor deadlines;

        EmbeddedHost(InetSocketAddress bind, String path, byte[] pack, String digest) throws IOException {
            server = HttpServer.create(bind, 16);
            workers = new ThreadPoolExecutor(4, 4, 0, TimeUnit.SECONDS, new ArrayBlockingQueue<>(16), task -> {
                Thread worker = new Thread(task, "BlockNexus pack HTTP");
                worker.setDaemon(true);
                return worker;
            });
            deadlines = new ScheduledThreadPoolExecutor(1, task -> {
                Thread watchdog = new Thread(task, "BlockNexus pack HTTP deadline");
                watchdog.setDaemon(true);
                return watchdog;
            });
            deadlines.setRemoveOnCancelPolicy(true);
            try {
                String etag = "\"" + digest + "\"";
                server.createContext("/", exchange -> {
                    var timeout = deadlines.schedule(exchange::close, 10, TimeUnit.SECONDS);
                    try {
                        serve(exchange, path, pack, etag);
                    } finally {
                        timeout.cancel(false);
                    }
                });
                server.setExecutor(workers);
                server.start();
            } catch (RuntimeException failure) {
                close();
                throw failure;
            }
        }

        InetSocketAddress address() {
            return server.getAddress();
        }

        @Override
        public void close() {
            server.stop(0);
            workers.shutdownNow();
            deadlines.shutdownNow();
        }
    }

    private static void serve(HttpExchange exchange, String path, byte[] pack, String etag) throws IOException {
        try (exchange) {
            exchange.getResponseHeaders().set("Connection", "close");
            if (!path.equals(exchange.getRequestURI().getPath())) {
                exchange.sendResponseHeaders(404, -1);
                return;
            }
            boolean head = exchange.getRequestMethod().equals("HEAD");
            if (!head && !exchange.getRequestMethod().equals("GET")) {
                exchange.getResponseHeaders().set("Allow", "GET, HEAD");
                exchange.sendResponseHeaders(405, -1);
                return;
            }
            var request = exchange.getRequestHeaders();
            String length = request.getFirst("Content-Length");
            if (request.containsKey("Transfer-Encoding") || (length != null && !length.equals("0"))) {
                exchange.sendResponseHeaders(400, -1);
                return;
            }
            var headers = exchange.getResponseHeaders();
            headers.set("Content-Type", "application/zip");
            headers.set("ETag", etag);
            headers.set("Cache-Control", "public, no-cache");
            var validators = exchange.getRequestHeaders().get("If-None-Match");
            if (validators != null && validators.stream().flatMap(value -> Arrays.stream(value.split(",")))
                .map(String::strip).anyMatch(value -> value.equals("*") || etag.equals(value) || ("W/" + etag).equals(value))) {
                exchange.sendResponseHeaders(304, -1);
                return;
            }
            if (head) {
                headers.set("Content-Length", Integer.toString(pack.length));
                exchange.sendResponseHeaders(200, -1);
            } else {
                exchange.sendResponseHeaders(200, pack.length);
                exchange.getResponseBody().write(pack);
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
