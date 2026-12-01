package io.github.b077as.queryexe.generate;

import java.sql.Types;
import java.util.Locale;

/** The families of column types the generator knows how to fill. */
public enum Category {
    INTEGER, DECIMAL, BOOLEAN, DATE, TIME, TIMESTAMP, TIMESTAMP_TZ, TEXT, UUID, JSON, ENUM, BINARY, OTHER;

    /**
     * The type name decides first: drivers report dates, booleans and UUIDs under all sorts of JDBC types.
     *
     * @param jdbcType a {@link Types} constant
     */
    static Category of(int jdbcType, String typeName, int size) {
        String name = typeName.toLowerCase(Locale.ROOT).replaceAll("\\(.*?\\)", "").trim();
        switch (jdbcType) {
            case Types.BINARY, Types.VARBINARY, Types.LONGVARBINARY, Types.BLOB -> {
                return name.equals("uuid") ? UUID : name.equals("json") ? JSON : BINARY;
            }
            case Types.ARRAY, Types.STRUCT -> {
                return OTHER;
            }
            default -> {
            }
        }
        if (name.startsWith("bool") || jdbcType == Types.BOOLEAN || (jdbcType == Types.BIT && size <= 1)) {
            return BOOLEAN;
        }
        return switch (name) {
            case "uuid", "uniqueidentifier" -> UUID;
            case "json", "jsonb" -> JSON;
            case "timestamptz", "timestamp with time zone", "datetimeoffset" -> TIMESTAMP_TZ;
            case "timestamp", "timestamp without time zone", "datetime", "datetime2", "smalldatetime" -> TIMESTAMP;
            case "date" -> DATE;
            case "time", "time without time zone" -> TIME;
            case "enum" -> ENUM;
            case "timetz", "time with time zone", "interval", "set", "xml", "bit", "varbit" -> OTHER;
            case "year" -> INTEGER;
            default -> switch (jdbcType) {
                case Types.TINYINT, Types.SMALLINT, Types.INTEGER, Types.BIGINT -> INTEGER;
                case Types.DECIMAL, Types.NUMERIC, Types.REAL, Types.FLOAT, Types.DOUBLE -> DECIMAL;
                case Types.CHAR, Types.VARCHAR, Types.LONGVARCHAR, Types.NCHAR, Types.NVARCHAR, Types.LONGNVARCHAR, Types.CLOB, Types.NCLOB -> TEXT;
                case Types.DATE -> DATE;
                case Types.TIME -> TIME;
                case Types.TIMESTAMP -> TIMESTAMP;
                case Types.TIMESTAMP_WITH_TIMEZONE -> TIMESTAMP_TZ;
                default -> OTHER;
            };
        };
    }

    boolean temporal() {
        return this == DATE || this == TIMESTAMP || this == TIMESTAMP_TZ;
    }
}
