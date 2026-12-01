package io.github.b077as.queryexe.redis;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.nio.charset.StandardCharsets;
import java.util.List;

import io.github.b077as.queryexe.query.Workspace.StatementRange;
import org.junit.jupiter.api.Test;


class RedisCommandsTest {

    private static byte[] bytes(String text) {
        return text.getBytes(StandardCharsets.UTF_8);
    }

    private static List<String> words(String command) {
        return RedisCommands.arguments(command).stream().map(a -> new String(a, StandardCharsets.UTF_8)).toList();
    }

    @Test
    void splitsArgumentsLikeRedisCli() {
        assertEquals(List.of("SET", "a key", "say \"hi\"\n"), words("SET  'a key' \"say \\\"hi\\\"\\n\""));
        assertEquals(List.of("SET", "k", "", "città"), words("SET k \"\" città"));
        assertArrayEquals(new byte[]{0, (byte) 0xff}, RedisCommands.arguments("GET \"\\x00\\xff\"").get(1));
        assertThrows(IllegalArgumentException.class, () -> words("GET \"open"));
        assertThrows(IllegalArgumentException.class, () -> words("GET \"a\"b"));
    }

    @Test
    void quotedKeysReadBackAsTheSameBytes() {
        for (byte[] key : List.of(bytes("cart:1042"), bytes("daily summary"), bytes("a\"b\\c"), bytes(""), bytes("#x"), new byte[]{1, 'a', (byte) 0x80})) {
            assertArrayEquals(key, RedisCommands.arguments("GET " + RedisCommands.quote(key)).get(1));
        }
        assertEquals("cart:1042", RedisCommands.quote(bytes("cart:1042")));
    }

    @Test
    void oneCommandPerLineSkippingComments() {
        String text = "# note\r\nPING\r\n\r\n  GET a  \r\n";
        List<StatementRange> all = RedisCommands.statements(text, "all", 0, 0);
        assertEquals(List.of("PING", "GET a"), all.stream().map(StatementRange::getText).toList());
        assertEquals("GET a", text.substring(all.get(1).getFrom(), all.get(1).getTo()));
        List<StatementRange> atCaret = RedisCommands.statements(text, "statement", text.indexOf("GET") + 2, 0);
        assertEquals(List.of("GET a"), atCaret.stream().map(StatementRange::getText).toList());
        assertEquals(10, RedisCommands.statements("PING", "selection", 0, 10).get(0).getFrom());
    }

    private static RedisResult result(String command, Object reply) {
        return RedisResult.of(RedisCommands.arguments(command), reply, 100);
    }

    @Test
    void repliesAreLaidOutByCommand() {
        RedisResult hash = result("hgetall h", List.of(bytes("f"), bytes("v")));
        assertEquals(List.of("field", "value"), hash.getColumns().stream().map(RedisResult.Column::name).toList());
        assertEquals(1, hash.getRows().size());

        RedisResult list = result("LRANGE l 5 9", List.of(bytes("a"), bytes("b")));
        assertEquals(6L, list.getRows().get(1)[0]);

        RedisResult stream = result("XRANGE s - +", List.of(
                List.of(bytes("1-0"), List.of(bytes("a"), bytes("1"))),
                List.of(bytes("2-0"), List.of(bytes("b"), bytes("2")))));
        assertEquals(List.of("id", "a", "b"), stream.getColumns().stream().map(RedisResult.Column::name).toList());
        assertNull(stream.getRows().get(1)[1]);

        assertEquals("OK", result("SET a b", bytes("OK")).getMessage());
        assertEquals("(integer) 3", result("DEL a b c", 3L).getMessage());
        assertEquals("(nil)", result("GET gone", null).getMessage());
        assertEquals(1, result("GET a", bytes("OK")).getRows().size());
    }

    @Test
    void longRepliesAreCut() {
        RedisResult result = RedisResult.of(RedisCommands.arguments("SMEMBERS s"), List.of(bytes("a"), bytes("b"), bytes("c")), 2);
        assertEquals(2, result.getRows().size());
        assertEquals(true, result.isTruncated());
    }

    @Test
    void printsRepliesLikeRedisCli() {
        assertEquals("1) \"a\"\n2) 1) (integer) 2\n   2) (nil)\n",
                RedisCommands.print(java.util.Arrays.asList(bytes("a"), java.util.Arrays.asList(2L, null))));
    }
}
