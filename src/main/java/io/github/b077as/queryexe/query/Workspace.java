package io.github.b077as.queryexe.query;

import io.github.b077as.queryexe.app.Async;
import io.github.b077as.queryexe.connection.DatabaseConnection;

import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BiConsumer;

import io.github.b077as.queryexe.query.grid.GridModel;
import io.github.b077as.queryexe.query.grid.RedisGridModel;
import io.github.b077as.queryexe.connection.ConnectionProfile;
import io.github.b077as.queryexe.query.SqlInspector;
import io.github.b077as.queryexe.query.SqlSplitter;
import io.github.b077as.queryexe.query.explain.Explainer;
import io.github.b077as.queryexe.query.explain.Plan;
import io.github.b077as.queryexe.redis.RedisWorkspace;

import lombok.extern.slf4j.Slf4j;

/**
 * The query tabs of the window as far as Java is concerned: each editor tab has its own JDBC connection (so
 * transactions and {@code USE}/{@code SET} state don't leak between tabs), runs one script at a time, and keeps the
 * result grids of its last run so the page can edit them.
 */
@Slf4j
public class Workspace {

    /** Rows kept per result set. */
    public static final int MAX_ROWS = 10_000;

    private static final String RUNNING = "This tab is running a script. Wait for it to finish, or stop it.";

    private Map<String, Tab> tabs = new ConcurrentHashMap<>();
    private Map<String, GridModel> grids = new ConcurrentHashMap<>();
    private AtomicLong gridCounter = new AtomicLong();
    private BiConsumer<String, Object> events;

    /** The tabs of Redis connections; their result grids are kept here with the others. */
    private final RedisWorkspace redis;

    public Workspace(BiConsumer<String, Object> events) {
        this.events = events;
        this.redis = new RedisWorkspace(events, new RedisWorkspace.Grids() {
            @Override
            public String nextId() {
                return "g" + gridCounter.incrementAndGet();
            }

            @Override
            public void add(GridModel grid) {
                grids.put(grid.getId(), grid);
            }

            @Override
            public void remove(String gridId) {
                grids.remove(gridId);
            }
        });
    }

    @lombok.Data
    @lombok.NoArgsConstructor
    @lombok.AllArgsConstructor
    public static class StatementRange {
        private String text;
        private int from;
        private int to;
    }

    private static final class Tab {
        String id;
        ConnectionProfile connectionObject;
        Connection session;
        String schemaState;
        volatile Statement running;
        volatile boolean cancelled;
        /** One thing at a time on the tab's connection; taken with compareAndSet, since requests arrive on several threads. */
        final AtomicBoolean busy = new AtomicBoolean();
        /** Manual commit mode: statements wait in a transaction until the user commits or rolls back. */
        volatile boolean manual;
        /** Statements that changed something since the last commit or rollback (manual mode only). */
        volatile int pending;
        /** Set when the connection was lost with changes pending: the database has rolled them back. */
        volatile boolean lostTransaction;
        List<String> gridIds = new ArrayList<>();

        Tab(String id, ConnectionProfile connectionObject) {
            this.id = id;
            this.connectionObject = connectionObject;
        }

        /** The tab's own connection, opened on first use and again if it was lost. Blocking: background threads only. */
        synchronized Connection connection() throws SQLException {
            DatabaseConnection databases = DatabaseConnection.getInstance();
            if (session == null || session.isClosed()) {
                boolean lost = session != null && manual && pending > 0;
                session = databases.openSession(connectionObject);
                schemaState = null;
                if (manual) {
                    session.setAutoCommit(false);
                }
                if (lost) {
                    pending = 0;
                    lostTransaction = true;
                }
            }
            // the tree selects its database/schema on the shared connection; follow it unless a USE in this tab came later
            schemaState = databases.copyDefaultSchema(databases.sharedConnection(connectionObject.getId()), session, schemaState);
            return session;
        }

        synchronized void close() {
            if (session != null) {
                if (manual) {
                    // never leave it to the driver whether closing commits or not
                    try {
                        session.rollback();
                        // a database private to its connection hands the tab the shared one, which stays open
                        session.setAutoCommit(true);
                    } catch (SQLException e) {
                        log.debug("Rollback on close failed: {}", e.getMessage());
                    }
                }
                DatabaseConnection.getInstance().closeSession(connectionObject.getId(), session);
                session = null;
            }
        }
    }

    // ------------------------------------------------------------------------------------ tabs

    private Tab tab(String tabId, String connectionId) {
        ConnectionProfile object = DatabaseConnection.getInstance().getProfile(connectionId);
        if (object == null) {
            throw new IllegalStateException("This connection is not open. Connect first.");
        }
        List<Tab> replaced = new ArrayList<>(1);
        Tab tab = tabs.compute(tabId, (id, existing) -> {
            if (existing != null && existing.connectionObject.getId().equals(connectionId)) {
                return existing;
            }
            if (existing != null) {
                replaced.add(existing);
            }
            return new Tab(id, object);
        });
        for (Tab old : replaced) { // the tab moved to another connection
            redis.closeTab(tabId);
            release(old);
        }
        return tab;
    }

    public void closeTab(String tabId) {
        redis.closeTab(tabId);
        Tab tab = tabs.remove(tabId);
        if (tab != null) {
            release(tab);
        }
    }

    private void release(Tab tab) {
        cancel(tab);
        dropGrids(tab);
        Async.run(tab::close);
    }

    /**
     * Closes every tab, rolling back what waits in a transaction: the page that owned them is gone, or the application is
     * ending. The tabs are forgotten at once and nothing here waits for a database (it runs on the UI thread when a page is
     * replaced); the returned future completes when their statements are cancelled and their connections closed.
     */
    public CompletableFuture<Void> closeAllTabs() {
        List<CompletableFuture<Void>> closing = new ArrayList<>(redis.closeAllTabs());
        for (Tab tab : new ArrayList<>(tabs.values())) {
            if (!tabs.remove(tab.id, tab)) {
                continue;
            }
            tab.cancelled = true;
            dropGrids(tab);
            closing.add(CompletableFuture.runAsync(() -> {
                cancel(tab); // a driver may need a round trip to the server for this
                tab.close();
            }, Async::run));
        }
        return CompletableFuture.allOf(closing.toArray(CompletableFuture[]::new));
    }

    /** Called when a connection goes away: its sessions are already closed by DatabaseConnection. */
    public void closeConnection(String connectionId) {
        redis.closeConnection(connectionId);
        for (Tab tab : new ArrayList<>(tabs.values())) {
            if (tab.connectionObject.getId().equals(connectionId)) {
                tabs.remove(tab.id);
                cancel(tab);
                dropGrids(tab);
            }
        }
    }

    private void dropGrids(Tab tab) {
        synchronized (tab.gridIds) {
            tab.gridIds.forEach(grids::remove);
            tab.gridIds.clear();
        }
    }

    public void cancel(String tabId) {
        redis.cancel(tabId);
        Tab tab = tabs.get(tabId);
        if (tab != null) {
            cancel(tab);
        }
    }

    private void cancel(Tab tab) {
        tab.cancelled = true;
        Statement running = tab.running;
        if (running != null) {
            try {
                running.cancel();
            } catch (SQLException | RuntimeException e) {
                log.debug("Cancel failed: {}", e.getMessage());
            }
        }
    }

    public GridModel grid(String gridId) {
        GridModel grid = grids.get(gridId);
        if (grid == null) {
            throw new IllegalStateException("This result is no longer available. Run the query again.");
        }
        return grid;
    }

    /**
     * Makes the result of {@code statement}, which ran on a session that is not the tab's, the tab's result. Changes made in
     * the grid are applied on the tab's own connection, as for any result of the tab.
     */
    public GridModel.Snapshot showResult(String tabId, String connectionId, Statement statement, long millis) throws SQLException {
        Tab tab = tab(tabId, connectionId);
        claim(tab, RUNNING);
        try {
            // a USE or SET the user ran in this tab moves it elsewhere: the rows would not be the ones the tab's SQL means,
            // and Apply, which runs on the tab's session, could write somewhere else than they were read from
            if (!place(tab.connection()).equals(place(statement.getConnection()))) {
                throw new IllegalStateException("This tab uses another schema or database than the connection does, so it "
                        + "cannot be run for an agent. The user can run it.");
            }
            String gridId = "g" + gridCounter.incrementAndGet();
            GridModel grid = new GridModel(gridId, statement, millis, MAX_ROWS, tab.connectionObject);
            dropGrids(tab);
            grids.put(gridId, grid);
            synchronized (tab.gridIds) {
                tab.gridIds.add(gridId);
            }
            return grid.snapshot();
        } finally {
            tab.busy.set(false);
        }
    }

    /** The database and schema unqualified names mean on a session, as far as the driver says. */
    private static List<String> place(Connection session) throws SQLException {
        return Arrays.asList(session.getCatalog(), session.getSchema());
    }

    /** The tab that owns a grid. */
    private Tab tabForGrid(String gridId) throws SQLException {
        for (Tab tab : tabs.values()) {
            synchronized (tab.gridIds) {
                if (tab.gridIds.contains(gridId)) {
                    return tab;
                }
            }
        }
        throw new SQLException("This result is no longer available. Run the query again.");
    }

    /** The tab that owns a grid, for running its changes on the tab's own connection. */
    public Connection connectionForGrid(String gridId) throws SQLException {
        return tabForGrid(gridId).connection();
    }

    // ------------------------------------------------------------------------------------ running

    /** Splits editor text the way a run would, so the page can tell which statement the caret is in. */
    public static List<StatementRange> split(String text, ConnectionProfile connection) {
        List<StatementRange> out = new ArrayList<>();
        for (SqlSplitter.Statement statement : SqlSplitter.split(text, connection.dialect().getSqlSyntax())) {
            out.add(new StatementRange(statement.getText(), statement.getFrom(), statement.getTo()));
        }
        return out;
    }

    /**
     * Starts running the statements on the tab's connection in the background and reports through events:
     * {@code query.started}, one {@code query.result} per result or error, {@code query.finished}.
     */
    public void run(String tabId, String connectionId, String runId, List<StatementRange> statements) {
        ConnectionProfile profile = DatabaseConnection.getInstance().getProfile(connectionId);
        if (profile != null && !profile.type().isJdbc()) {
            redis.run(tabId, profile, runId, statements, MAX_ROWS);
            return;
        }
        Tab tab = tab(tabId, connectionId);
        claim(tab, "This tab is already running a script.");
        tab.cancelled = false;
        dropGrids(tab);

        Async.run(() -> execute(tab, runId, statements));
    }

    private void execute(Tab tab, String runId, List<StatementRange> statements) {
        ConnectionProfile connectionObject = tab.connectionObject;
        String schemaToSelect = null;
        boolean structureChanged = false;
        boolean databasesChanged = false;
        boolean ok = true;
        boolean implicitCommit = false;
        long started = System.currentTimeMillis();
        int[] index = {0};
        // of the statement that is running: whether it answered with rows, and whether it reported changing some
        boolean[] returnedRows = {false};
        boolean[] changedRows = {false};
        Map<String, Integer> positions = new IdentityHashMap<>();
        List<String> texts = new ArrayList<>();
        for (int i = 0; i < statements.size(); i++) {
            String text = statements.get(i).getText();
            positions.put(text, i);
            texts.add(text);
        }

        try {
            events.accept("query.started", Map.of("tabId", tab.id, "runId", runId, "count", statements.size()));
            Connection connection = tab.connection();
            String[] effects = new String[4];

            ok = ScriptRunner.run(connection, texts, MAX_ROWS, new ScriptRunner.Listener() {
                @Override
                public void onStatementStarted(String sql, Statement statement) {
                    tab.running = statement;
                    index[0] = positions.getOrDefault(sql, 0);
                    returnedRows[0] = false;
                    changedRows[0] = false;
                }

                @Override
                public void onResultSet(String sql, Statement statement, long millis) throws SQLException {
                    returnedRows[0] = true;
                    String gridId = "g" + gridCounter.incrementAndGet();
                    GridModel grid = new GridModel(gridId, statement, millis, MAX_ROWS, connectionObject);
                    grids.put(gridId, grid);
                    synchronized (tab.gridIds) {
                        tab.gridIds.add(gridId);
                    }
                    events.accept("query.result", Map.of("tabId", tab.id, "runId", runId, "index", index[0], "sql", sql,
                            "kind", "grid", "grid", grid.snapshot()));
                }

                @Override
                public void onUpdateCount(String sql, long count, long millis) {
                    changedRows[0] |= count > 0;
                    events.accept("query.result", Map.of("tabId", tab.id, "runId", runId, "index", index[0], "sql", sql,
                            "kind", "count", "count", count, "millis", millis));
                }

                @Override
                public void onStatementSucceeded(String sql) {
                    tab.running = null;
                    if (tab.manual) {
                        if (SqlInspector.endsTransaction(sql)) {
                            tab.pending = 0;
                        } else if (SqlInspector.commitsImplicitly(sql, connectionObject.getDbType())) {
                            // MySQL and MariaDB commit by themselves when such a statement runs
                            if (tab.pending > 0) {
                                effects[3] = "implicit";
                            }
                            tab.pending = 0;
                        } else if (changedRows[0] || SqlInspector.mayHaveChanged(sql, returnedRows[0])) {
                            tab.pending++;
                        }
                    }
                    SqlInspector.detectSchemaSwitch(sql, connectionObject.getDbType()).ifPresent(name -> effects[0] = name);
                    if (SqlInspector.changesDatabaseList(sql)) {
                        effects[1] = "databases";
                    } else if (SqlInspector.isDdl(sql)) {
                        effects[2] = "structure";
                    }
                }

                @Override
                public void onError(String sql, SQLException error) {
                    tab.running = null;
                    if (tab.manual && changedRows[0]) { // a procedure can change rows and then fail
                        tab.pending++;
                        changedRows[0] = false;
                    }
                    StatementRange range = statements.get(positions.getOrDefault(sql, 0));
                    String message = tab.cancelled ? "Cancelled by user." : message(error);
                    events.accept("query.result", Map.of("tabId", tab.id, "runId", runId, "index", index[0], "sql", sql,
                            "kind", "error", "message", message, "from", range.getFrom(), "to", range.getTo()));
                }
            });
            implicitCommit = effects[3] != null;
            schemaToSelect = effects[0];
            databasesChanged = effects[1] != null;
            structureChanged = effects[2] != null;
        } catch (SQLException e) {
            ok = false;
            events.accept("query.result", Map.of("tabId", tab.id, "runId", runId, "index", 0, "sql", "",
                    "kind", "error", "message", "Could not open a connection: " + message(e), "from", 0, "to", 0));
        } catch (RuntimeException e) {
            ok = false;
            log.error("Script failed unexpectedly", e);
            events.accept("query.result", Map.of("tabId", tab.id, "runId", runId, "index", 0, "sql", "",
                    "kind", "error", "message", "Execution failed: " + e, "from", 0, "to", 0));
        } finally {
            tab.running = null;
            tab.busy.set(false);
        }

        Map<String, Object> done = new java.util.HashMap<>();
        done.put("tabId", tab.id);
        done.put("runId", runId);
        done.put("ok", ok);
        done.put("millis", System.currentTimeMillis() - started);
        done.put("connectionId", connectionObject.getId());
        done.put("schema", schemaToSelect);
        done.put("databasesChanged", databasesChanged);
        done.put("structureChanged", structureChanged);
        done.put("manual", tab.manual);
        done.put("pending", tab.pending);
        done.put("implicitCommit", implicitCommit);
        done.put("lostTransaction", tab.lostTransaction);
        tab.lostTransaction = false;
        events.accept("query.finished", done);
    }

    static String message(SQLException error) {
        String text = error.getMessage() == null ? error.toString() : error.getMessage();
        return text.strip();
    }

    /**
     * The execution plan of one statement, asked on the tab's own connection (so it sees the tab's USE/SET state). With
     * {@code analyze} the statement really runs, inside a transaction that is rolled back. Blocking; the tab counts as busy
     * meanwhile, and {@link #cancel(String)} stops it.
     */
    public Plan explain(String tabId, String connectionId, String sql, boolean analyze) throws SQLException {
        Tab tab = tab(tabId, connectionId);
        claim(tab, "This tab is already running a script.");
        tab.cancelled = false;
        try {
            Connection connection = tab.connection();
            return Explainer.explain(connection, tab.connectionObject.getDbType(), sql, analyze, statement -> tab.running = statement);
        } catch (SQLException e) {
            if (tab.cancelled) {
                throw new SQLException("Cancelled by user.", e);
            }
            throw e;
        } finally {
            tab.running = null;
            tab.busy.set(false);
        }
    }

    /**
     * Applies a grid's pending changes on the connection of the tab that owns it. In a tab in manual commit mode they join
     * the open transaction instead of being committed. Blocking.
     */
    public GridModel.Snapshot applyGrid(String gridId) throws SQLException {
        GridModel grid = grid(gridId);
        if (grid instanceof RedisGridModel values) {
            return redis.apply(values, MAX_ROWS);
        }
        Tab tab = tabForGrid(gridId);
        GridModel.Pending before = grid.pending();
        GridModel.Snapshot snapshot = grid.apply(tab.connection());
        if (tab.manual) {
            tab.pending += before.getUpdates() + before.getInserts() + before.getDeletes();
            events.accept("query.transaction", transactionState(tab));
        }
        return snapshot;
    }

    // ------------------------------------------------------------------------------------ transactions

    private static Map<String, Object> transactionState(Tab tab) {
        Map<String, Object> out = new java.util.HashMap<>();
        out.put("tabId", tab.id);
        out.put("manual", tab.manual);
        out.put("pending", tab.pending);
        return out;
    }

    /**
     * Switches a tab between auto-commit and manual commit mode. Leaving manual mode with changes pending needs to be told
     * what to do with them: {@code pendingAction} is "commit" or "rollback".
     */
    public Map<String, Object> setTransactionMode(String tabId, String connectionId, boolean manual, String pendingAction) throws SQLException {
        Tab tab = tab(tabId, connectionId);
        claim(tab, RUNNING);
        try {
            Connection connection = tab.connection();
            if (manual && !tab.manual) {
                connection.setAutoCommit(false);
            } else if (!manual && tab.manual) {
                if (tab.pending > 0 && pendingAction.isEmpty()) {
                    throw new IllegalStateException("Commit or roll back the open transaction first.");
                }
                if (pendingAction.equals("commit")) {
                    connection.commit();
                } else {
                    connection.rollback();
                }
                tab.pending = 0;
                connection.setAutoCommit(true);
            }
            tab.manual = manual;
            return transactionState(tab);
        } finally {
            tab.busy.set(false);
        }
    }

    /** Commits or rolls back what a manual-mode tab has pending. */
    public Map<String, Object> finishTransaction(String tabId, String connectionId, boolean commit) throws SQLException {
        Tab tab = tab(tabId, connectionId);
        claim(tab, RUNNING);
        try {
            if (tab.manual) {
                Connection connection = tab.connection();
                if (commit) {
                    connection.commit();
                } else {
                    connection.rollback();
                }
                tab.pending = 0;
            }
            return transactionState(tab);
        } finally {
            tab.busy.set(false);
        }
    }

    private static void claim(Tab tab, String refusal) {
        if (!tab.busy.compareAndSet(false, true)) {
            throw new IllegalStateException(refusal);
        }
    }
}
