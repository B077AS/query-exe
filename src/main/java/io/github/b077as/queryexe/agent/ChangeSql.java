package io.github.b077as.queryexe.agent;

import io.github.b077as.jolt.mcp.McpToolException;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * A statement an agent wants the user to let through: what it may be, and what it will do as far as its text tells. The user
 * reads the whole statement before it runs, so the text is also refused when it could look like something else than it is.
 */
final class ChangeSql {

    static final int MAX_LENGTH = 20_000;

    private static final Set<String> FIRST_WORDS = Set.of(
            "INSERT", "UPDATE", "DELETE", "MERGE", "REPLACE", "CREATE", "ALTER", "DROP", "TRUNCATE", "RENAME", "WITH");

    /** What ends the simple forms whose rows can be counted beforehand. */
    private static final Set<String> NOT_COUNTABLE = Set.of("USING", "JOIN", "FROM", "RETURNING", "ORDER", "LIMIT", "OUTPUT");

    /**
     * @param verb  the first word
     * @param table the table of a DELETE or UPDATE of the simple form, else null: its rows cannot be counted beforehand
     * @param where the condition of that statement, null when it has none
     */
    record Change(String verb, String table, String where) {

        boolean countable() {
            return table != null;
        }

        /** Whether it takes away more than a chosen set of rows. */
        boolean drastic() {
            return verb.equals("DROP") || verb.equals("TRUNCATE") || verb.equals("ALTER") || countable() && where == null;
        }

        /** One sentence for the person deciding. {@code rows} is null when it is not known. */
        String summary(Long rows) {
            String many = rows == null ? null : rows == 1 ? "1 row" : rows + " rows";
            if (countable()) {
                boolean delete = verb.equals("DELETE");
                if (where == null) {
                    return (delete ? "Deletes every row of " : "Changes every row of ") + table + (many == null ? "" : " (" + many + ")");
                }
                if (many != null) {
                    return delete ? "Deletes " + many + " from " + table : "Changes " + many + " of " + table;
                }
                return (delete ? "Deletes rows from " : "Changes rows of ") + table + "; how many is not known";
            }
            return switch (verb) {
                case "DELETE" -> "Deletes rows; how many is not known before it runs";
                case "UPDATE" -> "Changes rows; how many is not known before it runs";
                case "INSERT" -> "Adds rows";
                case "DROP" -> "Removes something from the database for good";
                case "TRUNCATE" -> "Empties a table for good";
                case "CREATE", "ALTER", "RENAME" -> "Changes the structure of the database";
                default -> "Changes data; how much is not known before it runs";
            };
        }
    }

    private ChangeSql() {
    }

    /** The statement to show and run: {@code sql} without trailing semicolons. */
    static String check(String dbType, String sql) {
        if (!AgentSql.canRun(dbType)) {
            throw new McpToolException("Agents cannot run statements on " + dbType + ". Use open_in_editor.");
        }
        String text = sql.strip();
        while (text.endsWith(";")) {
            text = text.substring(0, text.length() - 1).stripTrailing();
        }
        if (text.isEmpty()) {
            throw new McpToolException("The statement is empty.");
        }
        if (text.length() > MAX_LENGTH) {
            throw new McpToolException("The statement is too long for the user to review (the limit is " + MAX_LENGTH
                    + " characters). Use open_in_editor.");
        }
        if (text.indexOf(';') >= 0) {
            throw new McpToolException("Send one statement, without semicolons, also inside quoted text.");
        }
        text.codePoints().forEach(c -> {
            int type = Character.getType(c);
            if (c != '\n' && c != '\r' && c != '\t' && (Character.isISOControl(c) || type == Character.FORMAT
                    || type == Character.LINE_SEPARATOR || type == Character.PARAGRAPH_SEPARATOR)) {
                throw new McpToolException("The statement holds a character that cannot be seen (U+"
                        + String.format("%04X", c) + "), so the user could not review it.");
            }
        });
        boolean mysql = isMysql(dbType);
        if (mysql && (text.contains("/*!") || text.toUpperCase(Locale.ROOT).contains("/*M!"))) {
            throw new McpToolException("Executable comments (/*! ... */) are not allowed.");
        }
        List<Token> tokens = tokens(text, mysql);
        String word = tokens.isEmpty() ? "" : tokens.get(0).word();
        if (!FIRST_WORDS.contains(word)) {
            throw new McpToolException("run_statement is for statements that change data or structure: they start with "
                    + String.join(", ", FIRST_WORDS.stream().sorted().toList()) + ". To read use run_query.");
        }
        AgentSql.refuseForbidden(dbType, text);
        return text;
    }

    /** What a checked statement does. */
    static Change of(String dbType, String sql) {
        List<Token> tokens = tokens(sql, isMysql(dbType));
        String verb = tokens.get(0).word();
        boolean delete = verb.equals("DELETE");
        if (!delete && !verb.equals("UPDATE")) {
            return new Change(verb, null, null);
        }
        Change unknown = new Change(verb, null, null);
        int i = 1;
        if (delete) {
            if (tokens.size() < 3 || !tokens.get(1).word().equals("FROM")) {
                return unknown;
            }
            i = 2;
        }
        // a name: word or quoted, with dots
        if (i >= tokens.size() || !tokens.get(i).name()) {
            return unknown;
        }
        int from = tokens.get(i).start();
        int to = tokens.get(i).end();
        i++;
        while (i + 1 < tokens.size() && tokens.get(i).text().equals(".") && tokens.get(i + 1).name()) {
            to = tokens.get(i + 1).end();
            i += 2;
        }
        String table = sql.substring(from, to);
        if (!delete) {
            if (i >= tokens.size() || !tokens.get(i).word().equals("SET")) {
                return unknown; // an alias, a join or a modifier stands between
            }
        } else if (i < tokens.size() && !tokens.get(i).word().equals("WHERE")) {
            return unknown;
        }
        String where = null;
        for (; i < tokens.size(); i++) {
            Token token = tokens.get(i);
            if (token.depth() > 0) {
                continue;
            }
            if (NOT_COUNTABLE.contains(token.word())) {
                return unknown;
            }
            if (where == null && token.word().equals("WHERE")) {
                where = sql.substring(token.end()).strip();
                if (where.isEmpty() || where.toUpperCase(Locale.ROOT).startsWith("CURRENT ")) {
                    return unknown;
                }
            }
        }
        return new Change(verb, table, where);
    }

    private static boolean isMysql(String dbType) {
        return dbType.equals("MySQL") || dbType.equals("MariaDB");
    }

    // ------------------------------------------------------------------------------------ reading the text

    /** @param depth how many parentheses are open around it */
    private record Token(String text, int start, int end, int depth) {

        /** The keyword it may be, or "" for anything quoted or punctuation. */
        String word() {
            return Character.isLetter(text.charAt(0)) ? text.toUpperCase(Locale.ROOT) : "";
        }

        boolean name() {
            char c = text.charAt(0);
            return Character.isLetter(c) || c == '_' || c == '"' || c == '`' || c == '[';
        }
    }

    /** Words, quoted things and punctuation, past white space and comments. */
    private static List<Token> tokens(String sql, boolean mysql) {
        List<Token> out = new ArrayList<>();
        int i = 0;
        int depth = 0;
        int length = sql.length();
        while (i < length) {
            char c = sql.charAt(i);
            int start = i;
            if (Character.isWhitespace(c)) {
                i++;
                continue;
            }
            if (sql.startsWith("--", i) && (!mysql || i + 2 >= length || Character.isWhitespace(sql.charAt(i + 2)))
                    || mysql && c == '#') {
                int end = sql.indexOf('\n', i);
                i = end < 0 ? length : end + 1;
                continue;
            }
            if (sql.startsWith("/*", i)) {
                int end = sql.indexOf("*/", i + 2);
                i = end < 0 ? length : end + 2;
                continue;
            }
            if (c == '\'' || c == '"' || c == '`' || c == '[') {
                char close = c == '[' ? ']' : c;
                // MySQL takes a backslash as an escape in strings; PostgreSQL in E'...'
                boolean escapes = c != '[' && c != '`' && (mysql || i > 0 && (sql.charAt(i - 1) == 'e' || sql.charAt(i - 1) == 'E'));
                i++;
                while (i < length) {
                    if (escapes && sql.charAt(i) == '\\') {
                        i += 2;
                    } else if (sql.charAt(i) != close) {
                        i++;
                    } else if (i + 1 < length && sql.charAt(i + 1) == close) {
                        i += 2;
                    } else {
                        i++;
                        break;
                    }
                }
                i = Math.min(i, length);
            } else if (c == '$' && dollarQuoted(sql, i) > i) {
                i = dollarQuoted(sql, i);
            } else if (Character.isLetterOrDigit(c) || c == '_') {
                while (i < length && (Character.isLetterOrDigit(sql.charAt(i)) || sql.charAt(i) == '_' || sql.charAt(i) == '$')) {
                    i++;
                }
            } else {
                i++;
                if (c == ')') {
                    depth = Math.max(0, depth - 1);
                }
            }
            out.add(new Token(sql.substring(start, i), start, i, depth));
            if (c == '(') {
                depth++;
            }
        }
        return out;
    }

    /** Where a $tag$...$tag$ string starting at {@code i} ends, or {@code i} when none starts there. */
    private static int dollarQuoted(String sql, int i) {
        int end = sql.indexOf('$', i + 1);
        if (end < 0 || !sql.substring(i + 1, end).matches("([A-Za-z_][A-Za-z0-9_]*)?")) {
            return i;
        }
        String tag = sql.substring(i, end + 1);
        int close = sql.indexOf(tag, end + 1);
        return close < 0 ? sql.length() : close + tag.length();
    }
}
