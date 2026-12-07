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
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

final class StorageDatabase {
    private static final long WRITER_IDLE_CHECK_NANOS = TimeUnit.SECONDS.toNanos(1);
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

    private static final class WriterSession {
        private final Connection connection;
        private long lastUsed;

        WriterSession(Connection connection) {
            this.connection = connection;
        }
    }

    @FunctionalInterface
    interface WriterQuery<T, E extends Exception> {
        T run(Connection connection) throws SQLException, E;
    }

    @FunctionalInterface
    interface WriterUpdate {
        void run(Connection connection) throws SQLException;
    }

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

    static boolean hasConfiguredPassword(FileConfiguration config) {
        // Both sections can be needed to recover or migrate, regardless of the active backend.
        return !config.getString("storage.mysql.password", "").isEmpty()
            || !config.getString("storage.mariadb.password", "").isEmpty();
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
        try {
            Connection connection = packagedDriver == null ? DriverManager.getConnection(url, properties)
                : packagedDriver.connect(url, properties);
            if (connection == null) throw new SQLException("The selected JDBC driver did not accept the configured protocol");
            if (!isRemote()) {
                try {
                    configureSqlite(connection);
                } catch (SQLException failure) {
                    try {
                        connection.close();
                    } catch (SQLException closeFailure) {
                        failure.addSuppressed(closeFailure);
                    }
                    throw failure;
                }
            }
            return connection;
        } catch (SQLException failure) {
            if (!isRemote()) throw failure;
            throw remoteConnectionFailure(name(), failure);
        }
    }

    OrderedWriter newWriter() {
        return new OrderedWriter();
    }

    final class OrderedWriter extends ThreadPoolExecutor {
        private WriterSession session;

        private OrderedWriter() {
            super(1, 1, 0L, TimeUnit.MILLISECONDS, new LinkedBlockingQueue<>(), worker -> {
                Thread thread = new Thread(worker, "BlockNexus-Storage-" + name());
                thread.setDaemon(true);
                return thread;
            });
        }

        void update(WriterUpdate update) throws SQLException {
            query(connection -> {
                update.run(connection);
                return null;
            });
        }

        <T, E extends Exception> T query(WriterQuery<T, E> query) throws SQLException, E {
            boolean completed = false;
            try {
                if (session != null && !isWriterUsable()) closeConnection();
                if (session == null) {
                    session = new WriterSession(openConnection());
                    if (!isRemote()) useSqliteNormalSync(session.connection);
                }

                T value = query.run(session.connection);
                completed = true;
                resetSession();
                return value;
            } finally {
                // A failed operation may have reached the server. The caller decides whether to retry it.
                if (!completed) closeConnection();
            }
        }

        private boolean isWriterUsable() {
            try {
                return !session.connection.isClosed()
                    && (!isRemote() || System.nanoTime() - session.lastUsed < WRITER_IDLE_CHECK_NANOS
                        || session.connection.isValid(1));
            } catch (SQLException disconnected) {
                return false;
            }
        }

        private void resetSession() {
            try {
                if (!session.connection.getAutoCommit()) {
                    session.connection.rollback();
                    session.connection.setAutoCommit(true);
                    if (!isRemote()) useSqliteNormalSync(session.connection);
                }
                session.lastUsed = System.nanoTime();
            } catch (SQLException cleanupFailure) {
                // Retire the connection while preserving the operation's successful result.
                closeConnection();
            }
        }

        // Called on the writer thread, or after its last queued task during termination.
        void closeConnection() {
            WriterSession retired = session;
            session = null;
            if (retired == null) return;
            try (Connection connection = retired.connection) {
                if (!connection.isClosed() && !connection.getAutoCommit()) connection.rollback();
            } catch (SQLException ignored) {
                // A closed connection is never reused.
            }
        }

        @Override
        protected void terminated() {
            closeConnection();
        }
    }

    static SQLException remoteConnectionFailure(String backend, SQLException failure) {
        // Driver messages and causes can include account details.
        return new RemoteConnectionException("Could not connect to " + backend + sqlDiagnostic(failure)
            + ". Check the storage connection settings and database access.",
            failure.getSQLState(), failure.getErrorCode());
    }

    private static final class RemoteConnectionException extends SQLException {
        private RemoteConnectionException(String message, String state, int code) {
            super(message, state, code);
        }
    }

    static String startupFailureDetail(Throwable failure) {
        for (Throwable cause = failure; cause != null; cause = cause.getCause()) {
            if (cause instanceof RemoteConnectionException connection) return connection.getMessage();
            if (cause instanceof SQLException sql) {
                return "Database operation failed" + sqlDiagnostic(sql)
                    + ". Check database access and storage settings. Keep the original database available if migrating.";
            }
        }
        return failure.getMessage() == null ? failure.getClass().getSimpleName() : failure.getMessage();
    }

    private static String sqlDiagnostic(SQLException failure) {
        String state = failure.getSQLState();
        return state != null && state.matches("[0-9A-Z]{5}")
            ? " (SQLSTATE " + state + ", code " + failure.getErrorCode() + ")"
            : failure.getErrorCode() == 0 ? "" : " (database code " + failure.getErrorCode() + ")";
    }

    Connection openExistingConnection() throws SQLException {
        if (sqliteFile != null && !Files.isRegularFile(sqliteFile)) {
            throw new SQLException("The SQLite database recorded in storage-state.yml is missing. Check its configured file.");
        }
        return openConnection();
    }

    private static void configureSqlite(Connection connection) throws SQLException {
        try (Statement statement = connection.createStatement()) {
            statement.execute("PRAGMA busy_timeout=5000");
            try (var result = statement.executeQuery("PRAGMA journal_mode=WAL")) {
                if (!result.next() || !"wal".equalsIgnoreCase(result.getString(1))) {
                    throw new SQLException("SQLite could not enable WAL for the Nexus");
                }
            }
            statement.execute("PRAGMA synchronous=FULL");
        }
    }

    private static void useSqliteNormalSync(Connection connection) throws SQLException {
        try (Statement statement = connection.createStatement()) {
            statement.execute("PRAGMA synchronous=NORMAL");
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
