package io.github.b077as.queryexe.redis;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;

import lombok.experimental.UtilityClass;
import redis.clients.jedis.exceptions.JedisException;

/**
 * Writes the edits made to the value of one key, all or nothing: the key is watched, what was edited is compared with
 * what the server holds now, and the commands run in one MULTI/EXEC.
 */
@UtilityClass
public class RedisChanges {

    /**
     * One entry of the value as it was read and as it should be. {@code before} is null for a new entry, {@code after}
     * for a deleted one. The parts are those of a row: the value (STRING), field and value (HASH), index and element
     * (LIST), member (SET), member and score (ZSET), or id and then one per name in {@code fields} (STREAM).
     */
    public record Change(List<byte[]> before, List<byte[]> after) {
    }

    /**
     * @param fields    the field names of a stream's columns, else empty
     * @param wasEmpty  whether the key showed nothing when it was read, so that writing to it may create it
     */
    public static void apply(RedisClient client, RedisTarget target, List<Change> changes, List<String> fields, boolean wasEmpty) {
        synchronized (client) {
            client.select(target.database());
            byte[] key = target.key();
            run(client, "WATCH", key);
            String type = new String((byte[]) run(client, "TYPE", key), StandardCharsets.UTF_8);
            if (!type.equals(target.kind().type()) && !(type.equals("none") && wasEmpty)) {
                throw new IllegalStateException(type.equals("none")
                        ? "The key no longer exists (it was deleted or it expired). Run the command again."
                        : "The key now holds a " + type + ". Run the command again.");
            }
            if (type.equals("none") && target.kind() == RedisTarget.Kind.STRING) {
                throw new IllegalStateException("The key no longer exists. Run the command again.");
            }
            List<List<byte[]>> commands = switch (target.kind()) {
                case STRING -> string(client, key, changes);
                case HASH -> hash(client, key, changes);
                case LIST -> list(client, key, changes);
                case SET -> set(client, key, changes);
                case ZSET -> sortedSet(client, key, changes);
                case STREAM -> stream(key, changes, fields);
            };
            if (commands.isEmpty()) {
                run(client, "UNWATCH");
                return;
            }
            run(client, "MULTI");
            try {
                commands.forEach(client::command);
            } catch (JedisException e) {
                run(client, "DISCARD");
                throw e;
            }
            Object replies = run(client, "EXEC");
            if (replies == null) {
                throw new IllegalStateException("The key was changed by someone else just now. Run the command again.");
            }
            for (Object reply : (List<?>) replies) {
                if (reply instanceof Throwable error) {
                    throw new IllegalStateException("Redis refused a change, the others were made: " + error.getMessage());
                }
            }
        }
    }

    private static List<List<byte[]>> string(RedisClient client, byte[] key, List<Change> changes) {
        List<List<byte[]>> out = new ArrayList<>();
        for (Change change : changes) {
            unchanged(run(client, "GET", key), change.before().get(0));
            // a plain SET would drop the expiry (KEEPTTL needs Redis 6)
            long left = (Long) run(client, "PTTL", key);
            out.add(left > 0 ? command("SET", key, change.after().get(0), bytes("PX"), bytes(String.valueOf(left)))
                    : command("SET", key, change.after().get(0)));
        }
        return out;
    }

    private static List<List<byte[]>> hash(RedisClient client, byte[] key, List<Change> changes) {
        for (Change change : changes) {
            if (change.before() != null) {
                unchanged(run(client, "HGET", key, change.before().get(0)), change.before().get(1));
            }
        }
        Names names = names(changes, "field");
        for (byte[] field : names.added()) {
            if ((Long) run(client, "HEXISTS", key, field) != 0) {
                throw exists("field", field);
            }
        }
        List<List<byte[]>> out = new ArrayList<>();
        // writing before removing keeps the key, and with it its expiry, when every old field goes
        for (Change change : changes) {
            if (change.after() != null) {
                out.add(command("HSET", key, change.after().get(0), change.after().get(1)));
            }
        }
        names.removed().forEach(field -> out.add(command("HDEL", key, field)));
        return out;
    }

    private static List<List<byte[]>> list(RedisClient client, byte[] key, List<Change> changes) {
        for (Change change : changes) {
            if (change.before() != null) {
                // positions shift when the list changes, so the element must still be where it was
                unchanged(run(client, "LINDEX", key, change.before().get(0)), change.before().get(1));
            }
        }
        List<List<byte[]>> out = new ArrayList<>();
        // an element is removed by overwriting it with a value that occurs nowhere else, then removing that value
        byte[] removed = bytes("queryexe:removed:" + UUID.randomUUID());
        boolean removing = false;
        for (Change change : changes) {
            if (change.before() != null) {
                removing |= change.after() == null;
                out.add(command("LSET", key, change.before().get(0), change.after() == null ? removed : change.after().get(1)));
            }
        }
        for (Change change : changes) {
            if (change.before() == null) {
                out.add(command("RPUSH", key, change.after().get(1)));
            }
        }
        if (removing) {
            out.add(command("LREM", key, bytes("0"), removed));
        }
        return out;
    }

    private static List<List<byte[]>> set(RedisClient client, byte[] key, List<Change> changes) {
        for (Change change : changes) {
            if (change.before() != null && (Long) run(client, "SISMEMBER", key, change.before().get(0)) == 0) {
                throw stale();
            }
        }
        Names names = names(changes, "member");
        for (byte[] member : names.added()) {
            if ((Long) run(client, "SISMEMBER", key, member) != 0) {
                throw exists("member", member);
            }
        }
        List<List<byte[]>> out = new ArrayList<>();
        names.added().forEach(member -> out.add(command("SADD", key, member)));
        names.removed().forEach(member -> out.add(command("SREM", key, member)));
        return out;
    }

    private static List<List<byte[]>> sortedSet(RedisClient client, byte[] key, List<Change> changes) {
        for (Change change : changes) {
            if (change.before() != null) {
                Object now = run(client, "ZSCORE", key, change.before().get(0));
                if (!(now instanceof byte[] score) || score(score) != score(change.before().get(1))) {
                    throw stale();
                }
            }
        }
        Names names = names(changes, "member");
        for (byte[] member : names.added()) {
            if (run(client, "ZSCORE", key, member) != null) {
                throw exists("member", member);
            }
        }
        List<List<byte[]>> out = new ArrayList<>();
        for (Change change : changes) {
            if (change.after() != null) {
                score(change.after().get(1));
                out.add(command("ZADD", key, change.after().get(1), change.after().get(0)));
            }
        }
        names.removed().forEach(member -> out.add(command("ZREM", key, member)));
        return out;
    }

    private static List<List<byte[]>> stream(byte[] key, List<Change> changes, List<String> fields) {
        List<List<byte[]>> out = new ArrayList<>();
        List<List<byte[]>> removals = new ArrayList<>();
        for (Change change : changes) {
            if (change.after() == null) {
                removals.add(command("XDEL", key, change.before().get(0)));
                continue;
            }
            if (change.before() != null) {
                throw new IllegalStateException("Stream entries cannot be changed, only added and deleted.");
            }
            byte[] id = change.after().get(0);
            List<byte[]> add = command("XADD", key, id == null || id.length == 0 ? bytes("*") : id);
            for (int i = 0; i < fields.size(); i++) {
                byte[] value = change.after().get(i + 1);
                if (value != null && value.length > 0) {
                    add.add(bytes(fields.get(i)));
                    add.add(value);
                }
            }
            if (add.size() == 3) {
                throw new IllegalArgumentException("A new stream entry needs at least one field with a value.");
            }
            out.add(add);
        }
        out.addAll(removals);
        return out;
    }

    /** The names (fields or members) that appear and disappear. */
    private record Names(List<byte[]> added, List<byte[]> removed) {
    }

    private static Names names(List<Change> changes, String what) {
        Map<String, byte[]> before = new LinkedHashMap<>();
        Map<String, byte[]> after = new LinkedHashMap<>();
        for (Change change : changes) {
            if (change.before() != null) {
                before.put(id(change.before().get(0)), change.before().get(0));
            }
            if (change.after() != null && after.put(id(change.after().get(0)), change.after().get(0)) != null) {
                throw new IllegalArgumentException("The " + what + " \"" + new String(change.after().get(0), StandardCharsets.UTF_8)
                        + "\" appears twice.");
            }
        }
        // a name on both sides stays, also when it moved from one row to another
        List<byte[]> added = after.keySet().stream().filter(name -> !before.containsKey(name)).map(after::get).toList();
        List<byte[]> removed = before.keySet().stream().filter(name -> !after.containsKey(name)).map(before::get).toList();
        return new Names(added, removed);
    }

    private static String id(byte[] name) {
        return new String(name, StandardCharsets.ISO_8859_1);
    }

    /** A sorted set score as Redis reads it. */
    public static double score(byte[] text) {
        String value = text == null ? "" : new String(text, StandardCharsets.UTF_8).strip().toLowerCase(Locale.ROOT);
        return switch (value) {
            case "inf", "+inf" -> Double.POSITIVE_INFINITY;
            case "-inf" -> Double.NEGATIVE_INFINITY;
            default -> {
                // Java also accepts "NaN", "1d" and "0x1p3"; Redis does not
                if (!value.matches("[+-]?(\\d+(\\.\\d*)?|\\.\\d+)(e[+-]?\\d+)?")) {
                    throw new IllegalArgumentException("A score is a number, not \"" + value + "\".");
                }
                yield Double.parseDouble(value);
            }
        };
    }

    private static void unchanged(Object now, byte[] before) {
        if (!(now instanceof byte[] value) || !Arrays.equals(value, before)) {
            throw stale();
        }
    }

    private static IllegalStateException stale() {
        return new IllegalStateException("The value changed on the server since it was read. Run the command again.");
    }

    private static IllegalArgumentException exists(String what, byte[] name) {
        return new IllegalArgumentException("The " + what + " \"" + new String(name, StandardCharsets.UTF_8) + "\" already exists.");
    }

    private static byte[] bytes(String text) {
        return text.getBytes(StandardCharsets.UTF_8);
    }

    private static List<byte[]> command(String name, byte[]... arguments) {
        List<byte[]> out = new ArrayList<>();
        out.add(bytes(name));
        out.addAll(Arrays.asList(arguments));
        return out;
    }

    private static Object run(RedisClient client, String name, byte[]... arguments) {
        return client.command(command(name, arguments));
    }
}
