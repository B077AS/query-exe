package io.github.b077as.queryexe.agent;

import io.github.b077as.jolt.mcp.McpCall;
import io.github.b077as.jolt.mcp.McpToolException;
import io.github.b077as.queryexe.connection.ConnectionProfile;
import io.github.b077as.queryexe.connection.ConnectionTypes;
import io.github.b077as.queryexe.connection.DatabaseConnection;
import io.github.b077as.queryexe.engine.SchemaReader;
import io.github.b077as.queryexe.query.explain.Explainer;
import io.github.b077as.queryexe.schema.ColumnData;
import io.github.b077as.queryexe.schema.ForeignKeyData;
import io.github.b077as.queryexe.schema.IndexData;
import lombok.extern.slf4j.Slf4j;

import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Types;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Consumer;

/**
 * The databases as agents see them: every call gets a session of its own that is told to be read-only, runs inside a transaction
 * that is always rolled back, and is closed afterwards, so nothing a statement does to the session (locks, variables, settings)
 * outlives it. Answers are kept small. One call at a time per connection.
 */
@Slf4j
final class AgentDatabase {

    static final int DEFAULT_ROWS = 100;
    static final int MAX_ROWS = 1_000;
    static final int QUERY_SECONDS = 30;
    /** A statement the user let through may take longer than a question. */
    static final int CHANGE_SECONDS = 600;
    static final int CELL_CHARS = 1_000;
    /** Roughly how much of a result is sent; rows past it are left out. */
    static final int ANSWER_CHARS = 60_000;
    private static final int MAX_NAMES = 2_000;

    private final Map<String, ReentrantLock> turns = new ConcurrentHashMap<>();
    private final Consumer<ConnectionProfile> connected;

    /** @param connected told when a call opened a connection that was not open, so the user can be shown it */
    AgentDatabase(Consumer<ConnectionProfile> connected) {
        this.connected = connected;
    }

    private interface Work<T> {
        T run(Connection session, SchemaReader reader) throws Exception;
    }

    // ------------------------------------------------------------------------------------ what agents ask

    List<String> schemas(McpCall call, ConnectionProfile profile) throws Exception {
        return read(call, profile, (session, reader) -> containers(reader));
    }

    Map<String, Object> tables(McpCall call, ConnectionProfile profile, String schema) throws Exception {
        return read(call, profile, (session, reader) -> {
            String container = container(reader, schema);
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("schema", container);
            List<String> tables = reader.getTablesForDatabase(container);
            out.put("tables", capped(tables, out));
            List<String> views = views(reader, container);
            if (!views.isEmpty()) {
                out.put("views", capped(views, out));
            }
            return out;
        });
    }

    Map<String, Object> describe(McpCall call, ConnectionProfile profile, String schema, String table) throws Exception {
        return read(call, profile, (session, reader) -> {
            String container = container(reader, schema);
            // only a name the database itself lists goes into the readers, some of which build SQL from it
            List<String> names = new ArrayList<>(reader.getTablesForDatabase(container));
            names.addAll(views(reader, container));
            String found = match(names, table);
            if (found == null) {
                throw new McpToolException("There is no table '" + table + "' in " + container + ". Use list_tables.");
            }
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("schema", container);
            out.put("table", found);
            List<Map<String, Object>> columns = new ArrayList<>();
            for (ColumnData column : reader.getColumnsForTable(container, found)) {
                Map<String, Object> c = new LinkedHashMap<>();
                c.put("name", column.getColumnName());
                c.put("type", column.getDataType());
                c.put("nullable", !column.isNotNull());
                if (column.isPrimaryKey()) {
                    c.put("primaryKey", true);
                }
                if (column.isAutoIncrement()) {
                    c.put("autoIncrement", true);
                }
                columns.add(c);
            }
            out.put("columns", columns);
            List<Map<String, Object>> keys = new ArrayList<>();
            for (ForeignKeyData key : reader.extractForeignKeys(container, found).values()) {
                Map<String, Object> k = new LinkedHashMap<>();
                k.put("columns", key.allLocalColumns());
                String target = key.getReferenceSchema() == null || key.getReferenceSchema().isBlank()
                        ? key.getReferenceTable() : key.getReferenceSchema() + "." + key.getReferenceTable();
                k.put("references", target);
                k.put("referencedColumns", key.allReferenceColumns());
                keys.add(k);
            }
            if (!keys.isEmpty()) {
                out.put("foreignKeys", keys);
            }
            try {
                List<Map<String, Object>> indexes = new ArrayList<>();
                for (IndexData index : reader.getIndexes(container, found)) {
                    Map<String, Object> i = new LinkedHashMap<>();
                    i.put("name", index.getName());
                    i.put("columns", index.getColumns());
                    if (index.isUnique()) {
                        i.put("unique", true);
                    }
                    indexes.add(i);
                }
                if (!indexes.isEmpty()) {
                    out.put("indexes", indexes);
                }
            } catch (SQLException e) {
                log.debug("No indexes for {}: {}", found, e.getMessage()); // some views
            }
            return out;
        });
    }

    Map<String, Object> query(McpCall call, ConnectionProfile profile, String sql, String schema, Integer maxRows) throws Exception {
        String statement = AgentSql.check(profile.getDbType(), sql);
        int limit = maxRows == null ? DEFAULT_ROWS : Math.clamp(maxRows, 1, MAX_ROWS);
        return read(call, profile, (session, reader) -> {
            if (schema != null) {
                reader.useDatabase(existing(reader, schema));
            }
            try (Statement jdbc = session.createStatement()) {
                jdbc.setQueryTimeout(QUERY_SECONDS);
                jdbc.setMaxRows(limit + 1);
                jdbc.setFetchSize(Math.min(limit + 1, 200));
                call.onCancel(() -> cancel(jdbc));
                if (!jdbc.execute(statement)) {
                    throw new McpToolException("The statement returned no rows.");
                }
                try (ResultSet rs = jdbc.getResultSet()) {
                    return rows(rs, limit);
                }
            }
        });
    }

    Map<String, Object> explain(McpCall call, ConnectionProfile profile, String sql, String schema) throws Exception {
        String statement = AgentSql.check(profile.getDbType(), sql);
        return read(call, profile, (session, reader) -> {
            if (schema != null) {
                reader.useDatabase(existing(reader, schema));
            }
            var plan = Explainer.explain(session, profile.getDbType(), statement, false,
                    jdbc -> {
                        if (jdbc != null) {
                            call.onCancel(() -> cancel(jdbc));
                        }
                    });
            String raw = plan.getRaw() == null ? "" : plan.getRaw();
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("plan", raw.length() > ANSWER_CHARS ? raw.substring(0, ANSWER_CHARS) : raw);
            if (raw.length() > ANSWER_CHARS) {
                out.put("truncated", true);
            }
            return out;
        });
    }

    // ------------------------------------------------------------------------------------ for the window

    /** What becomes of a tab's statement: its result goes into the tab's own grid. */
    interface Show<T> {
        T show(Statement statement, long millis) throws SQLException;
    }

    /** Runs a statement that reads, as read-only as any other query of an agent, and hands the result over to be kept. */
    <T> T show(McpCall call, ConnectionProfile profile, String sql, int maxRows, Show<T> show) throws Exception {
        String statement = AgentSql.check(profile.getDbType(), sql);
        return read(call, profile, (session, reader) -> {
            use(reader, profile, session, null);
            try (Statement jdbc = session.createStatement()) {
                jdbc.setQueryTimeout(QUERY_SECONDS);
                jdbc.setMaxRows(maxRows);
                jdbc.setFetchSize(500);
                call.onCancel(() -> cancel(jdbc));
                long started = System.currentTimeMillis();
                if (!jdbc.execute(statement)) {
                    throw new McpToolException("The statement returned no rows.");
                }
                return show.show(jdbc, System.currentTimeMillis() - started);
            }
        });
    }

    // ------------------------------------------------------------------------------------ changes

    /** Opens the connection, or says why it cannot be: before the user is asked about a statement on it. */
    void reach(McpCall call, ConnectionProfile profile) throws Exception {
        read(call, profile, (session, reader) -> null);
    }

    /** How many rows of {@code table} the condition picks, asked read-only; null when the database does not say. */
    Long count(McpCall call, ConnectionProfile profile, String schema, String table, String where) throws Exception {
        return read(call, profile, (session, reader) -> {
            use(reader, profile, session, schema);
            try (Statement jdbc = session.createStatement()) {
                jdbc.setQueryTimeout(QUERY_SECONDS);
                call.onCancel(() -> cancel(jdbc));
                try (ResultSet rs = jdbc.executeQuery("SELECT COUNT(*) FROM " + table + (where == null ? "" : " WHERE " + where))) {
                    return rs.next() ? rs.getLong(1) : null;
                }
            } catch (SQLException e) {
                log.debug("Could not count beforehand: {}", e.getMessage());
                return null;
            }
        });
    }

    /**
     * Runs a statement the user allowed, on a session of its own, and commits it. When the user was told a number of rows and the
     * statement reaches another one, it is rolled back: what runs is what was allowed.
     *
     * @return the rows the database says it touched, -1 when it says none
     */
    long change(McpCall call, ConnectionProfile profile, String schema, String statement, Long expected) throws Exception {
        ReentrantLock turn = turns.computeIfAbsent(profile.getId(), id -> new ReentrantLock(true));
        turn.lockInterruptibly();
        try {
            DatabaseConnection databases = DatabaseConnection.getInstance();
            connect(databases, profile);
            Connection session = databases.openSession(profile);
            if (session == databases.sharedConnection(profile.getId())) {
                throw new McpToolException("Agents cannot change this in-memory database.");
            }
            boolean committed = false;
            try {
                use(profile.type().reader(session, profile), profile, session, schema);
                session.setAutoCommit(false);
                try (Statement jdbc = session.createStatement()) {
                    jdbc.setQueryTimeout(CHANGE_SECONDS);
                    call.onCancel(() -> cancel(jdbc));
                    jdbc.execute(statement);
                    long touched = jdbc.getUpdateCount();
                    if (expected != null && touched != expected) {
                        throw new McpToolException("It would now touch " + touched + " rows instead of the " + expected
                                + " the user was told, so nothing was changed. Call run_statement again to ask anew.");
                    }
                    call.throwIfCancelled();
                    session.commit();
                    committed = true;
                    return touched;
                }
            } catch (SQLException e) {
                throw new McpToolException("The database refused: " + e.getMessage());
            } finally {
                if (!committed) {
                    rollback(session);
                }
                databases.closeSession(profile.getId(), session);
            }
        } finally {
            turn.unlock();
        }
    }

    // ------------------------------------------------------------------------------------ the session

    private <T> T read(McpCall call, ConnectionProfile profile, Work<T> work) throws Exception {
        if (!profile.type().isJdbc()) {
            throw new McpToolException("Agents cannot use Redis connections yet.");
        }
        ReentrantLock turn = turns.computeIfAbsent(profile.getId(), id -> new ReentrantLock(true));
        turn.lockInterruptibly();
        try {
            DatabaseConnection databases = DatabaseConnection.getInstance();
            connect(databases, profile);
            Connection session = databases.openSession(profile);
            if (session == databases.sharedConnection(profile.getId())) {
                // an unnamed in-memory database: there is no second session to restrict
                throw new McpToolException("This in-memory database cannot be read by agents.");
            }
            try {
                restrict(session, profile.type());
                session.setAutoCommit(false);
                try {
                    return work.run(session, profile.type().reader(session, profile));
                } finally {
                    rollback(session);
                }
            } catch (SQLException e) {
                if (call.isCancelled()) {
                    throw new McpToolException("cancelled");
                }
                // what the database says about a statement (a syntax error, an unknown column) is what the agent needs to fix it
                throw new McpToolException("The database refused: " + e.getMessage());
            } finally {
                databases.closeSession(profile.getId(), session);
            }
        } finally {
            turn.unlock();
        }
    }

    private void connect(DatabaseConnection databases, ConnectionProfile profile) {
        if (databases.hasConnection(profile.getId())) {
            return;
        }
        if (profile.getPassword() == null && profile.type() != ConnectionTypes.SQLite) {
            throw new McpToolException("'" + profile.getConnectionName()
                    + "' is not open and its password is not saved: the user has to connect to it in QueryExe first.");
        }
        try {
            databases.initialize(profile);
        } catch (SQLException e) {
            // may name the host and the user: the log has it, the agent does not need it
            log.warn("Could not connect for an agent: {}", e.getMessage());
            throw new McpToolException("Could not connect to '" + profile.getConnectionName()
                    + "'. The user can try to connect in QueryExe to see why.");
        }
        connected.accept(profile);
    }

    /** Tells the database that this session does not write. */
    private static void restrict(Connection session, ConnectionTypes type) throws SQLException {
        String command = switch (type) {
            case PostgreSQL -> "SET SESSION CHARACTERISTICS AS TRANSACTION READ ONLY";
            case MySQL, MariaDB -> "SET SESSION TRANSACTION READ ONLY";
            case SQLite -> "PRAGMA query_only = ON";
            default -> null; // schema reading only, see AgentSql
        };
        if (command != null) {
            try (Statement statement = session.createStatement()) {
                statement.execute(command);
            }
        }
    }

    private static void rollback(Connection session) {
        try {
            session.rollback();
        } catch (SQLException e) {
            log.debug("Could not roll back an agent's session: {}", e.getMessage()); // it is closed next
        }
    }

    private static void cancel(Statement statement) {
        try {
            statement.cancel();
        } catch (SQLException e) {
            log.debug("Could not cancel an agent's statement: {}", e.getMessage());
        }
    }

    // ------------------------------------------------------------------------------------ names

    /** Names without a schema mean what they mean in the user's own tabs, unless the agent named one. */
    private static void use(SchemaReader reader, ConnectionProfile profile, Connection session, String schema) throws SQLException {
        DatabaseConnection databases = DatabaseConnection.getInstance();
        databases.copyDefaultSchema(databases.sharedConnection(profile.getId()), session, null);
        if (schema != null) {
            reader.useDatabase(existing(reader, schema));
        }
    }

    private static List<String> containers(SchemaReader reader) {
        return reader.listContainers(reader.getProfile().getDatabaseName());
    }

    /** The schema the agent named, or else the one the connection is configured for. */
    private static String container(SchemaReader reader, String asked) throws SQLException {
        if (asked != null) {
            return existing(reader, asked);
        }
        List<String> all = containers(reader);
        String current = reader.selectInitialContainer(reader.getProfile().getDatabaseName());
        if (current == null || current.isBlank()) {
            current = reader.currentContainer();
        }
        String found = current == null ? null : match(all, current);
        if (found != null) {
            return found;
        }
        if (all.size() == 1) {
            return all.get(0);
        }
        throw new McpToolException("Say which schema, one of: " + String.join(", ", all.stream().limit(50).toList()));
    }

    private static String existing(SchemaReader reader, String asked) {
        String found = match(containers(reader), asked);
        if (found == null) {
            throw new McpToolException("There is no schema '" + asked + "'. Use list_schemas.");
        }
        return found;
    }

    /** The name as the database spells it: an exact match, or else the only one that differs in case. */
    private static String match(List<String> names, String asked) {
        if (names.contains(asked)) {
            return asked;
        }
        List<String> close = names.stream().filter(name -> name.equalsIgnoreCase(asked)).toList();
        return close.size() == 1 ? close.get(0) : null;
    }

    private static List<String> views(SchemaReader reader, String container) {
        List<String> views = new ArrayList<>();
        Map<String, List<String>> objects = reader.getSchemaObjects(container);
        if (objects != null) {
            views.addAll(objects.getOrDefault("Views", List.of()));
            views.addAll(objects.getOrDefault("Materialized views", List.of()));
        }
        return views;
    }

    private static List<String> capped(List<String> names, Map<String, Object> out) {
        if (names.size() <= MAX_NAMES) {
            return names;
        }
        out.put("truncated", true);
        return names.subList(0, MAX_NAMES);
    }

    // ------------------------------------------------------------------------------------ rows

    private static Map<String, Object> rows(ResultSet rs, int limit) throws SQLException {
        ResultSetMetaData meta = rs.getMetaData();
        int count = meta.getColumnCount();
        List<String> columns = new ArrayList<>(count);
        for (int i = 1; i <= count; i++) {
            columns.add(meta.getColumnLabel(i));
        }
        List<List<Object>> rows = new ArrayList<>();
        int size = 0;
        boolean more = false;
        while (rs.next()) {
            if (rows.size() == limit || size > ANSWER_CHARS) {
                more = true;
                break;
            }
            List<Object> row = new ArrayList<>(count);
            for (int i = 1; i <= count; i++) {
                Object value = cell(rs, i, meta);
                size += value instanceof String text ? text.length() + 3 : 8;
                row.add(value);
            }
            rows.add(row);
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("columns", columns);
        out.put("rows", rows);
        if (more) {
            out.put("truncated", "only the first " + rows.size() + " rows; narrow the query or aggregate to see the rest");
        }
        return out;
    }

    private static Object cell(ResultSet rs, int column, ResultSetMetaData meta) throws SQLException {
        switch (meta.getColumnType(column)) {
            case Types.BINARY, Types.VARBINARY, Types.LONGVARBINARY, Types.BLOB -> {
                byte[] bytes = rs.getBytes(column);
                return bytes == null ? null : "(binary, " + bytes.length + " bytes)";
            }
            case Types.TINYINT, Types.SMALLINT, Types.INTEGER, Types.BIGINT -> {
                if (rs.getObject(column) instanceof Number number) {
                    return number;
                }
            }
            case Types.REAL, Types.FLOAT, Types.DOUBLE, Types.NUMERIC, Types.DECIMAL -> {
                Object value = rs.getObject(column);
                // infinity and NaN have no JSON form: they go as text, below
                if (value instanceof java.math.BigDecimal || value instanceof Number number && Double.isFinite(number.doubleValue())) {
                    return value;
                }
            }
            case Types.BOOLEAN, Types.BIT -> {
                if ("bool".equalsIgnoreCase(meta.getColumnTypeName(column))) {
                    boolean value = rs.getBoolean(column);
                    return rs.wasNull() ? null : value;
                }
            }
            default -> {
            }
        }
        String text = rs.getString(column);
        if (text == null || text.length() <= CELL_CHARS) {
            return text;
        }
        return text.substring(0, CELL_CHARS) + "... (" + text.length() + " characters)";
    }
}
