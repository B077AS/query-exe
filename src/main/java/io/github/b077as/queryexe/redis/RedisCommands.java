package io.github.b077as.queryexe.redis;

import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Set;

import io.github.b077as.queryexe.query.Workspace.StatementRange;
import lombok.experimental.UtilityClass;

/** The text side of Redis: one command per line, quoted the way {@code redis-cli} reads it. */
@UtilityClass
public class RedisCommands {

    /** Commands that turn the connection into a stream of messages, which a result grid cannot show. */
    private static final Set<String> STREAMING = Set.of("SUBSCRIBE", "PSUBSCRIBE", "SSUBSCRIBE", "MONITOR", "SYNC", "PSYNC");

    /** Commands that can add, remove or retype keys, or change when they expire. */
    private static final Set<String> CHANGES_KEYS = Set.of(
            "SET", "SETEX", "PSETEX", "SETNX", "MSET", "MSETNX", "APPEND", "INCR", "INCRBY", "INCRBYFLOAT", "DECR", "DECRBY", "SETRANGE", "SETBIT",
            "GETSET", "GETDEL", "GETEX", "DEL", "UNLINK", "RENAME", "RENAMENX", "COPY", "MOVE", "RESTORE", "EXPIRE", "PEXPIRE", "EXPIREAT", "PEXPIREAT",
            "PERSIST", "FLUSHDB", "FLUSHALL", "SWAPDB", "HSET", "HSETNX", "HMSET", "HDEL", "HINCRBY", "HINCRBYFLOAT", "LPUSH", "RPUSH", "LPUSHX",
            "RPUSHX", "LPOP", "RPOP", "LREM", "LTRIM", "LMOVE", "RPOPLPUSH", "SADD", "SREM", "SPOP", "SMOVE", "SINTERSTORE", "SUNIONSTORE",
            "SDIFFSTORE", "ZADD", "ZREM", "ZINCRBY", "ZPOPMIN", "ZPOPMAX", "ZRANGESTORE", "ZINTERSTORE", "ZUNIONSTORE", "ZDIFFSTORE",
            "ZREMRANGEBYRANK", "ZREMRANGEBYSCORE", "ZREMRANGEBYLEX", "XADD", "XDEL", "XTRIM", "PFADD", "PFMERGE", "GEOADD", "BITOP", "SORT",
            "EVAL", "EVALSHA", "FCALL", "EXEC", "JSON.SET", "JSON.DEL");

    public static boolean isStreaming(String name) {
        return STREAMING.contains(name.toUpperCase(Locale.ROOT));
    }

    public static boolean changesKeys(String name) {
        return CHANGES_KEYS.contains(name.toUpperCase(Locale.ROOT));
    }

    /**
     * The commands a run names. Blank lines and lines starting with {@code #} are skipped.
     *
     * @param mode   "all" (the whole text), "selection" (the selected text, starting at {@code offset}) or "statement"
     *               (the line the caret is on)
     */
    public static List<StatementRange> statements(String text, String mode, int caret, int offset) {
        List<StatementRange> out = new ArrayList<>();
        int start = 0;
        while (start <= text.length()) {
            int end = text.indexOf('\n', start);
            if (end < 0) {
                end = text.length();
            }
            boolean wanted = !mode.equals("statement") || caret >= start && caret <= end;
            String line = text.substring(start, end);
            String command = line.strip();
            if (wanted && !command.isEmpty() && !command.startsWith("#")) {
                int from = start + line.indexOf(command);
                int base = mode.equals("selection") ? offset : 0;
                out.add(new StatementRange(command, from + base, from + command.length() + base));
            }
            start = end + 1;
        }
        return out;
    }

    /**
     * Splits one command into its arguments: separated by blanks, with {@code "..."} (backslash escapes, including
     * {@code \xHH}) and {@code '...'} for arguments that contain them.
     */
    public static List<byte[]> arguments(String command) {
        List<byte[]> out = new ArrayList<>();
        int i = 0;
        int length = command.length();
        while (true) {
            while (i < length && Character.isWhitespace(command.charAt(i))) {
                i++;
            }
            if (i >= length) {
                return out;
            }
            ByteArrayOutputStream argument = new ByteArrayOutputStream();
            char first = command.charAt(i);
            if (first == '"' || first == '\'') {
                i++;
                boolean closed = false;
                while (i < length && !closed) {
                    char c = command.charAt(i);
                    if (c == first) {
                        closed = true;
                        i++;
                    } else if (c == '\\' && i + 1 < length && first == '"') {
                        char next = command.charAt(i + 1);
                        if (next == 'x' && i + 3 < length && isHex(command.charAt(i + 2)) && isHex(command.charAt(i + 3))) {
                            argument.write(Integer.parseInt(command.substring(i + 2, i + 4), 16));
                            i += 4;
                        } else {
                            write(argument, String.valueOf(switch (next) {
                                case 'n' -> '\n';
                                case 'r' -> '\r';
                                case 't' -> '\t';
                                default -> next;
                            }));
                            i += 2;
                        }
                    } else if (c == '\\' && i + 1 < length && command.charAt(i + 1) == '\'') {
                        argument.write('\'');
                        i += 2;
                    } else {
                        int point = command.codePointAt(i);
                        write(argument, Character.toString(point));
                        i += Character.charCount(point);
                    }
                }
                if (!closed || i < length && !Character.isWhitespace(command.charAt(i))) {
                    throw new IllegalArgumentException("Unbalanced quotes in: " + command);
                }
            } else {
                int from = i;
                while (i < length && !Character.isWhitespace(command.charAt(i))) {
                    i++;
                }
                write(argument, command.substring(from, i));
            }
            out.add(argument.toByteArray());
        }
    }

    private static boolean isHex(char c) {
        return Character.digit(c, 16) >= 0;
    }

    private static void write(ByteArrayOutputStream out, String text) {
        byte[] bytes = text.getBytes(StandardCharsets.UTF_8);
        out.write(bytes, 0, bytes.length);
    }

    /** The bytes as text, or null when they are not valid UTF-8 or hold control characters other than tabs and line ends. */
    public static String text(byte[] bytes) {
        try {
            String text = StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes)).toString();
            boolean binary = text.chars().anyMatch(c -> c < 32 && c != '\t' && c != '\n' && c != '\r');
            return binary ? null : text;
        } catch (CharacterCodingException e) {
            return null;
        }
    }

    /** A key or value written as an argument of a command: bare when it can be, else quoted so it reads back the same. */
    public static String quote(byte[] bytes) {
        String text = text(bytes);
        if (text != null && !text.isEmpty() && !text.startsWith("#")
                && text.chars().noneMatch(c -> Character.isWhitespace(c) || c == '"' || c == '\'' || c == '\\')) {
            return text;
        }
        return quoted(bytes);
    }

    private static String quoted(byte[] bytes) {
        String text = text(bytes);
        StringBuilder out = new StringBuilder("\"");
        if (text == null) {
            for (byte b : bytes) {
                int c = b & 0xff;
                if (c == '"' || c == '\\') {
                    out.append('\\').append((char) c);
                } else if (c >= 32 && c < 127) {
                    out.append((char) c);
                } else {
                    out.append(String.format("\\x%02x", c));
                }
            }
        } else {
            for (int i = 0; i < text.length(); i++) {
                char c = text.charAt(i);
                switch (c) {
                    case '"', '\\' -> out.append('\\').append(c);
                    case '\n' -> out.append("\\n");
                    case '\r' -> out.append("\\r");
                    case '\t' -> out.append("\\t");
                    default -> out.append(c);
                }
            }
        }
        return out.append('"').toString();
    }

    /** A reply printed the way {@code redis-cli} prints it. Status replies arrive as strings, so they are quoted too. */
    public static String print(Object reply) {
        StringBuilder out = new StringBuilder();
        print(out, reply, "");
        return out.toString();
    }

    private static void print(StringBuilder out, Object reply, String indent) {
        switch (reply) {
            case null -> out.append("(nil)\n");
            case Long number -> out.append("(integer) ").append(number).append('\n');
            case byte[] bytes -> out.append(quoted(bytes)).append('\n');
            case List<?> list -> {
                if (list.isEmpty()) {
                    out.append("(empty array)\n");
                    return;
                }
                int width = String.valueOf(list.size()).length();
                for (int i = 0; i < list.size(); i++) {
                    String number = String.format("%" + width + "d) ", i + 1);
                    out.append(i == 0 ? "" : indent).append(number);
                    print(out, list.get(i), indent + " ".repeat(number.length()));
                }
            }
            case Throwable error -> out.append("(error) ").append(error.getMessage()).append('\n');
            default -> out.append(reply).append('\n');
        }
    }
}
