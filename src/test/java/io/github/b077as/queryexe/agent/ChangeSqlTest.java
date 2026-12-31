package io.github.b077as.queryexe.agent;

import io.github.b077as.jolt.mcp.McpToolException;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ChangeSqlTest {

    private static ChangeSql.Change of(String sql) {
        return ChangeSql.of("PostgreSQL", ChangeSql.check("PostgreSQL", sql));
    }

    private static void refused(String dbType, String sql) {
        assertThrows(McpToolException.class, () -> ChangeSql.check(dbType, sql), sql);
    }

    @Test
    void takesOneStatementThatChangesAndNothingElse() {
        assertEquals("delete from t", ChangeSql.check("PostgreSQL", "  delete from t ;; "));
        ChangeSql.check("SQLite", "insert into t values (1)");
        ChangeSql.check("MySQL", "-- fix\ndrop table t");
        refused("PostgreSQL", "select * from t");
        refused("PostgreSQL", "commit");
        refused("PostgreSQL", "set session characteristics as transaction read write");
        refused("PostgreSQL", "delete from t; drop table u");
        refused("PostgreSQL", "insert into t select pg_terminate_backend(1)");
        refused("MySQL", "delete from t /*! where 0 */");
        refused("SQLServer", "delete from t");
        refused("PostgreSQL", "");
        refused("PostgreSQL", "delete from t " + " ".repeat(ChangeSql.MAX_LENGTH) + "where id = 1");
    }

    @Test
    void refusesWhatTheUserCouldNotSee() {
        refused("PostgreSQL", "delete from t where name = 'a\u202Eb'");
        refused("PostgreSQL", "delete from t\u200B where id = 1");
        refused("PostgreSQL", "delete from t -- keep\u2028 where id = 1");
        refused("PostgreSQL", "delete from t\u0000");
        ChangeSql.check("PostgreSQL", "update t\r\n\tset a = 'éè'");
    }

    @Test
    void knowsWhatCanBeCounted() {
        ChangeSql.Change one = of("delete from orders where total < 10");
        assertEquals("orders", one.table());
        assertEquals("total < 10", one.where());
        assertFalse(one.drastic());
        assertEquals("Deletes 1 row from orders", one.summary(1L));

        ChangeSql.Change all = of("DELETE FROM public.\"Old Orders\"");
        assertEquals("public.\"Old Orders\"", all.table());
        assertNull(all.where());
        assertTrue(all.drastic());
        assertEquals("Deletes every row of public.\"Old Orders\" (3 rows)", all.summary(3L));

        // words inside a text, a comment or parentheses are not the statement's own
        assertNull(of("update t set note = 'where limit from'").where());
        assertNull(of("delete from t -- where id = 1").where());
        assertNull(of("delete from t /* where id = 1 */").where());
        assertNull(of("update t set n = (select max(n) from u where u.id = 1)").where());
        assertEquals("id in (select id from u)", of("delete from t where id in (select id from u)").where());
        assertNull(of("update t set a = $$ where 1 $$").where());
        assertEquals("Changes 2 rows of t", of("update t set a = 1 where b").summary(2L));
    }

    @Test
    void saysSoWhenItCannotBeCounted() {
        for (String sql : new String[] {
                "delete from t as x where x.id = 1", "delete from t using u where t.id = u.id", "delete from only t",
                "update t set a = u.a from u where t.id = u.id", "update t x set a = 1", "delete from t where id = 1 returning id",
                "delete from t where current of c", "insert into t values (1)", "with x as (select 1) delete from t"}) {
            assertFalse(of(sql).countable(), sql);
        }
        assertFalse(ChangeSql.of("MySQL", "delete from t order by id limit 1").countable());
        assertFalse(ChangeSql.of("MySQL", "update ignore t set a = 1").countable());
        assertEquals("Deletes rows; how many is not known before it runs", of("delete from only t").summary(null));
        assertTrue(of("truncate t").drastic());
        assertTrue(of("drop table t").drastic());
        assertFalse(of("insert into t values (1)").drastic());
    }
}
