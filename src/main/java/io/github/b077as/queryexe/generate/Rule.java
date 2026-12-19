package io.github.b077as.queryexe.generate;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * How one column is filled.
 *
 * @param kind        one of the constants here
 * @param options     the settings of that kind, as text (what the page edits)
 * @param nullPercent share of rows left NULL, 0 to 100
 */
public record Rule(String kind, Map<String, String> options, int nullPercent) {

    /** Left out of the insert: the database fills it. */
    public static final String DATABASE = "database";
    public static final String NULL = "null";
    public static final String FOREIGN_KEY = "fk";
    public static final String SEQUENCE = "sequence";
    public static final String INTEGER = "integer";
    public static final String DECIMAL = "decimal";
    public static final String BOOLEAN = "boolean";
    public static final String DATE = "date";
    public static final String TIME = "time";
    public static final String LIST = "list";
    public static final String WORDS = "words";
    public static final String NAME = "name";
    public static final String FIRST_NAME = "firstName";
    public static final String LAST_NAME = "lastName";
    public static final String EMAIL = "email";
    public static final String CITY = "city";
    public static final String COUNTRY = "country";
    public static final String PHONE = "phone";
    public static final String UUID = "uuid";
    public static final String HASH = "hash";
    public static final String TEXT = "text";
    public static final String JSON = "json";
    public static final String CONSTANT = "constant";

    public Rule {
        options = options == null ? Map.of() : new LinkedHashMap<>(options);
        nullPercent = Math.max(0, Math.min(100, nullPercent));
    }

    static Rule of(String kind, String... keysAndValues) {
        Map<String, String> options = new LinkedHashMap<>();
        for (int i = 0; i < keysAndValues.length; i += 2) {
            options.put(keysAndValues[i], keysAndValues[i + 1]);
        }
        return new Rule(kind, options, 0);
    }

    Rule withNulls(int percent) {
        return new Rule(kind, options, percent);
    }

    String option(String key, String fallback) {
        String value = options.get(key);
        return value == null || value.isBlank() ? fallback : value.trim();
    }
}
