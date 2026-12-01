package io.github.b077as.queryexe.redis;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Locale;

/**
 * The one key a read command shows, when its result can be edited: what kind of value it is, where it lives and the
 * command that reads it again.
 */
public record RedisTarget(Kind kind, byte[] key, int database, List<byte[]> command) {

    public enum Kind {
        STRING("string"), HASH("hash"), LIST("list"), SET("set"), ZSET("zset"), STREAM("stream");

        private final String type;

        Kind(String type) {
            this.type = type;
        }

        /** What TYPE answers for a key of this kind. */
        public String type() {
            return type;
        }
    }

    /** The target of a command run in {@code database}, or null when its result is not the contents of one key. */
    public static RedisTarget of(List<byte[]> command, int database) {
        if (command.size() < 2) {
            return null;
        }
        String name = text(command.get(0));
        Kind kind = switch (name) {
            case "GET" -> command.size() == 2 ? Kind.STRING : null;
            case "HGETALL" -> command.size() == 2 ? Kind.HASH : null;
            case "SMEMBERS" -> command.size() == 2 ? Kind.SET : null;
            case "LRANGE" -> command.size() == 4 ? Kind.LIST : null;
            case "ZRANGE", "ZREVRANGE", "ZRANGEBYSCORE", "ZREVRANGEBYSCORE" ->
                    command.stream().skip(2).anyMatch(a -> text(a).equals("WITHSCORES")) ? Kind.ZSET : null;
            case "XRANGE", "XREVRANGE" -> command.size() >= 4 ? Kind.STREAM : null;
            default -> null;
        };
        return kind == null ? null : new RedisTarget(kind, command.get(1), database, List.copyOf(command));
    }

    private static String text(byte[] bytes) {
        return new String(bytes, StandardCharsets.UTF_8).toUpperCase(Locale.ROOT);
    }
}
