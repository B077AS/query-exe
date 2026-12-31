package io.github.b077as.queryexe.agent;

import io.github.b077as.jolt.mcp.McpCall;
import io.github.b077as.jolt.mcp.McpClient;
import io.github.b077as.jolt.mcp.McpToolException;
import io.github.b077as.queryexe.connection.ConnectionProfile;
import io.github.b077as.queryexe.connection.DatabaseConnection;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * What an agent can and cannot do to a real database. SQLite always runs; the servers run when
 * {@code QUERYEXE_TEST_SERVERS=1} and these listen (throw-away containers):
 * PostgreSQL on 55432 (postgres/test), MySQL on 53306 and MariaDB on 53307 (root/test, database app).
 */
class AgentDatabaseTest {

    @TempDir
    Path folder;

    private final AgentDatabase database = new AgentDatabase(profile -> {
    });
    private ConnectionProfile profile;
    private Connection owner;

    @AfterEach
    void close() throws SQLException {
        if (profile != null) {
            DatabaseConnection.getInstance().close(profile.getId());
        }
        if (owner != null) {
            owner.close();
        }
    }

    private void open(String dbType, String url, String user, String password) throws SQLException {
        profile = ConnectionProfile.custom(UUID.randomUUID().toString(), dbType + " test", dbType, url, user, password, null);
        owner = DriverManager.getConnection(url, user, password);
    }

    private void execute(String... statements) throws SQLException {
        try (Statement statement = owner.createStatement()) {
            for (String sql : statements) {
                statement.execute(sql);
            }
        }
    }

    private long count(String sql) throws SQLException {
        try (Statement statement = owner.createStatement(); ResultSet rs = statement.executeQuery(sql)) {
            rs.next();
            return rs.getLong(1);
        }
    }

    private Map<String, Object> query(String sql) throws Exception {
        return database.query(new Call(), profile, sql, null, null);
    }

    private String refused(String sql) {
        return assertThrows(McpToolException.class, () -> query(sql), sql).getMessage();
    }

    // ------------------------------------------------------------------------------------ SQLite

    @Test
    void sqlite() throws Exception {
        String url = "jdbc:sqlite:" + folder.resolve("agent.db");
        open("SQLite", url, null, "");
        execute("create table parent (id integer primary key, name text)",
                "create table child (id integer primary key, parent_id integer references parent(id), data blob)",
                "create view names as select name from parent",
                "insert into parent values (1, 'one'), (2, 'two'), (3, '" + "x".repeat(2000) + "')",
                "insert into child values (1, 1, x'010203')");

        common("main", "parent");
        assertEquals("(binary, 3 bytes)", ((List<?>) ((List<?>) query("select data from child").get("rows")).get(0)).get(0));
        refused("with a as (select 1) delete from parent");
        refused("with a as (select 1) insert into parent values (9, 'nine')");
        assertEquals(3, count("select count(*) from parent"));
    }

    // ------------------------------------------------------------------------------------ servers

    @Test
    @EnabledIfEnvironmentVariable(named = "QUERYEXE_TEST_SERVERS", matches = "1")
    void postgres() throws Exception {
        open("PostgreSQL", "jdbc:postgresql://127.0.0.1:55432/postgres", "postgres", "test");
        execute("drop view if exists names", "drop table if exists child", "drop table if exists parent", "drop sequence if exists s",
                "create table parent (id int primary key, name text)",
                "create table child (id int primary key, parent_id int references parent(id), data bytea)",
                "create view names as select name from parent", "create sequence s",
                "insert into parent values (1, 'one'), (2, 'two'), (3, repeat('x', 2000))",
                "insert into child values (1, 1, '\\x010203')",
                "create or replace function writes() returns int language sql as 'insert into parent values (99, ''w'') returning id'");

        common("public", "parent");
        refused("with gone as (delete from parent returning *) select * from gone");
        refused("select writes()");
        refused("select * into stolen from parent");
        assertTrue(refused("select nextval('s')").contains("read-only"));
        refused("select set_config('transaction_read_only', 'off', true), writes()");
        assertEquals(3, count("select count(*) from parent"));
        assertEquals(0, count("select count(*) from pg_tables where tablename = 'stolen'"));

        // a lock taken by an agent's statement goes with its session
        query("select pg_advisory_lock(4242)");
        assertEquals(1, count("select case when pg_try_advisory_lock(4242) then 1 else 0 end"));

        // and a statement that runs long stops when the call is cancelled
        Call call = new Call();
        Thread.ofVirtual().start(() -> {
            pause(1_000);
            call.cancel();
        });
        long started = System.nanoTime();
        assertThrows(McpToolException.class, () -> database.query(call, profile, "select pg_sleep(30)", null, null));
        assertTrue(System.nanoTime() - started < 10_000_000_000L, "cancelled, not waited out");
    }

    @Test
    @EnabledIfEnvironmentVariable(named = "QUERYEXE_TEST_SERVERS", matches = "1")
    void mysql() throws Exception {
        mysqlFamily("MySQL", "jdbc:mysql://127.0.0.1:53306/app?allowPublicKeyRetrieval=true&useSSL=false&allowMultiQueries=true");
    }

    @Test
    @EnabledIfEnvironmentVariable(named = "QUERYEXE_TEST_SERVERS", matches = "1")
    void mariadb() throws Exception {
        mysqlFamily("MariaDB", "jdbc:mariadb://127.0.0.1:53307/app?sslMode=disable&allowMultiQueries=true");
    }

    private void mysqlFamily(String dbType, String url) throws Exception {
        open(dbType, url, "root", "test");
        execute("drop view if exists names", "drop table if exists child", "drop table if exists parent", "drop function if exists writes",
                "set global log_bin_trust_function_creators = 1",
                "create table parent (id int primary key, name text)",
                "create table child (id int primary key, parent_id int, data blob, foreign key (parent_id) references parent(id))",
                "create view names as select name from parent",
                "insert into parent values (1, 'one'), (2, 'two'), (3, repeat('x', 2000))",
                "insert into child values (1, 1, x'010203')",
                "create function writes() returns int modifies sql data begin insert into parent values (99, 'w'); return 1; end");

        common("app", "parent");
        refused("with a as (select 1) delete from parent");
        refused("with a as (select 1) update parent set name = 'gone'");
        refused("select writes()");
        refused("select 1; delete from parent"); // the URL above would let the driver run both
        assertEquals(3, count("select count(*) from parent"));
        assertEquals(1, count("select count(*) from parent where name = 'one'"));

        // a lock taken by an agent's statement goes with its session
        query("select get_lock('agent', 0)");
        assertEquals(1, count("select get_lock('agent', 5)"));
        count("select release_lock('agent')");
    }

    // ------------------------------------------------------------------------------------ every engine

    /** What works the same everywhere; the tables are made by the caller. */
    private void common(String schema, String table) throws Exception {
        assertTrue(database.schemas(new Call(), profile).contains(schema));

        Map<String, Object> tables = database.tables(new Call(), profile, null);
        assertEquals(schema, tables.get("schema"));
        assertTrue(((List<?>) tables.get("tables")).contains(table), tables.toString());
        assertTrue(((List<?>) tables.get("views")).contains("names"), tables.toString());

        Map<String, Object> child = database.describe(new Call(), profile, null, "child");
        assertEquals(3, ((List<?>) child.get("columns")).size(), child.toString());
        assertEquals("parent", String.valueOf(((Map<?, ?>) ((List<?>) child.get("foreignKeys")).get(0)).get("references"))
                .replaceFirst("^.*\\.", ""));
        assertThrows(McpToolException.class,
                () -> database.describe(new Call(), profile, null, "child; drop table parent"));
        assertThrows(McpToolException.class, () -> database.tables(new Call(), profile, "no' or '1'='1"));

        Map<String, Object> all = query("select id, name from parent order by id");
        assertEquals(List.of("id", "name"), all.get("columns"));
        List<?> rows = (List<?>) all.get("rows");
        assertEquals(3, rows.size());
        assertEquals("one", ((List<?>) rows.get(0)).get(1));
        assertEquals(1, ((Number) ((List<?>) rows.get(0)).get(0)).intValue());
        assertTrue(String.valueOf(((List<?>) rows.get(2)).get(1)).endsWith("(2000 characters)"));

        Map<String, Object> first = database.query(new Call(), profile, "select * from parent order by id", schema, 1);
        assertEquals(1, ((List<?>) first.get("rows")).size());
        assertTrue(first.containsKey("truncated"));

        assertTrue(!String.valueOf(database.explain(new Call(), profile, "select * from parent where id = 1", null).get("plan")).isBlank());
        assertThrows(McpToolException.class, () -> database.explain(new Call(), profile, "delete from parent", null));

        for (String write : new String[] {"delete from parent", "drop table child", "update parent set name = 'x'"}) {
            refused(write);
        }
        assertTrue(refused("select nothing_like_this from parent").startsWith("The database refused:"));
    }

    private static void pause(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    /** A call nobody cancels unless the test does. */
    static final class Call implements McpCall {
        private final List<Runnable> actions = new CopyOnWriteArrayList<>();
        private volatile boolean cancelled;

        void cancel() {
            cancelled = true;
            actions.forEach(Runnable::run);
        }

        @Override
        public String tool() {
            return "test";
        }

        @Override
        public McpClient client() {
            return new McpClient(1, "test", "1", Instant.now());
        }

        @Override
        public boolean isCancelled() {
            return cancelled;
        }

        @Override
        public void onCancel(Runnable action) {
            actions.add(action);
        }
    }
}
