package io.github.b077as.queryexe.agent;

import io.github.b077as.jolt.mcp.McpToolException;

import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * What an agent's statement may be, checked on its text before it reaches the database. This is one of two layers: the database
 * also runs it in a session that cannot write (see {@link AgentDatabase}). Engines where the database cannot be made to enforce
 * that (SQL Server, H2) do not run agent statements at all.
 *
 * <p>No semicolon is accepted anywhere, not even inside quoted text. JDBC drivers cut a text at semicolons with rules of their
 * own, and a second statement could end the read-only transaction; without a semicolon there is no second statement, whatever
 * the driver thinks of the quoting.
 */
final class AgentSql {

    private static final Map<String, Set<String>> FIRST_WORDS = Map.of(
            "PostgreSQL", Set.of("SELECT", "WITH", "SHOW", "VALUES", "TABLE"),
            "MySQL", Set.of("SELECT", "WITH", "SHOW", "DESCRIBE", "DESC", "VALUES", "TABLE"),
            "MariaDB", Set.of("SELECT", "WITH", "SHOW", "DESCRIBE", "DESC", "VALUES"),
            "SQLite", Set.of("SELECT", "WITH", "VALUES"));

    /*
     * Functions and clauses that reach outside the transaction (the server's files, other sessions, other servers). A read-only
     * transaction does not stop these. The list is a second fence, not the wall: an account that must not do them should not be
     * allowed to by the database.
     */
    private static final Map<String, Pattern> FORBIDDEN = Map.of(
            "PostgreSQL", words("dblink\\w*", "lo_export", "lo_import", "pg_read_\\w+", "pg_ls_\\w+", "pg_stat_file",
                    "pg_terminate_backend", "pg_cancel_backend", "pg_reload_conf", "pg_rotate_logfile", "pg_promote"),
            "MySQL", words("outfile", "dumpfile", "load_file"),
            "MariaDB", words("outfile", "dumpfile", "load_file"),
            "SQLite", words("load_extension"));

    private AgentSql() {
    }

    /** Whether agents can run statements on this engine at all. */
    static boolean canRun(String dbType) {
        return FIRST_WORDS.containsKey(dbType);
    }

    /**
     * The statement to run: {@code sql} without trailing semicolons.
     *
     * @throws McpToolException saying what is not allowed, in words the agent can act on
     */
    static String check(String dbType, String sql) {
        Set<String> allowed = FIRST_WORDS.get(dbType);
        if (allowed == null) {
            throw new McpToolException("QueryExe cannot guarantee read-only statements on " + dbType
                    + ", so agents cannot run SQL there. The schema tools and open_in_editor work.");
        }
        String text = sql.strip();
        while (text.endsWith(";")) {
            text = text.substring(0, text.length() - 1).stripTrailing();
        }
        if (text.isEmpty()) {
            throw new McpToolException("The statement is empty.");
        }
        if (text.indexOf(';') >= 0) {
            throw new McpToolException("Send one statement, without semicolons, also inside quoted text (use "
                    + (dbType.equals("PostgreSQL") ? "chr(59)" : dbType.equals("SQLite") ? "char(59)" : "CHAR(59)") + " for one).");
        }
        boolean mysql = dbType.equals("MySQL") || dbType.equals("MariaDB");
        // MySQL and MariaDB run what is inside /*! */ and /*M! */
        if (mysql && (text.contains("/*!") || text.toUpperCase(Locale.ROOT).contains("/*M!"))) {
            throw new McpToolException("Executable comments (/*! ... */) are not allowed.");
        }
        String word = firstWord(text, mysql);
        if (!allowed.contains(word)) {
            throw new McpToolException("Only statements that read are allowed: they start with "
                    + String.join(", ", allowed.stream().sorted().toList()) + "."
                    + (word.equals("EXPLAIN") ? " For a plan use the explain tool." : ""));
        }
        refuseForbidden(dbType, text);
        return text;
    }

    /** Functions and clauses no agent statement may use, read or change. */
    static void refuseForbidden(String dbType, String text) {
        var forbidden = FORBIDDEN.get(dbType).matcher(text);
        if (forbidden.find()) {
            throw new McpToolException("'" + forbidden.group() + "' is not allowed for agents.");
        }
    }

    /** The first keyword, past comments and opening parentheses; empty when the text does not start with one. */
    private static String firstWord(String sql, boolean mysql) {
        int i = 0;
        int length = sql.length();
        while (i < length) {
            char c = sql.charAt(i);
            if (Character.isWhitespace(c) || c == '(') {
                i++;
            } else if (sql.startsWith("--", i) && (!mysql || i + 2 >= length || Character.isWhitespace(sql.charAt(i + 2)))
                    || mysql && c == '#') {
                int end = sql.indexOf('\n', i);
                i = end < 0 ? length : end + 1;
            } else if (sql.startsWith("/*", i)) {
                int end = sql.indexOf("*/", i + 2);
                i = end < 0 ? length : end + 2;
            } else {
                break;
            }
        }
        int start = i;
        while (i < length && (Character.isLetterOrDigit(sql.charAt(i)) || sql.charAt(i) == '_')) {
            i++;
        }
        return sql.substring(start, i).toUpperCase(Locale.ROOT);
    }

    private static Pattern words(String... words) {
        return Pattern.compile("(?<![A-Za-z0-9_])(?:" + String.join("|", words) + ")(?![A-Za-z0-9_])", Pattern.CASE_INSENSITIVE);
    }
}
