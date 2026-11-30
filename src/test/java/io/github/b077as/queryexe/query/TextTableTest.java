package io.github.b077as.queryexe.query;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.Arrays;
import java.util.List;

import org.junit.jupiter.api.Test;

class TextTableTest {

    private static final List<String> LABELS = List.of("id", "name");
    private static final List<Boolean> NUMERIC = List.of(true, false);
    private static final List<String[]> ROWS = Arrays.asList(new String[]{"7", "Ada"}, new String[]{"1024", null});

    private static String render(TextTable.Style style) {
        return TextTable.render(LABELS, NUMERIC, ROWS, style, 12);
    }

    @Test
    void drawsTheMysqlFrame() {
        assertEquals("""
                +------+------+
                | id   | name |
                +------+------+
                |    7 | Ada  |
                | 1024 | NULL |
                +------+------+
                2 rows in set (0.01 sec)
                """, render(TextTable.Style.MYSQL));
    }

    @Test
    void drawsLikePsql() {
        assertEquals("  id  | name \n------+------\n    7 | Ada  \n 1024 | NULL \n(2 rows)\n", render(TextTable.Style.PSQL));
    }

    @Test
    void drawsBoxCharacters() {
        assertEquals("""
                ┌──────┬──────┐
                │ id   │ name │
                ├──────┼──────┤
                │    7 │ Ada  │
                │ 1024 │ NULL │
                └──────┴──────┘
                2 rows (0.01 sec)
                """, render(TextTable.Style.BOX));
    }

    @Test
    void saysSoWhenThereAreNoRows() {
        String text = TextTable.render(LABELS, NUMERIC, List.of(), TextTable.Style.MYSQL, 0);

        assertTrue(text.endsWith("Empty set (0.00 sec)\n"));
    }

    @Test
    void keepsARowOnOneLine() {
        String text = TextTable.render(List.of("v"), List.of(false), List.<String[]>of(new String[]{"a\nb\tc\u001b"}),
                TextTable.Style.PSQL, 0);

        assertTrue(text.contains(" a\\nb\\tc\\x1b "), text);
    }

    @Test
    void cutsLongValues() {
        String text = TextTable.render(List.of("v"), List.of(false), List.<String[]>of(new String[]{"x".repeat(500)}),
                TextTable.Style.PSQL, 0);

        assertTrue(text.contains(" " + "x".repeat(TextTable.MAX_CELL_CHARS) + "… "));
    }

    @Test
    void countsWideCharactersTwiceAndCombiningMarksNotAtAll() {
        assertEquals(4, TextTable.width("日本"));
        assertEquals(1, TextTable.width("é"));
    }

    @Test
    void writesBytesInHexTheWayEachClientDoes() {
        byte[] bytes = {0x0A, (byte) 0xFF};

        assertEquals("0x0AFF", TextTable.binary(bytes, TextTable.Style.MYSQL));
        assertEquals("\\x0aff", TextTable.binary(bytes, TextTable.Style.PSQL));
        assertEquals("0x" + "00".repeat(TextTable.MAX_BYTES) + "… (100 bytes)",
                TextTable.binary(new byte[100], TextTable.Style.BOX));
    }
}
