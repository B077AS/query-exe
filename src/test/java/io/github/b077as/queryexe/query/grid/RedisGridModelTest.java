package io.github.b077as.queryexe.query.grid;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.List;

import io.github.b077as.queryexe.redis.RedisCommands;
import io.github.b077as.queryexe.redis.RedisResult;
import io.github.b077as.queryexe.redis.RedisTarget;
import org.junit.jupiter.api.Test;


/** What can be edited in a Redis result, and what the edits amount to. Writing them needs a server. */
class RedisGridModelTest {

    private static byte[] bytes(String text) {
        return text.getBytes(StandardCharsets.UTF_8);
    }

    private static RedisGridModel grid(String command, Object reply) {
        List<byte[]> arguments = RedisCommands.arguments(command);
        return new RedisGridModel("g1", RedisResult.of(arguments, reply, 100), "", 1, null, RedisTarget.of(arguments, 0), -1);
    }

    private static String text(byte[] bytes) {
        return bytes == null ? null : new String(bytes, StandardCharsets.UTF_8);
    }

    @Test
    void onlyCommandsThatReadOneKeyCanBeEdited() {
        for (String command : List.of("HGETALL k", "LRANGE k 0 9", "SMEMBERS k", "ZREVRANGE k 0 9 withscores", "XRANGE k - +", "GET k")) {
            assertEquals("k", text(RedisTarget.of(RedisCommands.arguments(command), 0).key()), command);
        }
        for (String command : List.of("HKEYS k", "ZRANGE k 0 9", "SUNION a b", "MGET a b", "KEYS *", "PING")) {
            assertNull(RedisTarget.of(RedisCommands.arguments(command), 0), command);
        }
        assertFalse(grid("HKEYS k", List.of(bytes("f"))).snapshot().isEditable());
    }

    @Test
    void editsDeletionsAndNewRowsBecomeChanges() {
        RedisGridModel grid = grid("HGETALL k", List.of(bytes("a"), bytes("1"), bytes("b"), bytes("2")));
        List<GridModel.RowDto> rows = grid.snapshot().getRows();

        grid.edit(rows.get(0).getId(), 1, "changed");
        assertEquals(1, grid.pending().getUpdates());
        grid.edit(rows.get(0).getId(), 1, "1");
        assertFalse(grid.hasPendingChanges(), "typing the old value back leaves nothing to apply");

        grid.edit(rows.get(0).getId(), 1, "10");
        grid.edit(rows.get(1).getId(), 1, "20");
        grid.deleteRows(List.of(rows.get(1).getId()));
        int added = grid.addRow().getFocusRow();
        grid.edit(added, 0, "c");
        assertEquals(new GridModel.Pending(1, 1, 1), grid.pending());

        var changes = grid.changes();
        // a deleted row is deleted with what the server has, not with what was typed over it
        assertEquals("2", text(changes.get(0).before().get(1)));
        assertNull(changes.get(0).after());
        assertEquals("10", text(changes.get(1).after().get(1)));
        assertNull(changes.get(2).before());

        grid.revert();
        assertFalse(grid.hasPendingChanges());
        assertEquals(2, grid.snapshot().getRows().size());
    }

    @Test
    void eachKindHasItsLimits() {
        RedisGridModel list = grid("LRANGE k 0 -1", List.of(bytes("a")));
        int row = list.snapshot().getRows().get(0).getId();
        assertThrows(IllegalStateException.class, () -> list.edit(row, 0, "5"));
        assertThrows(IllegalArgumentException.class, () -> list.edit(row, 1, null));

        RedisGridModel string = grid("GET k", bytes("v"));
        assertThrows(IllegalStateException.class, string::addRow);

        RedisGridModel binary = grid("GET k", new byte[]{0, 1, 2});
        assertThrows(IllegalStateException.class, () -> binary.edit(binary.snapshot().getRows().get(0).getId(), 0, "x"));

        RedisGridModel sorted = grid("ZRANGE k 0 -1 WITHSCORES", Arrays.asList(bytes("m"), bytes("1")));
        assertThrows(IllegalArgumentException.class, () -> sorted.edit(sorted.snapshot().getRows().get(0).getId(), 1, "NaN"));
    }
}
