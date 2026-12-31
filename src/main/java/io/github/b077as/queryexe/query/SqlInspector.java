package io.github.b077as.queryexe.query;

import java.util.Locale;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import io.github.b077as.queryexe.connection.ConnectionTypes;

import lombok.experimental.UtilityClass;

/**
 * Looks at a single, already split statement to tell what it did to the session or the schema, so the UI can
 * follow along (selected database in the tree, structure refresh). Pure text analysis, no database access.
 */
@UtilityClass
public class SqlInspector {

    private static final Pattern LEADING_TRIVIA = Pattern.compile("\\A(?:\\s+|--[^\\n]*(?:\\n|\\z)|/\\*.*?\\*/)*", Pattern.DOTALL);

    private static final String NAME = "(`[^`]+`|\\[[^\\]]+\\]|\"[^\"]+\"|'[^']+'|[^\\s;,]+)";

    private static final Pattern USE = Pattern.compile("^USE\\s+" + NAME + "\\s*;?\\s*$", Pattern.CASE_INSENSITIVE);
    private static final Pattern H2_SET_SCHEMA = Pattern.compile("^SET\\s+SCHEMA\\s+" + NAME + "\\s*;?\\s*$", Pattern.CASE_INSENSITIVE);
    private static final Pattern PG_SEARCH_PATH = Pattern.compile(
            "^SET\\s+(?:SESSION\\s+|LOCAL\\s+)?SEARCH_PATH\\s*(?:TO|=)\\s*(.+?)\\s*;?\\s*$", Pattern.CASE_INSENSITIVE | Pattern.DOTALL);
    private static final Pattern PG_SET_SCHEMA = Pattern.compile("^SET\\s+(?:SESSION\\s+|LOCAL\\s+)?SCHEMA\\s+" + NAME + "\\s*;?\\s*$", Pattern.CASE_INSENSITIVE);
    private static final Pattern DDL = Pattern.compile("^(CREATE|DROP|ALTER|RENAME)\\b", Pattern.CASE_INSENSITIVE);
    /** COMMIT / ROLLBACK / END typed by hand (but not ROLLBACK TO SAVEPOINT, which leaves the transaction open). */
    private static final Pattern TRANSACTION_END = Pattern.compile("^(?:COMMIT|END|ROLLBACK(?!\\s+(?:WORK\\s+)?TO\\b))\\b", Pattern.CASE_INSENSITIVE);
    private static final Pattern STRUCTURAL = Pattern.compile(
            "^(?:CREATE|DROP)\\s+(?:OR\\s+REPLACE\\s+)?(?:DATABASE|SCHEMA)\\b", Pattern.CASE_INSENSITIVE);

    private static final Pattern FIRST_WORD = Pattern.compile("^[A-Za-z]+");
    /** Their row count is the truth: an UPDATE that reports 0 changed nothing. */
    private static final Set<String> ROW_CHANGES = Set.of("INSERT", "UPDATE", "DELETE", "MERGE", "REPLACE", "UPSERT");
    /** Session settings, transaction control, cursors and questions: nothing for a commit to make permanent. */
    private static final Set<String> NO_CHANGES = Set.of("SET", "USE", "SHOW", "RESET", "BEGIN", "START", "COMMIT", "ROLLBACK",
            "END", "ABORT", "SAVEPOINT", "RELEASE", "EXPLAIN", "DESCRIBE", "DESC", "ANALYZE", "LOCK", "DECLARE", "FETCH", "MOVE",
            "CLOSE", "DISCARD", "PREPARE", "DEALLOCATE", "LISTEN", "UNLISTEN");
    /** May write and answer with rows (RETURNING, OUTPUT, a procedure). */
    private static final Set<String> WRITES_WITH_ROWS = Set.of("INSERT", "UPDATE", "DELETE", "MERGE", "REPLACE", "UPSERT",
            "CALL", "EXEC", "EXECUTE", "DO");
    private static final Pattern ROW_CHANGE_WORD = Pattern.compile("\\b(?:INSERT|UPDATE|DELETE|MERGE)\\b", Pattern.CASE_INSENSITIVE);
    private static final Pattern ANALYZE_WORD = Pattern.compile("\\bANALY[SZ]E\\b", Pattern.CASE_INSENSITIVE);
    /** What makes MySQL and MariaDB commit the open transaction by themselves. TEMPORARY tables are the exception. */
    private static final Pattern MYSQL_COMMITS = Pattern.compile("^(?:"
            + "(?:CREATE|DROP)\\s++(?!(?:OR\\s+REPLACE\\s+)?TEMPORARY\\b)"
            + "|(?:ALTER|RENAME|TRUNCATE|GRANT|REVOKE|INSTALL|UNINSTALL|OPTIMIZE|REPAIR|BEGIN)\\b"
            + "|(?:ANALYZE|CHECK)\\s+(?:(?:NO_WRITE_TO_BINLOG|LOCAL)\\s+)?TABLE\\b"
            + "|START\\s+TRANSACTION\\b|LOCK\\s+TABLES\\b|SET\\s+PASSWORD\\b)", Pattern.CASE_INSENSITIVE);

    /**
     * Whether a statement that succeeded without reporting a changed row may still have changed data, so that a tab in
     * manual commit mode has something to commit. It leans towards yes: a Commit button with nothing behind it does no
     * harm, a disabled one loses the change. A function that writes, called from a plain SELECT, is not seen.
     *
     * @param returnedRows whether the statement answered with a result set
     */
    public static boolean mayHaveChanged(String sql, boolean returnedRows) {
        String statement = stripLeadingTrivia(sql);
        Matcher first = FIRST_WORD.matcher(statement);
        String word = first.find() ? first.group().toUpperCase(Locale.ROOT) : "";
        if (!returnedRows) {
            return !ROW_CHANGES.contains(word) && !NO_CHANGES.contains(word);
        }
        return switch (word) {
            case "WITH" -> ROW_CHANGE_WORD.matcher(statement).find();
            // EXPLAIN ANALYZE runs what it explains
            case "EXPLAIN" -> ANALYZE_WORD.matcher(statement).find() && ROW_CHANGE_WORD.matcher(statement).find();
            default -> WRITES_WITH_ROWS.contains(word);
        };
    }

    /**
     * Whether running this statement ends the open transaction on that engine, committing what was pending.
     *
     * @param dbType one of {@link ConnectionTypes}'s names
     */
    public static boolean commitsImplicitly(String sql, String dbType) {
        boolean mysql = ConnectionTypes.MySQL.toString().equals(dbType) || ConnectionTypes.MariaDB.toString().equals(dbType);
        return mysql && MYSQL_COMMITS.matcher(stripLeadingTrivia(sql)).find();
    }

    /**
     * The database/schema a successfully run statement made current for the session, if it was such a command.
     *
     * @param dbType one of {@link ConnectionTypes}'s names, as stored in {@code ConnectionProfile.getDbType()}
     */
    public static Optional<String> detectSchemaSwitch(String sql, String dbType) {
        String statement = stripLeadingTrivia(sql);

        if (dbType.equals(ConnectionTypes.PostgreSQL.toString())) {
            Matcher searchPath = PG_SEARCH_PATH.matcher(statement);
            if (searchPath.matches()) {
                return firstSearchPathSchema(searchPath.group(1));
            }
            Matcher setSchema = PG_SET_SCHEMA.matcher(statement);
            return setSchema.matches() ? Optional.of(unquote(setSchema.group(1))) : Optional.empty();
        }

        if (dbType.equals(ConnectionTypes.H2.toString())) {
            Matcher setSchema = H2_SET_SCHEMA.matcher(statement);
            return setSchema.matches() ? Optional.of(unquote(setSchema.group(1))) : Optional.empty();
        }

        if (dbType.equals(ConnectionTypes.SQLite.toString())) {
            return Optional.empty();
        }

        Matcher use = USE.matcher(statement);
        return use.matches() ? Optional.of(unquote(use.group(1))) : Optional.empty();
    }

    /**
     * The schema that name resolution will try first for a PostgreSQL {@code search_path} value such as
     * {@code "$user", public}: the first entry that isn't the {@code $user} placeholder.
     */
    public static Optional<String> firstSearchPathSchema(String searchPath) {
        if (searchPath == null) {
            return Optional.empty();
        }
        for (String entry : searchPath.split(",")) {
            String name = unquote(entry.trim());
            if (!name.isEmpty() && !name.startsWith("$")) {
                return Optional.of(name);
            }
        }
        return Optional.empty();
    }

    /** CREATE / DROP / ALTER / RENAME: the schema's table list may have changed. */
    public static boolean isDdl(String sql) {
        return DDL.matcher(stripLeadingTrivia(sql)).find();
    }

    /** The statement ends the open transaction itself. */
    public static boolean endsTransaction(String sql) {
        return TRANSACTION_END.matcher(stripLeadingTrivia(sql)).find();
    }

    /** CREATE / DROP of a whole database or schema: the tree's top level changed. */
    public static boolean changesDatabaseList(String sql) {
        return STRUCTURAL.matcher(stripLeadingTrivia(sql)).find();
    }

    static String stripLeadingTrivia(String sql) {
        if (sql == null) {
            return "";
        }
        Matcher trivia = LEADING_TRIVIA.matcher(sql);
        return (trivia.find() ? sql.substring(trivia.end()) : sql).strip();
    }

    private static String unquote(String name) {
        String trimmed = name.strip();
        if (trimmed.length() >= 2) {
            char first = trimmed.charAt(0);
            char last = trimmed.charAt(trimmed.length() - 1);
            boolean quoted = (first == '`' && last == '`') || (first == '"' && last == '"')
                    || (first == '\'' && last == '\'') || (first == '[' && last == ']');
            if (quoted) {
                return trimmed.substring(1, trimmed.length() - 1);
            }
        }
        return trimmed;
    }

}
