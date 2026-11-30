package io.github.b077as.queryexe.query;

import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;

/**
 * A result drawn with characters, the way database command line clients print it. Every row stays on one line: line
 * breaks and other control characters are written as escapes, long values are cut, and binary values are shown in hex.
 */
public final class TextTable {

    public enum Style {
        /** The {@code mysql} client: a frame of {@code + - |}. */
        MYSQL,
        /** {@code psql}: no outer frame, centred headers. */
        PSQL,
        /** A frame of box-drawing characters. */
        BOX
    }

    /** The most characters of one value that are shown. */
    static final int MAX_CELL_CHARS = 200;
    /** The most bytes of a binary value that are shown. */
    static final int MAX_BYTES = 32;

    private TextTable() {
    }

    /** A binary value as the client of this style writes it, with its size when only the start is shown. */
    public static String binary(byte[] bytes, Style style) {
        int shown = Math.min(bytes.length, MAX_BYTES);
        String hex = style == Style.PSQL
                ? "\\x" + HexFormat.of().formatHex(bytes, 0, shown)
                : "0x" + HexFormat.of().withUpperCase().formatHex(bytes, 0, shown);
        return shown < bytes.length ? hex + "… (" + bytes.length + " bytes)" : hex;
    }

    /**
     * @param numeric which columns are numbers, and so aligned to the right
     * @param rows    the values as text, null for NULL
     * @param millis  how long the query took
     */
    public static String render(List<String> labels, List<Boolean> numeric, List<String[]> rows, Style style, long millis) {
        int columns = labels.size();
        List<String> header = labels.stream().map(TextTable::cell).toList();
        List<String[]> body = new ArrayList<>(rows.size());
        int[] widths = new int[columns];
        for (int i = 0; i < columns; i++) {
            widths[i] = width(header.get(i));
        }
        for (String[] row : rows) {
            String[] cells = new String[columns];
            for (int i = 0; i < columns; i++) {
                cells[i] = cell(row[i]);
                widths[i] = Math.max(widths[i], width(cells[i]));
            }
            body.add(cells);
        }

        StringBuilder out = new StringBuilder();
        if (style == Style.PSQL) {
            line(out, header.toArray(String[]::new), widths, numeric, "", "|", "", true);
            rule(out, widths, "", '-', "+", "");
        } else if (style == Style.MYSQL) {
            rule(out, widths, "+", '-', "+", "+");
            line(out, header.toArray(String[]::new), widths, null, "|", "|", "|", false);
            rule(out, widths, "+", '-', "+", "+");
        } else {
            rule(out, widths, "┌", '─', "┬", "┐");
            line(out, header.toArray(String[]::new), widths, null, "│", "│", "│", false);
            rule(out, widths, "├", '─', "┼", "┤");
        }
        for (String[] cells : body) {
            String edge = style == Style.PSQL ? "" : style == Style.MYSQL ? "|" : "│";
            line(out, cells, widths, numeric, edge, style == Style.BOX ? "│" : "|", edge, false);
        }
        if (style == Style.MYSQL) {
            rule(out, widths, "+", '-', "+", "+");
        } else if (style == Style.BOX) {
            rule(out, widths, "└", '─', "┴", "┘");
        }
        return out.append(footer(rows.size(), style, millis)).append('\n').toString();
    }

    private static String footer(int count, Style style, long millis) {
        String rows = count + (count == 1 ? " row" : " rows");
        String seconds = String.format(Locale.ROOT, "%.2f sec", millis / 1000.0);
        return switch (style) {
            case PSQL -> "(" + rows + ")";
            case MYSQL -> (count == 0 ? "Empty set" : rows + " in set") + " (" + seconds + ")";
            case BOX -> rows + " (" + seconds + ")";
        };
    }

    private static void rule(StringBuilder out, int[] widths, String left, char fill, String cross, String right) {
        out.append(left);
        for (int i = 0; i < widths.length; i++) {
            if (i > 0) {
                out.append(cross);
            }
            out.append(String.valueOf(fill).repeat(widths[i] + 2));
        }
        out.append(right).append('\n');
    }

    private static void line(StringBuilder out, String[] cells, int[] widths, List<Boolean> numeric, String left,
            String between, String right, boolean centred) {
        out.append(left);
        for (int i = 0; i < cells.length; i++) {
            if (i > 0) {
                out.append(between);
            }
            int space = widths[i] - width(cells[i]);
            int before = centred ? space / 2 : numeric != null && numeric.get(i) ? space : 0;
            out.append(' ').append(" ".repeat(before)).append(cells[i]).append(" ".repeat(space - before)).append(' ');
        }
        out.append(right).append('\n');
    }

    /** One value on one line, cut when long. */
    private static String cell(String value) {
        if (value == null) {
            return "NULL";
        }
        StringBuilder out = new StringBuilder();
        int count = 0;
        for (int i = 0; i < value.length(); i += Character.charCount(value.codePointAt(i))) {
            if (count++ >= MAX_CELL_CHARS) {
                return out.append('…').toString();
            }
            int c = value.codePointAt(i);
            switch (c) {
                case '\n' -> out.append("\\n");
                case '\r' -> out.append("\\r");
                case '\t' -> out.append("\\t");
                default -> {
                    if (Character.isISOControl(c)) {
                        out.append(String.format("\\x%02x", c));
                    } else {
                        out.appendCodePoint(c);
                    }
                }
            }
        }
        return out.toString();
    }

    /** How many character cells the text takes in a fixed-width font. */
    static int width(String text) {
        return text.codePoints().map(TextTable::width).sum();
    }

    private static int width(int c) {
        int type = Character.getType(c);
        if (type == Character.NON_SPACING_MARK || type == Character.ENCLOSING_MARK || type == Character.FORMAT) {
            return 0;
        }
        // East Asian wide and full-width characters, and emoji
        boolean wide = c >= 0x1100 && c <= 0x115F || c >= 0x2E80 && c <= 0xA4CF || c >= 0xAC00 && c <= 0xD7A3
                || c >= 0xF900 && c <= 0xFAFF || c >= 0xFE30 && c <= 0xFE4F || c >= 0xFF00 && c <= 0xFF60
                || c >= 0xFFE0 && c <= 0xFFE6 || c >= 0x1F300 && c <= 0x1FAFF || c >= 0x20000 && c <= 0x3FFFD;
        return wide ? 2 : 1;
    }
}
