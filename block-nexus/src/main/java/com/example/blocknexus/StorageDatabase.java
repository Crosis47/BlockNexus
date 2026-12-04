package com.example.blocknexus;

import org.bukkit.configuration.file.FileConfiguration;
import org.bukkit.plugin.java.JavaPlugin;

import java.io.File;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.Driver;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.Locale;
import java.util.Properties;
import java.util.Set;
import java.util.StringJoiner;

final class StorageDatabase {
    private static final Set<String> MYSQL_SSL_MODES = Set.of("DISABLED", "PREFERRED", "REQUIRED", "VERIFY_CA", "VERIFY_IDENTITY");
    private static final Set<String> MARIADB_SSL_MODES = Set.of("disable", "allow", "trust", "verify-ca", "verify-full");

    private record Settings(String type, String file, String host, int port, String database,
                            String username, String password, String sslMode) {
        static Settings read(FileConfiguration config, String type) {
            if (type.equals("sqlite")) {
                return new Settings(type, config.getString("storage.sqlite.file", "storage.db"),
                    "", 0, "", "", "", "");
            }
            String path = "storage." + type + ".";
            boolean mariaDb = type.equals("mariadb");
            String sslMode = config.getString(path + "ssl-mode", mariaDb ? "verify-full" : "VERIFY_IDENTITY").trim();
            return new Settings(type, "",
                config.getString(path + "host", "localhost").trim(),
                config.getInt(path + "port", 3306),
                config.getString(path + "database", "block_nexus").trim(),
                config.getString(path + "username", "block_nexus"),
                config.getString(path + "password", ""),
                mariaDb ? sslMode.toLowerCase(Locale.ROOT) : sslMode.toUpperCase(Locale.ROOT));
        }
    }

    private final Settings settings;
    private final Path sqliteFile;
    private final String url;
    private final Driver packagedDriver;
    private final Properties properties = new Properties();

    StorageDatabase(JavaPlugin plugin) {
        this(plugin, configuredType(plugin.getConfig()));
    }

    StorageDatabase(JavaPlugin plugin, String type) {
        if (!supportsType(type)) {
            throw new IllegalArgumentException("storage.type must be sqlite, mysql or mariadb");
        }
        settings = Settings.read(plugin.getConfig(), type);
        sqliteFile = type.equals("sqlite")
            ? new File(plugin.getDataFolder(), settings.file()).toPath().toAbsolutePath().normalize()
            : null;
        url = isRemote() ? remoteUrl() : sqliteUrl();
        packagedDriver = switch (type) {
            case "sqlite" -> SqliteDriverLoader.load();
            case "mariadb" -> MariaDbDriverLoader.load();
            default -> null;
        };
    }

    private String sqliteUrl() {
        File parent = sqliteFile.toFile().getParentFile();
        if (parent != null && !parent.isDirectory() && !parent.mkdirs()) {
            throw new IllegalStateException("Could not create SQLite storage directory: " + parent);
        }
        return "jdbc:sqlite:" + sqliteFile;
    }

    private String remoteUrl() {
        String path = "storage." + type() + ".";
        String host = settings.host();
        if (host.contains(":") && host.matches("(?:\\[[0-9a-fA-F:.]+\\]|[0-9a-fA-F:.]+)")) {
            if (!host.startsWith("[")) host = "[" + host + "]";
        } else if (!host.matches("[A-Za-z0-9_.-]+")) {
            throw new IllegalArgumentException(path + "host must be a hostname or IP address");
        }
        if (settings.port() < 1 || settings.port() > 65535) {
            throw new IllegalArgumentException(path + "port must be between 1 and 65535");
        }
        if (!settings.database().matches("[A-Za-z0-9_-]{1,64}")) {
            throw new IllegalArgumentException(path + "database must use 1 to 64 letters, digits, underscores or hyphens");
        }
        if (settings.username().isBlank()) {
            throw new IllegalArgumentException(path + "username must be set");
        }
        Set<String> sslModes = isMariaDb() ? MARIADB_SSL_MODES : MYSQL_SSL_MODES;
        if (!sslModes.contains(settings.sslMode())) {
            throw new IllegalArgumentException("Invalid " + path + "ssl-mode");
        }

        if (isMySql()) {
            try {
                Class.forName("com.mysql.cj.jdbc.Driver");
            } catch (ClassNotFoundException e) {
                throw new IllegalStateException("MySQL Connector/J is missing from the server classpath", e);
            }
        }
        properties.setProperty("user", settings.username());
        properties.setProperty("password", settings.password());
        properties.setProperty("sslMode", settings.sslMode());
        properties.setProperty("connectTimeout", "5000");
        properties.setProperty("socketTimeout", "10000");
        return "jdbc:" + type() + "://" + host + ":" + settings.port() + "/" + settings.database();
    }

    boolean matchesConfiguration(FileConfiguration config) {
        return settings.equals(Settings.read(config, configuredType(config)));
    }

    private static String configuredType(FileConfiguration config) {
        return config.getString("storage.type", "sqlite").strip().toLowerCase(Locale.ROOT);
    }

    static boolean supportsType(String type) {
        return type.equals("sqlite") || type.equals("mysql") || type.equals("mariadb");
    }

    String type() {
        return settings.type();
    }

    String endpoint() {
        return url;
    }

    boolean isMySql() {
        return settings.type().equals("mysql");
    }

    boolean isMariaDb() {
        return settings.type().equals("mariadb");
    }

    boolean isRemote() {
        return !settings.type().equals("sqlite");
    }

    String name() {
        return switch (type()) {
            case "mysql" -> "MySQL";
            case "mariadb" -> "MariaDB";
            default -> "SQLite";
        };
    }

    Connection openConnection() throws SQLException {
        if (packagedDriver != null) {
            return packagedDriver.connect(url, properties);
        }
        return DriverManager.getConnection(url, properties);
    }

    Connection openExistingConnection() throws SQLException {
        if (sqliteFile != null && !Files.isRegularFile(sqliteFile)) {
            throw new SQLException("The SQLite database recorded in storage-state.yml is missing. Check its configured file.");
        }
        return openConnection();
    }

    void configureSqliteConnection(Connection connection) {
        if (isRemote()) return;

        try (Statement statement = connection.createStatement()) {
            statement.execute("PRAGMA journal_mode=WAL;");
            statement.execute("PRAGMA synchronous=NORMAL;");
        } catch (SQLException ignored) {
        }
    }

    String tableOptions() {
        if (!isRemote()) return "";
        String collation = isMariaDb() ? "utf8mb4_nopad_bin" : "utf8mb4_0900_bin";
        return " ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=" + collation;
    }

    String upsert(String keys, String... columns) {
        return upsertFor(type(), keys, columns);
    }

    static String upsertFor(String type, String keys, String... columns) {
        StringJoiner assignments = new StringJoiner(", ");
        for (String column : columns) {
            assignments.add(column + "=" + incomingValue(type, column));
        }
        return upsertPrefix(type, keys) + assignments;
    }

    String incrementOnConflict(String table, String keys) {
        return incrementFor(type(), table, keys);
    }

    static String incrementFor(String type, String table, String keys) {
        return upsertPrefix(type, keys) + "amount=" + table + ".amount + " + incomingValue(type, "amount");
    }

    private static String incomingValue(String type, String column) {
        return switch (type) {
            case "mysql" -> "incoming." + column;
            case "mariadb" -> "VALUES(" + column + ")";
            default -> "excluded." + column;
        };
    }

    private static String upsertPrefix(String type, String keys) {
        return switch (type) {
            case "mysql" -> "AS incoming ON DUPLICATE KEY UPDATE ";
            case "mariadb" -> "ON DUPLICATE KEY UPDATE ";
            default -> "ON CONFLICT(" + keys + ") DO UPDATE SET ";
        };
    }
}
