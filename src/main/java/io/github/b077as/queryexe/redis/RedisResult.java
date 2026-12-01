package io.github.b077as.queryexe.redis;

import java.nio.charset.StandardCharsets;
import java.sql.Types;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

import lombok.Getter;

/** A reply laid out as a table, according to what the command is known to return. */
@Getter
public class RedisResult {

    /** Commands whose single string is a value worth a cell (and the value viewer), not just a line of output. */
    private static final Set<String> VALUES = Set.of("GET", "GETRANGE", "GETDEL", "GETEX", "HGET", "LINDEX", "ECHO", "JSON.GET", "DUMP");

    public record Column(String name, String type, int sqlType) {
    }

    private final List<Column> columns = new ArrayList<>();
    /** Cells as the server sent them: {@code byte[]}, {@code Long}, a list, a {@code String} made here, or null. */
    private final List<Object[]> rows = new ArrayList<>();
    /** What the result is of, usually the key; shown under the grid. */
    private String label;
    private boolean truncated;
    /** Set instead of a table for replies that are one short line, such as OK or a count. */
    private String message;

    public static RedisResult of(List<byte[]> arguments, Object reply, int maxRows) {
        String command = word(arguments, 0);
        RedisResult result = new RedisResult();
        result.label = arguments.size() > 1 ? RedisCommands.quote(arguments.get(1)) : command;

        if (reply instanceof byte[] bytes && command.equals("INFO")) {
            result.info(new String(bytes, StandardCharsets.UTF_8));
        } else if (reply instanceof byte[] bytes) {
            if (VALUES.contains(command) || bytes.length > 200 || contains(bytes, (byte) '\n')) {
                result.columns("value", "string");
                result.rows.add(new Object[]{bytes});
            } else {
                String text = RedisCommands.text(bytes);
                result.message = text == null ? RedisCommands.print(bytes).strip() : text;
            }
        } else if (reply instanceof List<?> list) {
            result.table(command, arguments, list);
        } else {
            result.message = RedisCommands.print(reply).strip();
        }
        if (maxRows > 0 && result.rows.size() > maxRows) {
            result.rows.subList(maxRows, result.rows.size()).clear();
            result.truncated = true;
        }
        return result;
    }

    private void table(String command, List<byte[]> arguments, List<?> list) {
        boolean withScores = arguments.stream().skip(2).anyMatch(a -> new String(a, StandardCharsets.UTF_8).equalsIgnoreCase("WITHSCORES"));
        switch (command) {
            case "HGETALL" -> pairs(list, new Column("field", "string", Types.VARCHAR), new Column("value", "string", Types.VARCHAR));
            case "CONFIG" -> pairs(list, new Column("parameter", "string", Types.VARCHAR), new Column("value", "string", Types.VARCHAR));
            case "ZRANGE", "ZREVRANGE", "ZRANGEBYSCORE", "ZREVRANGEBYSCORE", "ZUNION", "ZINTER", "ZDIFF" -> {
                if (withScores) {
                    scores(list);
                } else {
                    single("member", list);
                }
            }
            case "ZPOPMIN", "ZPOPMAX" -> scores(list);
            case "SMEMBERS", "SINTER", "SUNION", "SDIFF" -> single("member", list);
            case "KEYS" -> single("key", list);
            case "HKEYS" -> single("field", list);
            case "HVALS" -> single("value", list);
            case "LRANGE" -> indexed(arguments, list);
            case "XRANGE", "XREVRANGE" -> stream(list);
            case "HMGET" -> requested("field", arguments, 2, list);
            case "MGET" -> requested("key", arguments, 1, list);
            case "SCAN", "SSCAN", "HSCAN", "ZSCAN" -> scan(command, list);
            default -> single("value", list);
        }
    }

    private void columns(String name, String type) {
        columns.add(new Column(name, type, Types.VARCHAR));
    }

    private void single(String name, List<?> list) {
        columns(name, "string");
        list.forEach(value -> rows.add(new Object[]{value}));
    }

    private void pairs(List<?> list, Column first, Column second) {
        columns.add(first);
        columns.add(second);
        for (int i = 0; i + 1 < list.size(); i += 2) {
            rows.add(new Object[]{list.get(i), list.get(i + 1)});
        }
    }

    private void scores(List<?> list) {
        pairs(list, new Column("member", "string", Types.VARCHAR), new Column("score", "double", Types.DOUBLE));
    }

    private void indexed(List<byte[]> arguments, List<?> list) {
        columns.add(new Column("index", "integer", Types.BIGINT));
        columns("element", "string");
        long start = 0;
        if (arguments.size() > 2) {
            try {
                // a start counted from the end stays negative, which is how Redis addresses those elements too
                start = Long.parseLong(new String(arguments.get(2), StandardCharsets.UTF_8));
            } catch (NumberFormatException e) {
                start = 0;
            }
        }
        for (int i = 0; i < list.size(); i++) {
            rows.add(new Object[]{start + i, list.get(i)});
        }
    }

    private void stream(List<?> entries) {
        // entries may carry different fields: one column for each, in the order they first appear
        Map<String, Integer> fields = new LinkedHashMap<>();
        List<Map<Integer, Object>> values = new ArrayList<>();
        List<Object> ids = new ArrayList<>();
        for (Object entry : entries) {
            if (!(entry instanceof List<?> parts) || parts.size() != 2) {
                continue;
            }
            Map<Integer, Object> row = new LinkedHashMap<>();
            if (parts.get(1) instanceof List<?> pairs) {
                for (int i = 0; i + 1 < pairs.size(); i += 2) {
                    String field = pairs.get(i) instanceof byte[] b ? new String(b, StandardCharsets.UTF_8) : String.valueOf(pairs.get(i));
                    row.put(fields.computeIfAbsent(field, f -> fields.size()), pairs.get(i + 1));
                }
            }
            ids.add(parts.get(0));
            values.add(row);
        }
        columns("id", "stream id");
        fields.keySet().forEach(field -> columns(field, "string"));
        for (int i = 0; i < ids.size(); i++) {
            Object[] row = new Object[fields.size() + 1];
            row[0] = ids.get(i);
            values.get(i).forEach((column, value) -> row[column + 1] = value);
            rows.add(row);
        }
    }

    private void requested(String name, List<byte[]> arguments, int from, List<?> list) {
        columns(name, "string");
        columns("value", "string");
        for (int i = 0; i < list.size() && from + i < arguments.size(); i++) {
            rows.add(new Object[]{arguments.get(from + i), list.get(i)});
        }
    }

    private void scan(String command, List<?> reply) {
        if (reply.size() != 2 || !(reply.get(0) instanceof byte[] cursor) || !(reply.get(1) instanceof List<?> found)) {
            single("value", reply);
            return;
        }
        switch (command) {
            case "HSCAN" -> pairs(found, new Column("field", "string", Types.VARCHAR), new Column("value", "string", Types.VARCHAR));
            case "ZSCAN" -> scores(found);
            case "SSCAN" -> single("member", found);
            default -> single("key", found);
        }
        String next = new String(cursor, StandardCharsets.UTF_8);
        label = next.equals("0") ? "scan complete" : "next cursor " + next;
    }

    private void info(String text) {
        columns("section", "string");
        columns("property", "string");
        columns("value", "string");
        String section = "";
        for (String line : text.split("\r?\n")) {
            if (line.startsWith("#")) {
                section = line.substring(1).strip();
            } else {
                int colon = line.indexOf(':');
                if (colon > 0) {
                    rows.add(new Object[]{section, line.substring(0, colon), line.substring(colon + 1)});
                }
            }
        }
    }

    /** The same rows under the columns named, matched by name: what is missing is null, other columns are dropped. */
    public RedisResult withColumns(List<String> names) {
        RedisResult out = new RedisResult();
        out.label = label;
        out.truncated = truncated;
        for (String name : names) {
            out.columns.add(new Column(name, name.equals("id") ? "stream id" : "string", Types.VARCHAR));
        }
        List<String> own = columns.stream().map(Column::name).toList();
        for (Object[] row : rows) {
            Object[] cells = new Object[names.size()];
            for (int i = 0; i < cells.length; i++) {
                int at = own.indexOf(names.get(i));
                cells[i] = at < 0 ? null : row[at];
            }
            out.rows.add(cells);
        }
        return out;
    }

    private static boolean contains(byte[] bytes, byte wanted) {
        for (byte b : bytes) {
            if (b == wanted) {
                return true;
            }
        }
        return false;
    }

    private static String word(List<byte[]> arguments, int index) {
        return new String(arguments.get(index), StandardCharsets.UTF_8).toUpperCase(Locale.ROOT);
    }
}
