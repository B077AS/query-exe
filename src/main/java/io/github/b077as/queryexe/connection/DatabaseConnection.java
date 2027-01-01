package io.github.b077as.queryexe.connection;

import lombok.extern.slf4j.Slf4j;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Properties;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import io.github.b077as.queryexe.connection.ConnectionProfile;
import io.github.b077as.queryexe.connection.ConnectionTypes;
import io.github.b077as.queryexe.connection.driver.DriverInfo;
import io.github.b077as.queryexe.connection.driver.DynamicDriverLoader;
import io.github.b077as.queryexe.redis.RedisClient;

@Slf4j
public class DatabaseConnection {

    /** How long the tree and the connection test wait for Redis to reply. */
    private static final int REDIS_TIMEOUT = 15_000;

    private static DatabaseConnection instance;
    private DynamicDriverLoader driverLoader;
    private Map<String, ConnectionProfile> connectionObjects;
    private Map<String, Connection> connections;
    // Extra connections handed to query tabs, per connection id; closed together with the shared one.
    private Map<String, List<Connection>> sessions;
    // The same two for Redis connections, which are not JDBC.
    private final Map<String, RedisClient> redisClients = new ConcurrentHashMap<>();
    private final Map<String, List<RedisClient>> redisSessions = new ConcurrentHashMap<>();
    // SSH tunnels, per connection id, shared by the connection and its sessions.
    private Map<String, SshTunnel> tunnels = new ConcurrentHashMap<>();
    // One lock per connection id: the page and an agent may open or close the same one at the same time.
    private final Map<String, Object> changing = new ConcurrentHashMap<>();

    private DatabaseConnection() {
        this.driverLoader = DynamicDriverLoader.getInstance();
        this.connectionObjects = new ConcurrentHashMap<>();
        this.connections = new ConcurrentHashMap<>();
        this.sessions = new ConcurrentHashMap<>();
    }

    public static synchronized DatabaseConnection getInstance() {
        if (instance == null) {
            instance = new DatabaseConnection();
        }
        return instance;
    }

    public void initialize(ConnectionProfile connectionObject) throws SQLException {
        initialize(connectionObject, false);
    }

    public void initialize(ConnectionProfile connectionObject, boolean forceCustomDriver) throws SQLException {
        synchronized (changing.computeIfAbsent(connectionObject.getId(), id -> new Object())) {
            establish(connectionObject.getId(), connectionObject, forceCustomDriver);
        }
    }

    private void establish(String connectionId, ConnectionProfile connectionObject, boolean forceCustomDriver) throws SQLException {

        // Check if connection already exists
        if (connections.containsKey(connectionId) || redisClients.containsKey(connectionId)) {
            return;
        }
        if (!connectionObject.type().isJdbc()) {
            try {
                redisClients.put(connectionId, openRedis(connectionObject, REDIS_TIMEOUT));
            } catch (SQLException | RuntimeException e) {
                closeTunnel(connectionId);
                throw e;
            }
            connectionObjects.put(connectionId, connectionObject);
            return;
        }

        Connection connection;
        try {
            connection = open(connectionObject, forceCustomDriver);
        } catch (SQLException | RuntimeException e) {
            closeTunnel(connectionId);
            throw e;
        }

        connectionObjects.put(connectionId, connectionObject);
        connections.put(connectionId, connection);

    }

    /** Opens a connection to check that the definition works, then closes it again. */
    public void test(ConnectionProfile connectionObject) throws SQLException {
        if (!connectionObject.type().isJdbc()) {
            try (RedisClient client = openRedis(connectionObject, REDIS_TIMEOUT)) {
                return; // opening it already pinged the server
            } finally {
                closeTunnel(connectionObject.getId());
            }
        }
        try (Connection connection = open(connectionObject, false)) {
            connection.isValid(5);
        } finally {
            closeTunnel(connectionObject.getId());
        }
    }

    private Connection open(ConnectionProfile connectionObject, boolean forceCustomDriver) throws SQLException {
        // Check if we need to load a custom driver
        if (forceCustomDriver || shouldUseCustomDriver(connectionObject)) {
            ConnectionTypes type = ConnectionTypes.valueOf(connectionObject.getDbType());
            DriverInfo customDriver = connectionObject.getDriverInfo();

            // Only load custom driver if it's different from the default
            if (!customDriver.equals(type.getDefaultDriverInfo())) {
                boolean loaded = driverLoader.loadCustomDriver(customDriver, type);
                if (!loaded) {
                    log.error("Failed to load custom driver, falling back to default");
                }
            }
        }

        String url = urlFor(connectionObject);
        return DriverManager.getConnection(url,
                properties(url, connectionObject.getUsername(), connectionObject.getPassword()));
    }

    /**
     * The credentials, plus our own defaults for whatever the URL leaves open. MariaDB Connector/J 4 requires verified
     * TLS unless told otherwise, which most local and internal servers cannot offer, so TLS stays opt-in:
     * add {@code ?sslMode=verify-full} (or another mode) to the connection URL.
     */
    static Properties properties(String url, String username, String password) {
        Properties properties = new Properties();
        if (username != null) {
            properties.setProperty("user", username);
        }
        if (password != null) {
            properties.setProperty("password", password);
        }
        String lower = url.toLowerCase(Locale.ROOT);
        if (lower.startsWith("jdbc:mariadb:") && !lower.contains("sslmode=") && !lower.contains("usessl=")) {
            properties.setProperty("sslMode", "disable");
        }
        return properties;
    }

    private RedisClient openRedis(ConnectionProfile profile, int timeoutMillis) throws SQLException {
        return RedisClient.open(urlFor(profile), profile.getUsername(), profile.getPassword(), timeoutMillis);
    }

    /** The shared client of an open Redis connection (the one the tree reads with), or null. */
    public RedisClient redis(String connectionId) {
        return redisClients.get(connectionId);
    }

    /** A Redis connection of its own for one query tab, without a reply timeout: a blocking command may wait. */
    public RedisClient openRedisSession(ConnectionProfile profile) throws SQLException {
        if (!redisClients.containsKey(profile.getId())) {
            throw new SQLException("Connection is not open: " + profile.getConnectionName());
        }
        RedisClient session = openRedis(profile, 0);
        redisSessions.computeIfAbsent(profile.getId(), id -> new CopyOnWriteArrayList<>()).add(session);
        return session;
    }

    public void closeRedisSession(String connectionId, RedisClient session) {
        List<RedisClient> open = redisSessions.get(connectionId);
        if (open != null) {
            open.remove(session);
        }
        session.close();
    }

    private void closeRedis(String connectionId) {
        List<RedisClient> open = redisSessions.remove(connectionId);
        if (open != null) {
            open.forEach(RedisClient::close);
        }
        RedisClient client = redisClients.remove(connectionId);
        if (client != null) {
            client.close();
        }
    }

    /** The JDBC URL to connect to: the saved one, or the local end of the SSH tunnel when the connection uses one. */
    private String urlFor(ConnectionProfile profile) throws SQLException {
        SshConfig ssh = profile.getSsh();
        if (ssh == null) {
            return profile.getFullUrl();
        }
        SshTunnel tunnel = tunnels.get(profile.getId());
        if (tunnel == null || !tunnel.isConnected()) {
            closeTunnel(profile.getId());
            String[] target = SshTunnel.target(profile.getFullUrl(), profile.type().getDefaultPort());
            tunnel = SshTunnel.open(ssh, target[0], Integer.parseInt(target[1]));
            tunnels.put(profile.getId(), tunnel);
        }
        return tunnel.rewrite(profile.getFullUrl());
    }

    /**
     * Where a program on this computer reaches an open connection: the saved URL, or the local end of its SSH tunnel, which is
     * opened again if it had dropped.
     */
    public String reachableUrl(String connectionId) throws SQLException {
        synchronized (changing.computeIfAbsent(connectionId, id -> new Object())) {
            ConnectionProfile profile = connectionObjects.get(connectionId);
            if (profile == null) {
                throw new SQLException("Connect to it first.");
            }
            return urlFor(profile);
        }
    }

    private void closeTunnel(String connectionId) {
        SshTunnel tunnel = tunnels.remove(connectionId);
        if (tunnel != null) {
            tunnel.close();
        }
    }

    /**
     * A connection of its own for one query tab, so its transactions and {@code USE}/{@code SET} state don't leak
     * into other tabs or the schema tree. The shared connection must already be open. Databases that only exist
     * inside a single connection (unnamed in-memory H2/SQLite) get the shared one back. Release it with
     * {@link #closeSession}.
     */
    public Connection openSession(ConnectionProfile connectionObject) throws SQLException {
        Connection shared = connections.get(connectionObject.getId());
        if (shared == null) {
            throw new SQLException("Connection is not open: " + connectionObject.getConnectionName());
        }
        if (isPrivateToConnection(connectionObject.getFullUrl())) {
            return shared;
        }

        Connection session = open(connectionObject, false);
        sessions.computeIfAbsent(connectionObject.getId(), id -> new CopyOnWriteArrayList<>()).add(session);
        return session;
    }

    public void closeSession(String connectionId, Connection session) {
        List<Connection> open = sessions.get(connectionId);
        if (open == null || session == null || !open.remove(session)) {
            return; // not a session (e.g. the shared connection handed out for in-memory databases)
        }
        closeQuietly(session);
    }

    /**
     * Makes a session use the database/schema the shared connection is currently on, which is where the schema tree
     * selects: the tree issues its {@code USE} on the shared connection only.
     */
    public String copyDefaultSchema(Connection shared, Connection session, String previousState) {
        if (shared == null || session == null || shared == session) {
            return previousState;
        }
        String catalog = null;
        String schema = null;
        try {
            catalog = shared.getCatalog();
        } catch (SQLException | RuntimeException e) {
            log.debug("Could not read the catalog: {}", e.getMessage());
        }
        try {
            schema = shared.getSchema();
        } catch (SQLException | RuntimeException e) {
            log.debug("Could not read the schema: {}", e.getMessage());
        }

        // Only act when the tree moved since the last copy, so a USE typed in the tab isn't overwritten on every run.
        String state = catalog + "\u0000" + schema;
        if (state.equals(previousState)) {
            return previousState;
        }
        try {
            if (catalog != null && !catalog.equals(session.getCatalog())) {
                session.setCatalog(catalog);
            }
        } catch (SQLException | RuntimeException e) {
            log.debug("Could not copy the catalog to a session: {}", e.getMessage());
        }
        try {
            if (schema != null && !schema.equals(session.getSchema())) {
                session.setSchema(schema);
            }
        } catch (SQLException | RuntimeException e) {
            log.debug("Could not copy the schema to a session: {}", e.getMessage());
        }
        return state;
    }

    /** How many extra connections (one per query tab that has run something) are open for this connection. */
    public int sessionCount(String connectionId) {
        List<Connection> open = sessions.get(connectionId);
        List<RedisClient> redis = redisSessions.get(connectionId);
        return (open == null ? 0 : open.size()) + (redis == null ? 0 : redis.size());
    }

    /** Whether the shared connection still answers (a quick check; false when it is closed or the server went away). */
    public boolean isAlive(String connectionId) {
        RedisClient redis = redisClients.get(connectionId);
        if (redis != null) {
            return redis.isAlive();
        }
        Connection connection = connections.get(connectionId);
        try {
            return connection != null && !connection.isClosed() && connection.isValid(3);
        } catch (SQLException | RuntimeException e) {
            return false;
        }
    }

    /** The shared connection of a connection id, for {@link #copyDefaultSchema}. */
    public Connection sharedConnection(String connectionId) {
        return connections.get(connectionId);
    }

    private static boolean isPrivateToConnection(String url) {
        if (url == null) {
            return false;
        }
        String lower = url.toLowerCase();
        if (lower.startsWith("jdbc:sqlite:")) {
            String path = lower.substring("jdbc:sqlite:".length());
            return path.isEmpty() || path.startsWith(":memory:") || path.startsWith("file::memory:");
        }
        if (lower.startsWith("jdbc:h2:mem:")) {
            // a named in-memory database is shared by every connection; an unnamed one is private
            String rest = lower.substring("jdbc:h2:mem:".length());
            return rest.isEmpty() || rest.startsWith(";");
        }
        return false;
    }

    private static void closeQuietly(Connection connection) {
        try {
            if (!connection.isClosed()) {
                connection.close();
            }
        } catch (SQLException e) {
            log.debug("Error closing session: {}", e.getMessage());
        }
    }

    private boolean shouldUseCustomDriver(ConnectionProfile connectionObject) {
        if (connectionObject.getDriverInfo() == null) {
            return false;
        }

        ConnectionTypes type = ConnectionTypes.valueOf(connectionObject.getDbType());
        DriverInfo defaultDriver = type.getDefaultDriverInfo();
        DriverInfo connectionDriver = connectionObject.getDriverInfo();

        return !connectionDriver.equals(defaultDriver);
    }

    public boolean hasConnection(String connectionId) {
        return connectionObjects.containsKey(connectionId);
    }

    public java.util.Set<String> getAllConnectionIds() {
        return connectionObjects.keySet();
    }

    public void closeAll() {
        for (String connectionId : new java.util.HashSet<>(connectionObjects.keySet())) {
            close(connectionId);
        }
    }

    public void shutdown() {
        closeAll();
        driverLoader.cleanup();
    }

    /** The saved definition of an open connection, or null when it isn't open. */
    public ConnectionProfile getProfile(String connectionId) {
        return connectionObjects.get(connectionId);
    }

    /** Closes the connection and all its sessions, then opens it again with the same definition. */
    public void reconnect(String connectionId) throws SQLException {
        ConnectionProfile profile = connectionObjects.get(connectionId);
        if (profile == null) {
            throw new SQLException("No connection object available for reconnection: " + connectionId);
        }
        List<Connection> openSessions = sessions.remove(connectionId);
        if (openSessions != null) {
            openSessions.forEach(DatabaseConnection::closeQuietly);
        }
        Connection connection = connections.remove(connectionId);
        if (connection != null) {
            closeQuietly(connection);
        }
        closeRedis(connectionId);
        closeTunnel(connectionId);
        initialize(profile, true);
    }

    public void close(String connectionId) {
        synchronized (changing.computeIfAbsent(connectionId, id -> new Object())) {
            release(connectionId);
        }
    }

    private void release(String connectionId) {
        List<Connection> openSessions = sessions.remove(connectionId);
        if (openSessions != null) {
            openSessions.forEach(DatabaseConnection::closeQuietly);
        }
        Connection connection = connections.remove(connectionId);
        if (connection != null) {
            closeQuietly(connection);
        }
        closeRedis(connectionId);
        closeTunnel(connectionId);
        connectionObjects.remove(connectionId);
    }
}
