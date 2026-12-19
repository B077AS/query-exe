package io.github.b077as.queryexe.generate;

import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Pattern;

import io.github.b077as.queryexe.engine.Dialect;
import io.github.b077as.queryexe.generate.TableModel.Column;
import io.github.b077as.queryexe.generate.TableModel.ForeignKey;

import lombok.experimental.UtilityClass;
import lombok.extern.slf4j.Slf4j;

/** The generator each column starts with, guessed from its type, name, keys and the rows already there. */
@Slf4j
@UtilityClass
public class Suggestions {

    private static final int SAMPLE_ROWS = 1_000;
    private static final int MAX_CATEGORIES = 10;
    private static final Pattern CATEGORY_NAME = Pattern.compile(".*(status|state|type|kind|category|role|level|priority|currency|gender).*");

    /** The kinds that make sense for a column, the ones the page offers. */
    static List<String> kinds(TableModel model, Column column) {
        List<String> kinds = new ArrayList<>();
        if (column.generated()) {
            return List.of(Rule.DATABASE);
        }
        if (model.foreignKeyOf(column.name()) != null) {
            kinds.add(Rule.FOREIGN_KEY);
        }
        kinds.addAll(switch (column.category()) {
            case INTEGER -> List.of(Rule.INTEGER, Rule.SEQUENCE, Rule.LIST, Rule.CONSTANT);
            case DECIMAL -> List.of(Rule.DECIMAL, Rule.LIST, Rule.CONSTANT);
            case BOOLEAN -> List.of(Rule.BOOLEAN, Rule.CONSTANT);
            case DATE, TIMESTAMP, TIMESTAMP_TZ -> List.of(Rule.DATE, Rule.CONSTANT);
            case TIME -> List.of(Rule.TIME, Rule.CONSTANT);
            case TEXT -> List.of(Rule.WORDS, Rule.NAME, Rule.FIRST_NAME, Rule.LAST_NAME, Rule.EMAIL, Rule.CITY, Rule.COUNTRY, Rule.PHONE,
                    Rule.UUID, Rule.HASH, Rule.SEQUENCE, Rule.LIST, Rule.TEXT, Rule.CONSTANT);
            case UUID -> List.of(Rule.UUID, Rule.CONSTANT);
            case ENUM -> List.of(Rule.LIST, Rule.CONSTANT);
            case JSON -> List.of(Rule.JSON, Rule.CONSTANT);
            case OTHER -> List.of(Rule.CONSTANT, Rule.LIST);
            case BINARY -> List.<String>of();
        });
        if (!column.notNull()) {
            kinds.add(Rule.NULL);
        }
        if (column.auto() || column.hasDefault()) {
            kinds.add(Rule.DATABASE);
        }
        // a required binary column without a default: nothing can fill it, which the run will say
        return kinds.isEmpty() ? List.of(Rule.NULL) : kinds;
    }

    static Rule suggest(Connection connection, Dialect dialect, TableModel model, Column column) {
        if (column.generated() || column.auto() || (column.primaryKey() && column.hasDefault())) {
            return Rule.of(Rule.DATABASE);
        }
        ForeignKey key = model.foreignKeyOf(column.name());
        if (key != null) {
            // an optional key into an empty table can only stay empty
            return !column.notNull() && isEmpty(connection, key.qualifiedParent()) ? Rule.of(Rule.NULL) : Rule.of(Rule.FOREIGN_KEY, "spread", "even");
        }
        if (column.category() == Category.BINARY || column.category() == Category.OTHER) {
            if (column.hasDefault()) {
                return Rule.of(Rule.DATABASE);
            }
            return column.notNull() ? Rule.of(column.category() == Category.BINARY ? Rule.NULL : Rule.CONSTANT) : Rule.of(Rule.NULL);
        }
        String name = column.name().toLowerCase(Locale.ROOT);
        if (model.uniqueByItself(column.name())) {
            switch (column.category()) {
                case INTEGER -> {
                    return Rule.of(Rule.SEQUENCE);
                }
                case TEXT -> {
                    if (name.contains("mail")) {
                        return Rule.of(Rule.EMAIL);
                    }
                    return Rule.of(Rule.SEQUENCE, "pattern", pattern(name, column.size()));
                }
                default -> {
                }
            }
        }
        if (column.category() == Category.ENUM) {
            return list(column.values().stream().collect(LinkedHashMap::new, (m, v) -> m.put(v, 1L), Map::putAll));
        }
        if ((column.category() == Category.TEXT || column.category() == Category.INTEGER) && CATEGORY_NAME.matcher(name).matches()) {
            Map<String, Long> existing = existingValues(connection, dialect, model, column);
            if (!existing.isEmpty()) {
                return list(existing);
            }
        }
        Rule rule = switch (column.category()) {
            case INTEGER -> integer(name, column);
            case DECIMAL -> Rule.of(Rule.DECIMAL, "min", "1", "max", name.matches(".*(rate|ratio|percent).*") ? "100" : "500");
            case BOOLEAN -> Rule.of(Rule.BOOLEAN, "truePercent", "50");
            case DATE, TIMESTAMP, TIMESTAMP_TZ -> dates(name);
            case TIME -> Rule.of(Rule.TIME);
            case TEXT -> text(name, column.typeName(), column.size());
            case UUID -> Rule.of(Rule.UUID);
            case JSON -> Rule.of(Rule.JSON);
            default -> Rule.of(Rule.NULL);
        };
        return !column.notNull() && name.matches(".*(note|comment|remark|deleted).*") ? rule.withNulls(80) : rule;
    }

    private static Rule integer(String name, Column column) {
        if (column.typeName().equalsIgnoreCase("year") || name.endsWith("year")) {
            return Rule.of(Rule.INTEGER, "min", "2000", "max", String.valueOf(LocalDate.now().getYear()), "spread", "even");
        }
        String min = "0";
        String max = "1000";
        if (name.equals("age") || name.endsWith("_age")) {
            min = "18";
            max = "80";
        } else if (name.matches(".*(qty|quantity).*")) {
            min = "1";
            max = "10";
        }
        return Rule.of(Rule.INTEGER, "min", min, "max", max, "spread", "even");
    }

    private static Rule dates(String name) {
        LocalDate today = LocalDate.now();
        if (name.contains("birth") || name.equals("dob")) {
            return Rule.of(Rule.DATE, "from", today.minusYears(80).toString(), "to", today.minusYears(18).toString(), "order", "random");
        }
        return Rule.of(Rule.DATE, "from", today.minusYears(2).toString(), "to", today.toString(), "order", "random");
    }

    /** What the name asks for; else random letters for CHAR and VARCHAR, and words for the long text types. */
    private static Rule text(String name, String typeName, int size) {
        if (name.contains("mail")) {
            return Rule.of(Rule.EMAIL);
        }
        if (name.matches(".*first.?name.*")) {
            return Rule.of(Rule.FIRST_NAME);
        }
        if (name.matches(".*(last.?name|surname).*")) {
            return Rule.of(Rule.LAST_NAME);
        }
        if (name.matches("(full_?name|name|.*(customer|user|contact|author|owner)_?name)")) {
            return Rule.of(Rule.NAME);
        }
        if (name.contains("city")) {
            return Rule.of(Rule.CITY);
        }
        if (name.contains("country")) {
            return size > 0 && size < 4 ? Rule.of(Rule.LIST, "values", "1\tUS\n1\tIT\n1\tDE\n1\tFR\n1\tGB") : Rule.of(Rule.COUNTRY);
        }
        if (name.matches(".*(phone|mobile|telephone).*")) {
            return Rule.of(Rule.PHONE);
        }
        if ((size <= 0 || size >= 32) && name.matches(".*(hash|digest|checksum|sha\\d*|md5).*")) {
            return Rule.of(Rule.HASH, "algorithm", hashAlgorithmFor(name, size));
        }
        if (name.matches(".*(uuid|guid).*")) {
            return Rule.of(Rule.UUID);
        }
        if (typeName.toLowerCase(Locale.ROOT).contains("char")) {
            return Rule.of(Rule.TEXT);
        }
        boolean prose = name.matches(".*(note|comment|description|body|content|text|message|remark).*");
        return Rule.of(Rule.WORDS, "min", prose ? "3" : "1", "max", prose ? "12" : "3");
    }

    /** The algorithm the column name asks for (md5, sha1...), else the one whose hex form fits the column. */
    private static String hashAlgorithmFor(String name, int size) {
        for (String algorithm : List.of("md5", "sha1", "sha256", "sha512")) {
            if (name.contains(algorithm)) {
                return algorithm;
            }
        }
        return size >= 128 ? "sha512" : size >= 64 || size <= 0 ? "sha256" : size >= 40 ? "sha1" : size >= 32 ? "md5" : "sha256";
    }

    private static String pattern(String name, int size) {
        String letters = name.replaceAll("[^a-z]", "");
        String prefix = letters.isEmpty() ? "ID" : letters.substring(0, Math.min(3, letters.length())).toUpperCase(Locale.ROOT);
        if (size > 0 && size < prefix.length() + 8) {
            return "{n}";
        }
        return prefix + "-{0000000}";
    }

    private static Rule list(Map<String, Long> weights) {
        StringBuilder values = new StringBuilder();
        long total = weights.values().stream().mapToLong(Long::longValue).sum();
        weights.forEach((value, count) -> values.append(Math.max(1, Math.round(count * 100.0 / total))).append('\t').append(value).append('\n'));
        return Rule.of(Rule.LIST, "values", values.toString().stripTrailing());
    }

    /** The values of a column that only has a few, with how often each occurs in the first rows. Empty when there are many. */
    private static Map<String, Long> existingValues(Connection connection, Dialect dialect, TableModel model, Column column) {
        Map<String, Long> counts = new LinkedHashMap<>();
        int rows = 0;
        try (Statement statement = connection.createStatement()) {
            statement.setMaxRows(SAMPLE_ROWS);
            try (ResultSet rs = statement.executeQuery("SELECT " + dialect.quoteIdentifier(column.name()) + " FROM " + model.qualifiedName())) {
                while (rs.next()) {
                    String value = rs.getString(1);
                    if (value == null || value.contains("\t") || value.contains("\n")) {
                        continue;
                    }
                    rows++;
                    counts.merge(value, 1L, Long::sum);
                    if (counts.size() > MAX_CATEGORIES) {
                        return Map.of();
                    }
                }
            }
        } catch (SQLException e) {
            log.debug("Could not sample {}: {}", column.name(), e.getMessage());
            return Map.of();
        }
        // a handful of rows that all differ says nothing about the column
        return rows >= 3 && counts.size() < rows ? counts : Map.of();
    }

    private static boolean isEmpty(Connection connection, String table) {
        try (Statement statement = connection.createStatement()) {
            statement.setMaxRows(1);
            try (ResultSet rs = statement.executeQuery("SELECT 1 FROM " + table)) {
                return !rs.next();
            }
        } catch (SQLException e) {
            log.debug("Could not look into {}: {}", table, e.getMessage());
            return false;
        }
    }
}
