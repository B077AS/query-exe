package io.github.b077as.queryexe.redis;

import java.net.URI;
import java.net.URISyntaxException;
import java.nio.charset.StandardCharsets;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import javax.net.ssl.SSLParameters;

import redis.clients.jedis.Connection;
import redis.clients.jedis.DefaultJedisClientConfig;
import redis.clients.jedis.HostAndPort;
import redis.clients.jedis.exceptions.JedisException;

/**
 * One connection to a Redis server, speaking raw commands. Replies come back as the protocol has them: {@code byte[]},
 * {@code Long}, a {@code List} of replies, or null. Blocking: background threads only.
 */
public class RedisClient implements AutoCloseable {

    private static final int CONNECT_TIMEOUT = 10_000;

    private final Connection connection;
    /** The database selected on this connection. */
    private volatile int database;
    private volatile boolean closed;

    private RedisClient(Connection connection, int database) {
        this.connection = connection;
        this.database = database;
    }

    /**
     * @param url           {@code redis://host[:port][/database]}, or {@code rediss://} for TLS
     * @param timeoutMillis how long to wait for a reply, 0 to wait as long as the command takes (it can be cancelled)
     */
    public static RedisClient open(String url, String username, String password, int timeoutMillis) throws SQLException {
        URI uri;
        try {
            uri = new URI(url.trim());
        } catch (URISyntaxException e) {
            throw new SQLException("Not a Redis URL: " + e.getMessage(), e);
        }
        boolean tls = "rediss".equalsIgnoreCase(uri.getScheme());
        if (!tls && !"redis".equalsIgnoreCase(uri.getScheme()) || uri.getHost() == null) {
            throw new SQLException("A Redis URL looks like redis://host:port/0 (rediss:// for TLS).");
        }
        String path = uri.getPath() == null ? "" : uri.getPath().replace("/", "");
        int database;
        try {
            database = path.isEmpty() ? 0 : Integer.parseInt(path);
        } catch (NumberFormatException e) {
            throw new SQLException("The Redis database is a number, not \"" + path + "\".", e);
        }

        // Stay on RESP2 without negotiating: replies keep one shape on every version, and HELLO (unknown before Redis 6) is not sent
        DefaultJedisClientConfig.Builder config = DefaultJedisClientConfig.builder()
                .autoNegotiateProtocol(false)
                .connectionTimeoutMillis(CONNECT_TIMEOUT)
                .socketTimeoutMillis(CONNECT_TIMEOUT)
                .database(database);
        if (password != null && !password.isEmpty()) {
            config.password(password);
            if (username != null && !username.isBlank()) {
                config.user(username.trim());
            }
        }
        if (tls) {
            SSLParameters parameters = new SSLParameters();
            parameters.setEndpointIdentificationAlgorithm("HTTPS"); // without it the host name is not checked
            config.ssl(true).sslParameters(parameters);
        }

        Connection connection = null;
        try {
            connection = new Connection(new HostAndPort(uri.getHost(), uri.getPort() < 0 ? 6379 : uri.getPort()), config.build());
            RedisClient client = new RedisClient(connection, database);
            client.command("PING"); // a missing password only shows with the first command
            connection.setSoTimeout(timeoutMillis);
            return client;
        } catch (JedisException e) {
            if (connection != null) {
                connection.close();
            }
            throw new SQLException(message(e), e);
        }
    }

    /** The server's own words, or the network error underneath the library's wrapper. */
    public static String message(Throwable error) {
        Throwable cause = error;
        while (cause.getCause() != null && cause.getCause() != cause) {
            cause = cause.getCause();
        }
        String text = cause.getMessage() == null ? error.getMessage() : cause.getMessage();
        return text == null ? error.toString() : text.strip();
    }

    public int database() {
        return database;
    }

    public synchronized Object command(String... arguments) {
        return command(Arrays.stream(arguments).map(a -> a.getBytes(StandardCharsets.UTF_8)).toList());
    }

    /** Runs one command. An error reply is thrown as a {@link JedisException}. */
    public synchronized Object command(List<byte[]> arguments) {
        send(arguments);
        Object reply = connection.getOne();
        if (arguments.size() == 2 && new String(arguments.get(0), StandardCharsets.UTF_8).equalsIgnoreCase("SELECT")) {
            database = Integer.parseInt(new String(arguments.get(1), StandardCharsets.UTF_8));
        }
        return reply;
    }

    /** Sends all the commands, then reads all the replies; a failed command gives its exception as the reply. */
    public synchronized List<Object> pipeline(List<List<byte[]>> commands) {
        if (commands.isEmpty()) {
            return new ArrayList<>();
        }
        commands.forEach(this::send);
        return connection.getMany(commands.size());
    }

    public synchronized void select(int index) {
        if (index != database) {
            command("SELECT", String.valueOf(index));
        }
    }

    private void send(List<byte[]> arguments) {
        if (closed) {
            throw new JedisException("The connection is closed.");
        }
        byte[] name = arguments.get(0);
        connection.sendCommand(() -> name, arguments.subList(1, arguments.size()).toArray(byte[][]::new));
    }

    public synchronized boolean isAlive() {
        try {
            if (closed || connection.isBroken()) {
                return false;
            }
            command("PING");
            return true;
        } catch (JedisException e) {
            return false;
        }
    }

    public boolean isUsable() {
        return !closed && !connection.isBroken();
    }

    /** Drops the socket. Not synchronized: this is how a command that is still waiting for its reply is stopped. */
    @Override
    public void close() {
        closed = true;
        try {
            connection.disconnect();
        } catch (JedisException e) {
            // already gone
        }
    }
}
