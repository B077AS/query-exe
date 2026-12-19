package io.github.b077as.queryexe.generate;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Types;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import io.github.b077as.queryexe.engine.Dialect;
import io.github.b077as.queryexe.generate.TableModel.Column;
import io.github.b077as.queryexe.generate.TableModel.ForeignKey;
import net.datafaker.Faker;

/**
 * Produces the rows of one run, one at a time. Everything it needs from the database (parent keys, where sequences
 * start, values already taken) is read when it is built, so a mistake in the rules shows before anything is written.
 * The same table, rules and seed give the same rows; a table that has grown since gets different ones.
 */
final class RowSource {

    /** Parent rows a foreign key picks from. */
    private static final int MAX_PARENT_KEYS = 100_000;
    /** Rows whose distinct values can be kept in memory when only that guarantees uniqueness. */
    static final int MAX_TRACKED = 2_000_000;
    private static final int ATTEMPTS = 1_000;
    private static final String EMAIL_DOMAIN = "@example.com";
    private static final Pattern PLACEHOLDER = Pattern.compile("\\{(0+|n)}");

    @FunctionalInterface
    private interface Value {
        Object at(long row, Random random);
    }

    private final class Field {
        final Column column;
        final Rule rule;
        final Random random;
        Value value;
        private Faker faker;

        Field(Column column, Rule rule, long seed) {
            this.column = column;
            this.rule = rule;
            this.random = new Random(seed * 31 + column.name().hashCode());
        }

        /** Made on first use, and drawing from the column's own random, so the seed decides its values too. */
        Faker faker() {
            if (faker == null) {
                faker = new Faker(Locale.ENGLISH, random);
            }
            return faker;
        }
    }

    /** A foreign key being filled: every column of it comes from the same parent row. */
    private static final class Key {
        final List<Integer> positions = new ArrayList<>();
        final List<Object[]> parents = new ArrayList<>();
        Random random;
        double skew;
        int nullPercent;
        /** Each parent once (a unique foreign key): the next one to use, or -1 when picking freely. */
        int cursor = -1;
    }

    /** Columns that must be distinct together and have nothing that makes them so by construction. */
    private record Tracked(List<Integer> positions, String names, Set<String> taken) {
    }

    private final Connection connection;
    private final Dialect dialect;
    private final TableModel model;
    private final long total;
    private final List<Field> fields = new ArrayList<>();
    private final List<Key> keys = new ArrayList<>();
    private final List<Tracked> tracked = new ArrayList<>();
    private long existingRows = -1;

    RowSource(Connection connection, Dialect dialect, TableModel model, Map<String, Rule> rules, long total, long seed) throws SQLException {
        this.connection = connection;
        this.dialect = dialect;
        this.model = model;
        this.total = total;
        // otherwise a second run would repeat the first, and collide with it wherever values must be distinct
        seed += 0x9E3779B97F4A7C15L * rowCount();
        for (Column column : model.columns()) {
            Rule rule = rules.get(column.name());
            if (rule == null) {
                throw invalid(column, "no generator was chosen");
            }
            if (rule.kind().equals(Rule.DATABASE)) {
                if (column.notNull() && !column.auto() && !column.generated() && !column.hasDefault()) {
                    throw invalid(column, "is required and the database has no value for it");
                }
                continue;
            }
            if (column.generated()) {
                throw invalid(column, "is computed by the database and cannot be written");
            }
            if (column.notNull() && (rule.kind().equals(Rule.NULL) || rule.nullPercent() > 0)) {
                throw invalid(column, column.category() == Category.BINARY ? "is a required binary column, which cannot be generated"
                        : "does not allow NULL");
            }
            fields.add(new Field(column, rule, seed));
        }
        for (Field field : fields) {
            if (!field.rule.kind().equals(Rule.FOREIGN_KEY) && !field.rule.kind().equals(Rule.NULL)) {
                field.value = value(field);
            }
        }
        foreignKeys(seed);
        trackUnique();
    }

    /** The columns the rows fill, in the order of {@link #next}. */
    List<Column> columns() {
        return fields.stream().map(f -> f.column).toList();
    }

    /** True for a column that is NULL in every row. */
    boolean alwaysNull(int position) {
        return fields.get(position).rule.kind().equals(Rule.NULL);
    }

    Object[] next(long row) {
        for (int attempt = 0; attempt < ATTEMPTS; attempt++) {
            Object[] values = new Object[fields.size()];
            for (int i = 0; i < fields.size(); i++) {
                Field field = fields.get(i);
                if (field.value != null) {
                    boolean empty = field.rule.nullPercent() > 0 && field.random.nextInt(100) < field.rule.nullPercent();
                    values[i] = empty ? null : field.value.at(row, field.random);
                }
            }
            for (Key key : keys) {
                if (key.nullPercent > 0 && key.random.nextInt(100) < key.nullPercent) {
                    continue;
                }
                Object[] parent = key.parents.get(key.cursor >= 0 ? key.cursor++ : pick(key.random, key.parents.size(), key.skew));
                for (int i = 0; i < key.positions.size(); i++) {
                    if (key.positions.get(i) >= 0) {
                        values[key.positions.get(i)] = parent[i];
                    }
                }
            }
            if (claim(values)) {
                return values;
            }
        }
        throw new IllegalStateException("Could not find a new combination for " + tracked.get(0).names()
                + " after " + row + " rows. Widen the ranges or add fewer rows.");
    }

    private boolean claim(Object[] values) {
        List<String> found = new ArrayList<>(tracked.size());
        for (Tracked set : tracked) {
            String tuple = tuple(set.positions().stream().map(i -> values[i]).toArray());
            if (tuple != null && set.taken().contains(tuple)) {
                return false;
            }
            found.add(tuple);
        }
        for (int i = 0; i < tracked.size(); i++) {
            if (found.get(i) != null) {
                tracked.get(i).taken().add(found.get(i));
            }
        }
        return true;
    }

    /** Values written one way so that generated and stored ones compare; null when any part is NULL (never a duplicate). */
    private static String tuple(Object[] parts) {
        StringBuilder out = new StringBuilder();
        for (Object part : parts) {
            if (part == null) {
                return null;
            }
            String text = part instanceof Number n ? new BigDecimal(n.toString()).stripTrailingZeros().toPlainString() : part.toString();
            out.append(text.toLowerCase(Locale.ROOT)).append('\u0000');
        }
        return out.toString();
    }

    private static int pick(Random random, int size, double skew) {
        return Math.min(size - 1, (int) (Math.pow(random.nextDouble(), skew) * size));
    }

    private static double skew(Rule rule) {
        return switch (rule.option("spread", "even")) {
            case "skewed" -> 3;
            case "heavy" -> 8;
            default -> 1;
        };
    }

    // ------------------------------------------------------------------------------------ keys and uniqueness

    private void foreignKeys(long seed) throws SQLException {
        Set<Integer> filled = new HashSet<>();
        for (ForeignKey foreign : model.foreignKeys()) {
            Key key = new Key();
            Field first = null;
            for (String name : foreign.columns()) {
                int position = -1;
                for (int i = 0; i < fields.size(); i++) {
                    if (fields.get(i).column.name().equals(name) && fields.get(i).rule.kind().equals(Rule.FOREIGN_KEY) && !filled.contains(i)) {
                        position = i;
                        filled.add(i);
                        first = first == null ? fields.get(i) : first;
                    }
                }
                key.positions.add(position);
            }
            if (first == null) {
                continue;
            }
            String columns = String.join(", ", foreign.parentColumns().stream().map(dialect::quoteIdentifier).toList());
            try (Statement statement = connection.createStatement()) {
                statement.setMaxRows(MAX_PARENT_KEYS);
                try (ResultSet rs = statement.executeQuery("SELECT " + columns + " FROM " + foreign.qualifiedParent())) {
                    while (rs.next()) {
                        Object[] parent = new Object[foreign.parentColumns().size()];
                        boolean complete = true;
                        for (int i = 0; i < parent.length; i++) {
                            parent[i] = rs.getObject(i + 1);
                            complete &= parent[i] != null;
                        }
                        if (complete) {
                            key.parents.add(parent);
                        }
                    }
                }
            }
            if (key.parents.isEmpty()) {
                throw invalid(first.column, "refers to " + foreign.parentName() + ", which has no rows. Add rows there first");
            }
            key.random = new Random(seed * 31 + first.column.name().hashCode());
            key.skew = skew(first.rule);
            key.nullPercent = first.rule.nullPercent();
            if (foreign.columns().size() == 1 && model.uniqueByItself(first.column.name())) {
                Set<String> used = existing(List.of(first.column.name()));
                key.parents.removeIf(parent -> used.contains(tuple(parent)));
                if (key.parents.size() < total) {
                    throw invalid(first.column, "must be unique and only " + key.parents.size() + " rows of " + foreign.parentName()
                            + " are still unused");
                }
                key.cursor = 0;
            }
            keys.add(key);
        }
        for (int i = 0; i < fields.size(); i++) {
            if (fields.get(i).rule.kind().equals(Rule.FOREIGN_KEY) && !filled.contains(i)) {
                throw invalid(fields.get(i).column, "has no foreign key");
            }
        }
    }

    private void trackUnique() throws SQLException {
        for (List<String> set : model.uniqueSets()) {
            List<Integer> positions = new ArrayList<>();
            boolean distinctAlready = false;
            for (String name : set) {
                for (int i = 0; i < fields.size(); i++) {
                    Field field = fields.get(i);
                    if (field.column.name().equals(name)) {
                        positions.add(i);
                        String kind = field.rule.kind();
                        distinctAlready |= kind.equals(Rule.SEQUENCE) || kind.equals(Rule.UUID) || kind.equals(Rule.HASH) || (kind.equals(Rule.EMAIL) && set.size() == 1)
                                || (set.size() == 1 && keys.stream().anyMatch(k -> k.cursor >= 0 && k.positions.contains(positionOf(name))));
                    }
                }
            }
            // a column left to the database makes the combination the database's business
            if (distinctAlready || positions.size() < set.size()) {
                continue;
            }
            String names = String.join(" + ", set);
            if (total > MAX_TRACKED) {
                throw new IllegalArgumentException(names + " must be unique. Use a sequence or UUID there, or add at most "
                        + String.format(Locale.ROOT, "%,d", MAX_TRACKED) + " rows at a time.");
            }
            tracked.add(new Tracked(positions, names, existing(set)));
        }
    }

    private int positionOf(String column) {
        for (int i = 0; i < fields.size(); i++) {
            if (fields.get(i).column.name().equals(column)) {
                return i;
            }
        }
        return -1;
    }

    private Set<String> existing(List<String> columns) throws SQLException {
        Set<String> taken = new HashSet<>();
        String list = String.join(", ", columns.stream().map(dialect::quoteIdentifier).toList());
        try (Statement statement = connection.createStatement()) {
            statement.setFetchSize(1_000);
            try (ResultSet rs = statement.executeQuery("SELECT " + list + " FROM " + model.qualifiedName())) {
                while (rs.next()) {
                    Object[] values = new Object[columns.size()];
                    for (int i = 0; i < values.length; i++) {
                        // as text for dates and the like, whose Java classes differ from the generated ones
                        Object value = rs.getObject(i + 1);
                        values[i] = value == null || value instanceof Number || value instanceof Boolean ? value : rs.getString(i + 1);
                    }
                    String tuple = tuple(values);
                    if (tuple != null) {
                        taken.add(tuple);
                    }
                    if (taken.size() > MAX_TRACKED) {
                        throw new IllegalArgumentException(String.join(" + ", columns)
                                + " must be unique and the table holds too many values to check. Use a sequence or UUID there.");
                    }
                }
            }
        }
        return taken;
    }

    // ------------------------------------------------------------------------------------ the generators

    private Value value(Field field) throws SQLException {
        Column column = field.column;
        Rule rule = field.rule;
        boolean unique = model.uniqueByItself(column.name());
        return switch (rule.kind()) {
            case Rule.INTEGER -> integers(column, rule);
            case Rule.DECIMAL -> decimals(column, rule);
            case Rule.BOOLEAN -> {
                long share = number(column, rule, "truePercent", "50").longValue();
                yield (row, random) -> random.nextInt(100) < share;
            }
            case Rule.DATE -> dates(column, rule);
            case Rule.TIME -> (row, random) -> LocalTime.ofSecondOfDay(random.nextInt(86_400));
            case Rule.SEQUENCE -> sequence(column, rule);
            case Rule.LIST -> weighted(column, rule);
            case Rule.WORDS -> {
                int min = Math.max(1, number(column, rule, "min", "1").intValue());
                int max = Math.min(500, Math.max(min, number(column, rule, "max", "3").intValue()));
                yield (row, random) -> fit(column, String.join(" ", field.faker().lorem().words(min + random.nextInt(max - min + 1))));
            }
            case Rule.NAME -> (row, random) -> fit(column, field.faker().name().firstName() + " " + field.faker().name().lastName());
            case Rule.FIRST_NAME -> (row, random) -> fit(column, field.faker().name().firstName());
            case Rule.LAST_NAME -> (row, random) -> fit(column, field.faker().name().lastName());
            case Rule.CITY -> (row, random) -> fit(column, field.faker().address().city());
            case Rule.COUNTRY -> (row, random) -> fit(column, field.faker().address().country());
            // not Datafaker's: its numbers can belong to real people (555 ones never do), and take far longer to make
            case Rule.PHONE -> (row, random) -> fit(column, String.format(Locale.ROOT, "+1-555-%03d-%04d", random.nextInt(1000), random.nextInt(10_000)));
            case Rule.EMAIL -> emails(field, unique);
            case Rule.UUID -> {
                if (column.size() > 0 && column.size() < 36 && column.category() == Category.TEXT) {
                    throw invalid(column, "is too short for a UUID (36 characters)");
                }
                yield (row, random) -> new java.util.UUID(random.nextLong() & 0xffffffffffff0fffL | 0x4000L,
                        random.nextLong() & 0x3fffffffffffffffL | 0x8000000000000000L).toString();
            }
            case Rule.HASH -> hashes(column, rule);
            case Rule.TEXT -> {
                int length = column.size() > 0 ? Math.min(column.size(), 12) : 12;
                yield (row, random) -> letters(random, length);
            }
            case Rule.JSON -> (row, random) -> "{\"id\": " + (row + 1) + ", \"tag\": \"" + field.faker().lorem().word() + "\", \"score\": "
                    + random.nextInt(100) + "}";
            case Rule.CONSTANT -> {
                String text = rule.options().getOrDefault("value", "");
                if (text.isEmpty() && column.category() != Category.TEXT) {
                    throw invalid(column, "needs a value");
                }
                Object value = parse(column, text);
                yield (row, random) -> value;
            }
            default -> throw invalid(column, "has an unknown generator: " + rule.kind());
        };
    }

    /** The hex digest of random bytes: it looks like a stored password hash or checksum and is never reversible to anything real. */
    private Value hashes(Column column, Rule rule) {
        String algorithm = rule.option("algorithm", "sha256").toLowerCase(Locale.ROOT);
        String javaName = switch (algorithm) {
            case "md5" -> "MD5";
            case "sha1" -> "SHA-1";
            case "sha256" -> "SHA-256";
            case "sha512" -> "SHA-512";
            default -> throw invalid(column, "has an unknown hash algorithm: " + algorithm);
        };
        int length = switch (algorithm) {
            case "md5" -> 32;
            case "sha1" -> 40;
            case "sha256" -> 64;
            default -> 128;
        };
        if (column.size() > 0 && column.size() < length && column.category() == Category.TEXT) {
            throw invalid(column, "is too short for a " + algorithm.toUpperCase(Locale.ROOT) + " hash (" + length + " characters)");
        }
        return (row, random) -> {
            byte[] seed = new byte[16];
            random.nextBytes(seed);
            try {
                return java.util.HexFormat.of().formatHex(java.security.MessageDigest.getInstance(javaName).digest(seed));
            } catch (java.security.NoSuchAlgorithmException e) {
                throw new IllegalStateException(e);
            }
        };
    }

    private Value integers(Column column, Rule rule) {
        long min = number(column, rule, "min", "0").longValue();
        long max = Math.min(number(column, rule, "max", "1000").longValue(), largest(column));
        if (max < min) {
            throw invalid(column, "has a maximum below its minimum (the type goes up to " + largest(column) + ")");
        }
        double skew = skew(rule);
        double span = (double) max - min + 1;
        return (row, random) -> Math.min(max, min + (long) (Math.pow(random.nextDouble(), skew) * span));
    }

    private static long largest(Column column) {
        return switch (column.jdbcType()) {
            case Types.TINYINT -> 127;
            case Types.SMALLINT -> Short.MAX_VALUE;
            // SQLite integers are 64 bits whatever the declared type says
            case Types.INTEGER -> column.typeName().equalsIgnoreCase("INTEGER") && column.size() == 0 ? Long.MAX_VALUE : Integer.MAX_VALUE;
            default -> Long.MAX_VALUE;
        };
    }

    private Value decimals(Column column, Rule rule) {
        boolean bounded = column.size() > 0 && column.size() <= 38 && column.scale() >= 0 && column.scale() <= column.size()
                && (column.jdbcType() == Types.DECIMAL || column.jdbcType() == Types.NUMERIC);
        int scale = bounded ? column.scale() : 2;
        BigDecimal min = number(column, rule, "min", "0");
        BigDecimal max = number(column, rule, "max", "1000");
        if (bounded) {
            BigDecimal limit = BigDecimal.ONE.movePointRight(column.size() - column.scale()).subtract(BigDecimal.ONE.movePointLeft(scale));
            max = max.min(limit);
            min = min.max(limit.negate());
        }
        if (max.compareTo(min) < 0) {
            throw invalid(column, "has a maximum below its minimum");
        }
        BigDecimal low = min;
        BigDecimal span = max.subtract(min);
        return (row, random) -> low.add(span.multiply(BigDecimal.valueOf(random.nextDouble()))).setScale(scale, RoundingMode.DOWN);
    }

    private Value dates(Column column, Rule rule) {
        LocalDate today = LocalDate.now();
        LocalDate from = date(column, rule.option("from", today.minusYears(2).toString()));
        LocalDate to = date(column, rule.option("to", today.toString()));
        if (to.isBefore(from)) {
            throw invalid(column, "ends before it starts");
        }
        long start = from.atStartOfDay().toEpochSecond(ZoneOffset.UTC);
        long seconds = to.plusDays(1).atStartOfDay().toEpochSecond(ZoneOffset.UTC) - start;
        boolean ordered = rule.option("order", "random").equals("ordered");
        return (row, random) -> {
            long offset = ordered ? (long) ((double) row / Math.max(1, total) * seconds) : (long) (random.nextDouble() * seconds);
            LocalDateTime moment = LocalDateTime.ofEpochSecond(start + offset, 0, ZoneOffset.UTC);
            return switch (column.category()) {
                case DATE -> moment.toLocalDate();
                case TIMESTAMP_TZ -> moment.atOffset(ZoneOffset.UTC);
                case TEXT -> moment.toLocalDate().toString();
                default -> moment;
            };
        };
    }

    private static LocalDate date(Column column, String text) {
        try {
            return LocalDate.parse(text);
        } catch (DateTimeParseException e) {
            throw invalid(column, "needs dates written as 2026-01-31");
        }
    }

    /** Numbers (or a pattern around numbers) that continue after what the table holds. */
    private Value sequence(Column column, Rule rule) throws SQLException {
        String quoted = dialect.quoteIdentifier(column.name());
        if (column.category() == Category.INTEGER) {
            long start = rule.option("start", "").isEmpty()
                    ? maximum(quoted) + 1
                    : number(column, rule, "start", "1").longValue();
            if (start > largest(column) - total + 1) {
                throw invalid(column, "would go past the largest number of its type (" + largest(column) + ")");
            }
            return (row, random) -> start + row;
        }
        String pattern = rule.option("pattern", "{n}");
        Matcher matcher = PLACEHOLDER.matcher(pattern);
        if (!matcher.find()) {
            throw invalid(column, "needs {n} or {0000} in its pattern, where the number goes");
        }
        String prefix = pattern.substring(0, matcher.start());
        String suffix = pattern.substring(matcher.end());
        int digits = matcher.group(1).equals("n") ? 1 : matcher.group(1).length();
        long start = Math.max(rowCount(), highestNumber(quoted, prefix, suffix)) + 1;
        String format = "%0" + digits + "d";
        int longest = prefix.length() + suffix.length() + String.format(Locale.ROOT, format, start + total - 1).length();
        if (column.size() > 0 && longest > column.size()) {
            throw invalid(column, "holds " + column.size() + " characters and the pattern needs " + longest);
        }
        return (row, random) -> prefix + String.format(Locale.ROOT, format, start + row) + suffix;
    }

    private long maximum(String quotedColumn) throws SQLException {
        try (Statement statement = connection.createStatement();
             ResultSet rs = statement.executeQuery("SELECT MAX(" + quotedColumn + ") FROM " + model.qualifiedName())) {
            rs.next();
            return Math.max(0, rs.getLong(1));
        }
    }

    /** The number in the last stored value shaped like the pattern, so a sequence does not repeat it. */
    private long highestNumber(String quotedColumn, String prefix, String suffix) throws SQLException {
        String like = (prefix + "%" + suffix).replace("'", "''");
        try (Statement statement = connection.createStatement(); ResultSet rs = statement.executeQuery(
                "SELECT MAX(" + quotedColumn + ") FROM " + model.qualifiedName() + " WHERE " + quotedColumn + " LIKE '" + like + "'")) {
            String last = rs.next() ? rs.getString(1) : null;
            if (last == null || last.length() < prefix.length() + suffix.length()) {
                return 0;
            }
            String middle = last.substring(prefix.length(), last.length() - suffix.length()).stripTrailing();
            return middle.matches("\\d{1,18}") ? Long.parseLong(middle) : 0;
        }
    }

    private long rowCount() throws SQLException {
        if (existingRows < 0) {
            existingRows = TableModel.count(connection, model.qualifiedName());
        }
        return existingRows;
    }

    /** Addresses at example.com, which never reaches anyone. A unique column gets a growing number in each. */
    private Value emails(Field field, boolean unique) throws SQLException {
        Column column = field.column;
        long start = unique ? rowCount() + 1 : 0;
        // what the number and the domain leave for the name
        int room = column.size() > 0 ? column.size() - EMAIL_DOMAIN.length() - String.valueOf(unique ? start + total : 999).length()
                : Integer.MAX_VALUE;
        if (room < 1) {
            throw invalid(column, "is too short for " + (unique ? "unique " : "") + "email addresses");
        }
        return (row, random) -> {
            String name = (field.faker().name().firstName() + "." + field.faker().name().lastName()).toLowerCase(Locale.ROOT)
                    .replaceAll("[^a-z.]", "");
            return name.substring(0, Math.min(room, name.length())) + (unique ? start + row : random.nextInt(1000)) + EMAIL_DOMAIN;
        };
    }

    private static String letters(Random random, int length) {
        StringBuilder out = new StringBuilder(length);
        for (int i = 0; i < length; i++) {
            out.append((char) ('a' + random.nextInt(26)));
        }
        return out.toString();
    }
    private Value weighted(Column column, Rule rule) {
        Map<String, Long> weights = new LinkedHashMap<>();
        for (String line : rule.options().getOrDefault("values", "").split("\n")) {
            int tab = line.indexOf('\t');
            if (tab < 0) {
                continue;
            }
            String weight = line.substring(0, tab).trim();
            if (!weight.matches("\\d{1,9}")) {
                throw invalid(column, "has a weight that is not a whole number: " + weight);
            }
            weights.merge(line.substring(tab + 1), Long.parseLong(weight), Long::sum);
        }
        long sum = weights.values().stream().mapToLong(Long::longValue).sum();
        if (sum <= 0) {
            throw invalid(column, "needs at least one value with a weight above 0");
        }
        List<Object> values = new ArrayList<>();
        long[] upTo = new long[weights.size()];
        long running = 0;
        for (Map.Entry<String, Long> entry : weights.entrySet()) {
            running += entry.getValue();
            upTo[values.size()] = running;
            values.add(parse(column, entry.getKey()));
        }
        return (row, random) -> {
            long at = (long) (random.nextDouble() * sum);
            int i = 0;
            while (upTo[i] <= at) {
                i++;
            }
            return values.get(i);
        };
    }

    /** A typed-in value as the Java value the column takes; types without one stay text for the database to read. */
    private static Object parse(Column column, String text) {
        return switch (column.category()) {
            case INTEGER, DECIMAL -> {
                try {
                    BigDecimal number = new BigDecimal(text.trim());
                    yield column.category() == Category.INTEGER ? (Object) number.longValueExact() : number;
                } catch (NumberFormatException | ArithmeticException e) {
                    throw invalid(column, "does not take the value " + text);
                }
            }
            case BOOLEAN -> {
                String lower = text.trim().toLowerCase(Locale.ROOT);
                if (!List.of("true", "false", "1", "0").contains(lower)) {
                    throw invalid(column, "takes true or false");
                }
                yield lower.equals("true") || lower.equals("1");
            }
            case TEXT -> {
                if (column.size() > 0 && text.length() > column.size()) {
                    throw invalid(column, "holds " + column.size() + " characters, too few for " + text);
                }
                yield text;
            }
            default -> text;
        };
    }

    private static String fit(Column column, String text) {
        return column.size() > 0 && text.length() > column.size() ? text.substring(0, column.size()).stripTrailing() : text;
    }

    private static BigDecimal number(Column column, Rule rule, String key, String fallback) {
        try {
            return new BigDecimal(rule.option(key, fallback));
        } catch (NumberFormatException e) {
            throw invalid(column, "needs a number for " + key);
        }
    }

    private static IllegalArgumentException invalid(Column column, String problem) {
        return new IllegalArgumentException(column.name() + " " + problem + ".");
    }
}
