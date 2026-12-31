package io.github.b077as.queryexe.redis;

import java.nio.charset.StandardCharsets;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BiConsumer;

import io.github.b077as.queryexe.app.Async;
import io.github.b077as.queryexe.connection.ConnectionProfile;
import io.github.b077as.queryexe.connection.DatabaseConnection;
import io.github.b077as.queryexe.query.Workspace.StatementRange;
import io.github.b077as.queryexe.query.grid.GridModel;
import io.github.b077as.queryexe.query.grid.RedisGridModel;
import lombok.extern.slf4j.Slf4j;
import redis.clients.jedis.exceptions.JedisException;

/**
 * The query tabs of Redis connections: each has a connection of its own (so SELECT and MULTI stay in the tab), runs one
 * script at a time and reports through the same events as an SQL tab.
 */
@Slf4j
public class RedisWorkspace {

    /** Where the result grids go; the caller keeps them so grid requests find SQL and Redis results alike. */
    public interface Grids {
        String nextId();

        void add(GridModel grid);

        void remove(String gridId);
    }

    private static final class Tab {
        final String id;
        final ConnectionProfile profile;
        volatile RedisClient session;
        /** The database the tree had selected when the tab last followed it. */
        int followed = -1;
        final AtomicBoolean busy = new AtomicBoolean();
        volatile boolean cancelled;
        final List<String> gridIds = new ArrayList<>();

        Tab(String id, ConnectionProfile profile) {
            this.id = id;
            this.profile = profile;
        }
    }

    private final Map<String, Tab> tabs = new ConcurrentHashMap<>();
    private final BiConsumer<String, Object> events;
    private final Grids grids;

    public RedisWorkspace(BiConsumer<String, Object> events, Grids grids) {
        this.events = events;
        this.grids = grids;
    }

    public void run(String tabId, ConnectionProfile profile, String runId, List<StatementRange> statements, int maxRows) {
        List<Tab> replaced = new ArrayList<>(1);
        Tab tab = tabs.compute(tabId, (id, existing) -> {
            if (existing != null && existing.profile.getId().equals(profile.getId())) {
                return existing;
            }
            if (existing != null) {
                replaced.add(existing);
            }
            return new Tab(id, profile);
        });
        replaced.forEach(this::discard); // the tab moved to another connection
        if (!tab.busy.compareAndSet(false, true)) {
            throw new IllegalStateException("This tab is already running a script.");
        }
        tab.cancelled = false;
        dropGrids(tab);
        Async.run(() -> execute(tab, runId, statements, maxRows));
    }

    private void execute(Tab tab, String runId, List<StatementRange> statements, int maxRows) {
        long started = System.currentTimeMillis();
        boolean ok = true;
        boolean changed = false;
        String selected = null;
        int index = 0;
        try {
            events.accept("query.started", Map.of("tabId", tab.id, "runId", runId, "count", statements.size()));
            RedisClient session = session(tab);
            for (; index < statements.size(); index++) {
                StatementRange statement = statements.get(index);
                if (tab.cancelled) {
                    throw new IllegalStateException("Cancelled by user.");
                }
                List<byte[]> arguments = RedisCommands.arguments(statement.getText());
                String name = new String(arguments.get(0), StandardCharsets.UTF_8);
                if (RedisCommands.isStreaming(name)) {
                    throw new IllegalArgumentException(name.toUpperCase() + " streams messages until it is stopped, which is not supported here.");
                }
                int database = session.database();
                long before = System.currentTimeMillis();
                Object reply = session.command(arguments);
                long millis = System.currentTimeMillis() - before;
                changed |= RedisCommands.changesKeys(name);
                if (name.equalsIgnoreCase("SELECT")) {
                    selected = "db" + session.database();
                    // the tree follows the tab, as it does for USE
                    shared(tab).select(session.database());
                    tab.followed = session.database();
                }
                report(tab, runId, index, statement.getText(), arguments, reply, millis, maxRows, RedisTarget.of(arguments, database));
            }
        } catch (SQLException | RuntimeException e) {
            ok = false;
            if (!(e instanceof JedisException || e instanceof IllegalArgumentException || e instanceof IllegalStateException || e instanceof SQLException)) {
                log.error("Command failed unexpectedly", e);
            }
            StatementRange range = statements.get(Math.min(index, statements.size() - 1));
            events.accept("query.result", Map.of("tabId", tab.id, "runId", runId, "index", index, "sql", range.getText(),
                    "kind", "error", "message", tab.cancelled ? "Cancelled by user." : RedisClient.message(e),
                    "from", range.getFrom(), "to", range.getTo()));
        } finally {
            tab.busy.set(false);
        }

        Map<String, Object> done = new HashMap<>();
        done.put("tabId", tab.id);
        done.put("runId", runId);
        done.put("ok", ok);
        done.put("millis", System.currentTimeMillis() - started);
        done.put("connectionId", tab.profile.getId());
        done.put("schema", selected);
        done.put("databasesChanged", false);
        done.put("structureChanged", changed);
        done.put("manual", false);
        done.put("pending", 0);
        done.put("implicitCommit", false);
        done.put("lostTransaction", false);
        events.accept("query.finished", done);
    }

    private void report(Tab tab, String runId, int index, String text, List<byte[]> arguments, Object reply, long millis, int maxRows,
                        RedisTarget target) {
        RedisResult result = RedisResult.of(arguments, reply, maxRows);
        Map<String, Object> event = new HashMap<>();
        event.put("tabId", tab.id);
        event.put("runId", runId);
        event.put("index", index);
        event.put("sql", text);
        if (result.getMessage() != null) {
            event.put("kind", "text");
            event.put("text", result.getMessage());
            event.put("millis", millis);
        } else {
            long ttl = target == null ? -1 : (Long) tab.session.command(List.of("TTL".getBytes(StandardCharsets.UTF_8), target.key()));
            GridModel grid = new RedisGridModel(grids.nextId(), result, "> " + text + "\n" + RedisCommands.print(reply), millis, tab.profile,
                    target, Math.max(-1, ttl));
            grids.add(grid);
            synchronized (tab.gridIds) {
                tab.gridIds.add(grid.getId());
            }
            event.put("kind", "grid");
            event.put("grid", grid.snapshot());
        }
        events.accept("query.result", event);
    }

    /** Writes a grid's pending edits, on a connection made for it: the tab's own may be in a MULTI or another database. */
    public GridModel.Snapshot apply(RedisGridModel grid, int maxRows) throws SQLException {
        for (Tab tab : tabs.values()) {
            synchronized (tab.gridIds) {
                if (!tab.gridIds.contains(grid.getId())) {
                    continue;
                }
            }
            DatabaseConnection databases = DatabaseConnection.getInstance();
            RedisClient client = databases.openRedisSession(tab.profile);
            try {
                return grid.apply(client, maxRows);
            } catch (JedisException e) {
                throw new SQLException(RedisClient.message(e), e);
            } finally {
                databases.closeRedisSession(tab.profile.getId(), client);
            }
        }
        throw new SQLException("This result is no longer available. Run the command again.");
    }

    private static RedisClient shared(Tab tab) throws SQLException {
        RedisClient shared = DatabaseConnection.getInstance().redis(tab.profile.getId());
        if (shared == null) {
            throw new SQLException("This connection is not open. Connect first.");
        }
        return shared;
    }

    /** The tab's own connection, opened on first use and again if it was lost; it follows the database the tree selects. */
    private static RedisClient session(Tab tab) throws SQLException {
        DatabaseConnection databases = DatabaseConnection.getInstance();
        if (tab.session == null || !tab.session.isUsable()) {
            if (tab.session != null) {
                databases.closeRedisSession(tab.profile.getId(), tab.session);
            }
            tab.session = databases.openRedisSession(tab.profile);
            tab.followed = -1;
        }
        int current = shared(tab).database();
        if (current != tab.followed) {
            tab.session.select(current);
            tab.followed = current;
        }
        return tab.session;
    }

    /** Stops a command that is waiting (such as BLPOP) by dropping the tab's connection; the next run opens a new one. */
    public void cancel(String tabId) {
        Tab tab = tabs.get(tabId);
        if (tab != null && tab.busy.get()) {
            tab.cancelled = true;
            RedisClient session = tab.session;
            if (session != null) {
                session.close();
            }
        }
    }

    public void closeTab(String tabId) {
        Tab tab = tabs.remove(tabId);
        if (tab != null) {
            discard(tab);
        }
    }

    private void discard(Tab tab) {
        cancel(tab);
        Async.run(() -> release(tab));
    }

    public List<CompletableFuture<Void>> closeAllTabs() {
        List<CompletableFuture<Void>> closing = new ArrayList<>();
        for (Tab tab : new ArrayList<>(tabs.values())) {
            if (tabs.remove(tab.id, tab)) {
                tab.cancelled = true;
                dropGrids(tab);
                closing.add(CompletableFuture.runAsync(() -> {
                    cancel(tab);
                    release(tab);
                }, Async::run));
            }
        }
        return closing;
    }

    /** Called when a connection goes away: its sessions are closed by DatabaseConnection. */
    public void closeConnection(String connectionId) {
        for (Tab tab : new ArrayList<>(tabs.values())) {
            if (tab.profile.getId().equals(connectionId)) {
                tabs.remove(tab.id);
                dropGrids(tab);
            }
        }
    }

    private void cancel(Tab tab) {
        tab.cancelled = true;
        if (tab.busy.get() && tab.session != null) {
            tab.session.close();
        }
        dropGrids(tab);
    }

    private static void release(Tab tab) {
        if (tab.session != null) {
            DatabaseConnection.getInstance().closeRedisSession(tab.profile.getId(), tab.session);
        }
    }

    private void dropGrids(Tab tab) {
        synchronized (tab.gridIds) {
            tab.gridIds.forEach(grids::remove);
            tab.gridIds.clear();
        }
    }
}
