package io.github.b077as.queryexe.generate;

import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import io.github.b077as.queryexe.engine.Dialect;
import io.github.b077as.queryexe.engine.SchemaReader;
import io.github.b077as.queryexe.schema.ColumnData;
import io.github.b077as.queryexe.schema.ForeignKeyData;
import io.github.b077as.queryexe.schema.IndexData;

import lombok.extern.slf4j.Slf4j;

/** What the generator needs to know about a table, read once from the database. */
@Slf4j
public record TableModel(String table, String qualifiedName, List<Column> columns, List<List<String>> uniqueSets, List<ForeignKey> foreignKeys) {

    /**
     * @param size   characters for text, digits for numbers; 0 when unlimited or unknown
     * @param auto   numbered by the database
     * @param values the labels of an enum column, otherwise empty
     */
    public record Column(String name, String typeName, int jdbcType, Category category, int size, int scale, boolean notNull,
                         boolean primaryKey, boolean auto, boolean generated, boolean hasDefault, List<String> values) {
    }

    public record ForeignKey(List<String> columns, String parentName, String qualifiedParent, List<String> parentColumns) {
    }

    Column column(String name) {
        return columns.stream().filter(c -> c.name().equals(name)).findFirst()
                .orElseThrow(() -> new IllegalArgumentException("The table has no column " + name + ". Open the dialog again."));
    }

    ForeignKey foreignKeyOf(String column) {
        return foreignKeys.stream().filter(k -> k.columns().contains(column)).findFirst().orElse(null);
    }

    /** True when the column alone must hold distinct values. */
    boolean uniqueByItself(String column) {
        return uniqueSets.stream().anyMatch(set -> set.size() == 1 && set.get(0).equals(column));
    }

    public static TableModel read(SchemaReader reader, String container, String table) throws SQLException {
        Dialect dialect = reader.getDialect();
        Connection connection = reader.getConnection();
        String qualified = dialect.qualifyContainerTable(container, table);

        Map<String, ColumnData> described = new LinkedHashMap<>();
        for (ColumnData column : reader.getColumnsForTable(container, table)) {
            described.put(column.getColumnName(), column);
        }
        if (described.isEmpty()) {
            throw new SQLException("The table " + table + " was not found.");
        }
        Set<String> primaryKey = new LinkedHashSet<>();
        described.values().stream().filter(ColumnData::isPrimaryKey).forEach(c -> primaryKey.add(c.getColumnName()));

        Map<String, List<String>> enums = reader.getEnumValues(container, table);
        String[] scope = reader.tableScope(container, table);
        Map<String, Column> columns = new LinkedHashMap<>();
        DatabaseMetaData meta = connection.getMetaData();
        try (ResultSet rs = meta.getColumns(scope[0], scope[1], scope[2], null)) {
            while (rs.next()) {
                // the table name is a pattern to the driver: "my_table" would also match "myXtable"
                String name = rs.getString("COLUMN_NAME");
                String schema = rs.getString("TABLE_SCHEM");
                if (!scope[2].equals(rs.getString("TABLE_NAME")) || (scope[1] != null && schema != null && !scope[1].equalsIgnoreCase(schema))
                        || !described.containsKey(name)) {
                    continue;
                }
                ColumnData info = described.get(name);
                int jdbcType = rs.getInt("DATA_TYPE");
                String typeName = String.valueOf(rs.getString("TYPE_NAME"));
                int size = rs.getInt("COLUMN_SIZE");
                int scale = rs.getInt("DECIMAL_DIGITS");
                if (rs.wasNull()) {
                    scale = -1;
                }
                boolean notNull = info.isNotNull() || rs.getInt("NULLABLE") == DatabaseMetaData.columnNoNulls;
                boolean auto = info.isAutoIncrement() || "YES".equalsIgnoreCase(text(rs, "IS_AUTOINCREMENT"));
                boolean hasDefault = text(rs, "COLUMN_DEF") != null || info.getDefaultValue() != null;
                boolean generated = "YES".equalsIgnoreCase(text(rs, "IS_GENERATEDCOLUMN"))
                        && !(hasDefault && dialect.flagsDefaultsAsGenerated());
                // SQL Server's rowversion, which it calls timestamp, is written by the server only
                generated |= typeName.equalsIgnoreCase("timestamp") && jdbcType == java.sql.Types.BINARY;
                // a single INTEGER PRIMARY KEY in SQLite is the row id, which numbers itself
                if (dialect.numbersIntegerPrimaryKey() && primaryKey.equals(Set.of(name)) && info.getDataType().equalsIgnoreCase("INTEGER")) {
                    auto = true;
                }
                List<String> values = enums.getOrDefault(name, List.of());
                Category category = values.isEmpty() ? Category.of(jdbcType, typeName, size) : Category.ENUM;
                int[] declared = declaredSize(info.getDataType());
                if (declared != null && (category == Category.TEXT || category == Category.DECIMAL)) {
                    size = declared[0];
                    scale = declared[1];
                } else if (!dialect.reportsColumnSizes()) {
                    size = 0;
                    scale = -1;
                }
                columns.put(name, new Column(name, typeName, jdbcType, category, size, scale, notNull, primaryKey.contains(name), auto,
                        generated, hasDefault, values));
            }
        }
        List<Column> ordered = new ArrayList<>();
        for (String name : described.keySet()) {
            Column column = columns.get(name);
            if (column == null) {
                throw new SQLException("The type of column " + name + " could not be read.");
            }
            ordered.add(column);
        }

        Set<List<String>> uniqueSets = new LinkedHashSet<>();
        if (!primaryKey.isEmpty()) {
            uniqueSets.add(List.copyOf(primaryKey));
        }
        described.values().stream().filter(c -> c.isUnique() && !c.isPrimaryKey() && !partOfComposite(c, described))
                .forEach(c -> uniqueSets.add(List.of(c.getColumnName())));
        try {
            for (IndexData index : reader.getIndexes(container, table)) {
                if (index.isUnique() && columns.keySet().containsAll(index.getColumns())
                        && !(index.getColumns().size() == primaryKey.size() && primaryKey.containsAll(index.getColumns()))) {
                    uniqueSets.add(List.copyOf(index.getColumns()));
                }
            }
        } catch (SQLException e) {
            log.warn("No indexes for {}: {}", table, e.getMessage());
        }

        List<ForeignKey> foreignKeys = new ArrayList<>();
        for (ForeignKeyData key : reader.extractForeignKeys(container, table).values()) {
            if (columns.keySet().containsAll(key.allLocalColumns())) {
                foreignKeys.add(new ForeignKey(key.allLocalColumns(), key.getReferenceTable(),
                        dialect.qualifyReference(container, key), key.allReferenceColumns()));
            }
        }
        return new TableModel(table, qualified, ordered, new ArrayList<>(uniqueSets), foreignKeys);
    }

    /** Some readers mark every column of a multi-column UNIQUE constraint as unique; it only is together with the others. */
    private static boolean partOfComposite(ColumnData column, Map<String, ColumnData> all) {
        String constraint = column.getUniqueIndexName();
        return constraint != null && all.values().stream().filter(c -> constraint.equals(c.getUniqueIndexName())).count() > 1;
    }

    /** {length or precision, scale} as written in the type, e.g. VARCHAR(20) or DECIMAL(10,2); null when the type states none. */
    private static int[] declaredSize(String type) {
        var matcher = java.util.regex.Pattern.compile("\\(\\s*(\\d{1,9})\\s*(?:,\\s*(\\d{1,4})\\s*)?\\)").matcher(String.valueOf(type));
        if (!matcher.find()) {
            return null;
        }
        return new int[] {Integer.parseInt(matcher.group(1)), matcher.group(2) == null ? 0 : Integer.parseInt(matcher.group(2))};
    }

    /** Metadata columns some drivers leave out. */
    private static String text(ResultSet rs, String column) {
        try {
            return rs.getString(column);
        } catch (SQLException e) {
            return null;
        }
    }

    static long count(Connection connection, String qualifiedName) throws SQLException {
        try (Statement statement = connection.createStatement(); ResultSet rs = statement.executeQuery("SELECT COUNT(*) FROM " + qualifiedName)) {
            rs.next();
            return rs.getLong(1);
        }
    }
}
