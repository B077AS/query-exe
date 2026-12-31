package io.github.b077as.queryexe.query;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/** What a manual-commit tab treats as something to commit, and what ends the transaction by itself. */
class SqlInspectorPendingTest {

    @ParameterizedTest
    @ValueSource(strings = {"TRUNCATE TABLE t", "truncate t", "GRANT SELECT ON t TO bob", "REVOKE SELECT ON t FROM bob",
            "COMMENT ON TABLE t IS 'x'", "CALL tidy()", "DO $$ BEGIN DELETE FROM t; END $$", "SELECT * INTO copy FROM t",
            "WITH old AS (DELETE FROM t RETURNING *) INSERT INTO log SELECT * FROM old", "-- note\n/* more */ truncate t",
            "NOTIFY jobs", "PRAGMA user_version = 3", "CREATE TABLE t(a int)"})
    void changesEvenWithoutARowCount(String sql) {
        assertTrue(SqlInspector.mayHaveChanged(sql, false), sql);
    }

    @ParameterizedTest
    @ValueSource(strings = {"UPDATE t SET a = 1 WHERE false", "DELETE FROM t WHERE false", "INSERT INTO t SELECT 1 WHERE false",
            "MERGE INTO t USING s ON t.a = s.a WHEN MATCHED THEN DELETE", "SET search_path TO app", "USE app", "BEGIN",
            "SAVEPOINT a", "ROLLBACK TO SAVEPOINT a", "ANALYZE t"})
    void changesNothingWithoutARowCount(String sql) {
        assertFalse(SqlInspector.mayHaveChanged(sql, false), sql);
    }

    @ParameterizedTest
    @ValueSource(strings = {"INSERT INTO t VALUES (1) RETURNING id", "update t set a = 1 returning *", "DELETE FROM t OUTPUT deleted.*",
            "CALL report()", "EXEC sp_cleanup", "WITH d AS (DELETE FROM t RETURNING *) SELECT * FROM d",
            "EXPLAIN ANALYZE DELETE FROM t", "EXPLAIN (ANALYZE, BUFFERS) UPDATE t SET a = 1"})
    void writesWhileAnsweringRows(String sql) {
        assertTrue(SqlInspector.mayHaveChanged(sql, true), sql);
    }

    @ParameterizedTest
    @ValueSource(strings = {"SELECT * FROM t", "(SELECT 1) UNION (SELECT 2)", "WITH x AS (SELECT 1) SELECT * FROM x", "SHOW TABLES",
            "EXPLAIN DELETE FROM t", "EXPLAIN ANALYZE SELECT 1", "DESCRIBE t"})
    void onlyReads(String sql) {
        assertFalse(SqlInspector.mayHaveChanged(sql, true), sql);
    }

    @ParameterizedTest
    @ValueSource(strings = {"CREATE TABLE t(a int)", "drop table t", "ALTER TABLE t ADD b int", "RENAME TABLE a TO b",
            "TRUNCATE TABLE t", "GRANT SELECT ON t TO bob", "OPTIMIZE TABLE t", "ANALYZE LOCAL TABLE t", "LOCK TABLES t WRITE",
            "START TRANSACTION", "BEGIN", "CREATE OR REPLACE VIEW v AS SELECT 1"})
    void mysqlCommitsByItself(String sql) {
        assertTrue(SqlInspector.commitsImplicitly(sql, "MySQL"), sql);
        assertTrue(SqlInspector.commitsImplicitly(sql, "MariaDB"), sql);
        assertFalse(SqlInspector.commitsImplicitly(sql, "PostgreSQL"), sql);
    }

    @ParameterizedTest
    @ValueSource(strings = {"CREATE TEMPORARY TABLE t(a int)", "CREATE  TEMPORARY TABLE t(a int)", "DROP TEMPORARY TABLE t",
            "CREATE OR REPLACE TEMPORARY TABLE t(a int)", "INSERT INTO t VALUES (1)", "SET autocommit = 0", "ANALYZE SELECT 1"})
    void mysqlKeepsTheTransactionOpen(String sql) {
        assertFalse(SqlInspector.commitsImplicitly(sql, "MySQL"), sql);
    }
}
