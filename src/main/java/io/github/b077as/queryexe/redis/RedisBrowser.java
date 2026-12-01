package io.github.b077as.queryexe.redis;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import lombok.experimental.UtilityClass;
import redis.clients.jedis.exceptions.JedisException;

/** What the connection tree reads: the databases of a server and, in batches, their keys. */
@UtilityClass
public class RedisBrowser {

    private static final int DEFAULT_DATABASES = 16;
    /** SCAN rounds per batch: a narrow pattern on a huge database stops here and the page asks again if it wants more. */
    private static final int MAX_ROUNDS = 200;

    public record Database(int index, long keys) {
    }

    /**
     * @param name what the tree shows; bytes that are not text are written as {@code \xHH}
     * @param arg  the key as an argument of a command
     * @param ttl  seconds left, or -1 when the key does not expire
     */
    public record Key(String name, String arg, String type, long ttl) {
    }

    /** @param cursor where the next batch starts; "0" when there is nothing more */
    public record Batch(List<Key> keys, String cursor, long total) {
    }

    public static List<Database> databases(RedisClient client) {
        synchronized (client) {
            int count = DEFAULT_DATABASES;
            try {
                if (client.command("CONFIG", "GET", "databases") instanceof List<?> reply && reply.size() == 2) {
                    count = Integer.parseInt(text(reply.get(1)));
                }
            } catch (JedisException e) {
                // CONFIG is often disabled on hosted servers
            }
            Map<Integer, Long> keys = new LinkedHashMap<>();
            for (String line : text(client.command("INFO", "keyspace")).split("\r?\n")) {
                // db0:keys=12,expires=3,avg_ttl=0
                if (line.startsWith("db") && line.contains(":keys=")) {
                    int colon = line.indexOf(':');
                    int comma = line.indexOf(',', colon);
                    keys.put(Integer.parseInt(line.substring(2, colon)),
                            Long.parseLong(line.substring(colon + 6, comma < 0 ? line.length() : comma)));
                }
            }
            int last = Math.max(count - 1, keys.keySet().stream().mapToInt(Integer::intValue).max().orElse(0));
            List<Database> out = new ArrayList<>();
            for (int i = 0; i <= last; i++) {
                out.add(new Database(i, keys.getOrDefault(i, 0L)));
            }
            return out;
        }
    }

    /**
     * At least {@code wanted} keys matching {@code match} from {@code cursor} on, unless the database runs out first.
     * Uses SCAN, so the server stays responsive however many keys there are.
     */
    public static Batch scan(RedisClient client, int database, String cursor, String match, int wanted) {
        synchronized (client) {
            int before = client.database();
            client.select(database);
            try {
                // SCAN may return a key twice
                Set<String> seen = new LinkedHashSet<>();
                List<byte[]> found = new ArrayList<>();
                String next = cursor;
                for (int round = 0; round < MAX_ROUNDS; round++) {
                    List<?> reply = (List<?>) client.command("SCAN", next, "MATCH", match, "COUNT", String.valueOf(wanted));
                    next = text(reply.get(0));
                    for (Object key : (List<?>) reply.get(1)) {
                        if (seen.add(new String((byte[]) key, StandardCharsets.ISO_8859_1))) {
                            found.add((byte[]) key);
                        }
                    }
                    if (next.equals("0") || found.size() >= wanted) {
                        break;
                    }
                }
                return new Batch(describe(client, found), next, (Long) client.command("DBSIZE"));
            } finally {
                client.select(before);
            }
        }
    }

    /** Sets how long a key still lives; a negative number of seconds removes its expiry. */
    public static void expire(RedisClient client, int database, byte[] key, long seconds) {
        in(client, database, () -> {
            if (seconds < 0) {
                require(client.command(words("EXISTS", key)).equals(1L));
                client.command(words("PERSIST", key));
            } else if (seconds == 0) {
                throw new IllegalArgumentException("An expiry is at least one second. To remove the key, delete it.");
            } else {
                require(client.command(words("EXPIRE", key, String.valueOf(seconds).getBytes(StandardCharsets.UTF_8))).equals(1L));
            }
        });
    }

    /** Renames a key, refusing to overwrite another one. */
    public static void rename(RedisClient client, int database, byte[] key, byte[] to) {
        in(client, database, () -> {
            require(client.command(words("EXISTS", key)).equals(1L));
            if (!client.command(words("RENAMENX", key, to)).equals(1L)) {
                throw new IllegalArgumentException("A key with that name already exists.");
            }
        });
    }

    public static void delete(RedisClient client, int database, byte[] key) {
        in(client, database, () -> require(client.command(words("DEL", key)).equals(1L)));
    }

    /** Runs on the database named and puts the connection back on the one the tree had selected. */
    private static void in(RedisClient client, int database, Runnable work) {
        synchronized (client) {
            int before = client.database();
            client.select(database);
            try {
                work.run();
            } finally {
                client.select(before);
            }
        }
    }

    private static void require(boolean found) {
        if (!found) {
            throw new IllegalStateException("The key no longer exists.");
        }
    }

    private static List<byte[]> words(String name, byte[]... arguments) {
        List<byte[]> out = new ArrayList<>();
        out.add(name.getBytes(StandardCharsets.UTF_8));
        out.addAll(Arrays.asList(arguments));
        return out;
    }

    private static List<Key> describe(RedisClient client, List<byte[]> keys) {
        List<List<byte[]>> commands = new ArrayList<>();
        for (byte[] key : keys) {
            commands.add(List.of("TYPE".getBytes(StandardCharsets.UTF_8), key));
            commands.add(List.of("TTL".getBytes(StandardCharsets.UTF_8), key));
        }
        List<Object> replies = client.pipeline(commands);
        List<Key> out = new ArrayList<>();
        for (int i = 0; i < keys.size(); i++) {
            Object type = replies.get(i * 2);
            Object ttl = replies.get(i * 2 + 1);
            // "none": it expired between the scan and now
            if (!(type instanceof byte[]) || text(type).equals("none")) {
                continue;
            }
            String arg = RedisCommands.quote(keys.get(i));
            String plain = RedisCommands.text(keys.get(i));
            out.add(new Key(plain != null ? plain : arg.substring(1, arg.length() - 1), arg, text(type),
                    ttl instanceof Long seconds && seconds >= 0 ? seconds : -1));
        }
        return out;
    }

    private static String text(Object reply) {
        return reply instanceof byte[] bytes ? new String(bytes, StandardCharsets.UTF_8) : String.valueOf(reply);
    }
}
