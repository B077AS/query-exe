package io.github.b077as.queryexe.agent;

import io.github.b077as.jolt.mcp.McpToolException;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;

class AgentSqlTest {

    private static void refused(String dbType, String sql) {
        assertThrows(McpToolException.class, () -> AgentSql.check(dbType, sql), dbType + ": " + sql);
    }

    private static void accepted(String dbType, String sql) {
        assertDoesNotThrow(() -> AgentSql.check(dbType, sql), dbType + ": " + sql);
    }

    @Test
    void takesOneReadingStatement() {
        assertEquals("select 1", AgentSql.check("PostgreSQL", "  select 1 ;; "));
        accepted("PostgreSQL", "-- a comment\n/* and another */ (SELECT 1) UNION (SELECT 2)");
        accepted("PostgreSQL", "with a as (select 1) select * from a");
        accepted("MySQL", "# comment\nSHOW TABLES");
        accepted("MariaDB", "describe orders");
        accepted("SQLite", "select * from t where name = 'created_at'");
    }

    @Test
    void refusesASecondStatementEvenWhereASemicolonWouldBeInText() {
        refused("PostgreSQL", "select 1; drop table t");
        refused("PostgreSQL", "select 1; commit; drop table t");
        refused("PostgreSQL", "select ';'");
        refused("MySQL", "select 1 /* ; */");
        refused("SQLite", "select 1;\ndelete from t");
    }

    @Test
    void refusesStatementsThatDoNotStartByReading() {
        for (String sql : new String[] {"insert into t values (1)", "update t set a = 1", "delete from t", "drop table t",
                "create table t (a int)", "set transaction read write", "commit", "rollback", "begin", "call p()", "copy t to '/tmp/x'",
                "explain analyze delete from t", "/* select */ delete from t", "-- select\ndelete from t", "do $$ begin end $$", ""}) {
            refused("PostgreSQL", sql);
        }
        refused("SQLite", "pragma journal_mode = delete");
        refused("SQLite", "attach database 'x' as x");
        refused("MySQL", "--x\nselect 1"); // not a comment there
    }

    @Test
    void refusesWhatReachesOutsideTheTransaction() {
        refused("PostgreSQL", "select dblink_exec('dbname=x', 'drop table t')");
        refused("PostgreSQL", "select lo_export(1, '/tmp/x')");
        refused("PostgreSQL", "select pg_terminate_backend(1)");
        refused("MySQL", "select * from t into outfile '/tmp/x'");
        refused("MySQL", "select * from t into/**/dumpfile '/tmp/x'");
        refused("MariaDB", "select load_file('/etc/passwd')");
        refused("MySQL", "select 1 /*! , sleep(10) */");
        refused("MariaDB", "/*M! set @a = 1 */ select 1");
        refused("SQLite", "select load_extension('x')");
        accepted("MySQL", "select outfile_name from t");
    }

    @Test
    void runsNothingWhereTheDatabaseCannotEnforceIt() {
        refused("SQLServer", "select 1");
        refused("H2", "select 1");
        refused("Redis", "GET a");
        assertFalse(AgentSql.canRun("SQLServer"));
        assertFalse(AgentSql.canRun("H2"));
    }
}
