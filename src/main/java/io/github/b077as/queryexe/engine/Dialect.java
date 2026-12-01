package io.github.b077as.queryexe.engine;

import io.github.b077as.queryexe.engine.SqlSyntax;
import io.github.b077as.queryexe.schema.ColumnData;
import io.github.b077as.queryexe.schema.ForeignKeyData;
import io.github.b077as.queryexe.query.RowTarget;

import java.sql.SQLException;
import java.util.List;
import java.util.Map;

/**
 * Everything one engine says in SQL that needs no connection: how names are quoted, how a table is created or altered,
 * which data types exist. Stateless, so one instance per engine is shared. Reading a database's structure is the
 * {@link SchemaReader}'s job; a dialect never touches JDBC.
 */
public abstract class Dialect {

    /** The data types offered in the table editor. */
    public abstract String[] getDataTypes();

    /** How scripts for this engine are split into statements. */
    public abstract SqlSyntax getSqlSyntax();

    public abstract String generateSelectScript(String tableName, String databaseName, int limit);

    /** One row of a result as an INSERT statement. */
    public abstract String generateRowInsertScript(List<String> row, RowTarget table);

    public abstract String generateCreateTableSQL(String databaseName, String tableName, List<ColumnData> columns, List<ForeignKeyData> foreignKeys);

    public abstract String generateAlterTableSQL(String databaseName, String oldTableName, String newTableName,
                                                 List<ColumnData> oldColumns, List<ColumnData> newColumns,
                                                 Map<String, ForeignKeyData> oldForeignKeys, List<ForeignKeyData> newForeignKeys,
                                                 Map<String, String> columnRenames) throws SQLException;

    public String quoteIdentifier(String identifier) {
        return "\"" + identifier.replace("\"", "\"\"") + "\"";
    }

    public String qualifyTable(String catalog, String schema, String table) {
        if (schema != null && !schema.isEmpty()) {
            return quoteIdentifier(schema) + "." + quoteIdentifier(table);
        }
        return quoteIdentifier(table);
    }

    /** A table named as the tree names it: its database or schema, then the table. */
    public String qualifyContainerTable(String container, String table) {
        return container == null || container.isEmpty() ? quoteIdentifier(table)
                : quoteIdentifier(container) + "." + quoteIdentifier(table);
    }

    /** The table a foreign key points to, for a key of a table in {@code container}. */
    public String qualifyReference(String container, ForeignKeyData key) {
        String where = key.getReferenceSchema() != null && !key.getReferenceSchema().isEmpty() ? key.getReferenceSchema()
                : key.getReferenceCatalog() != null && !key.getReferenceCatalog().isEmpty() ? key.getReferenceCatalog() : container;
        return qualifyContainerTable(where, key.getReferenceTable());
    }

    /** The statement that refreshes the planner's statistics of one table. */
    public String analyzeStatement(String qualifiedTable) {
        return "ANALYZE " + qualifiedTable;
    }

    /** What to bind for a generated value (numbers, text, booleans and java.time values) in a column of this type. */
    public Object generatedValue(String typeName, Object value) {
        return parameterValue(typeName, value);
    }

    /** True where a single INTEGER primary key numbers itself without being declared so (SQLite). */
    public boolean numbersIntegerPrimaryKey() {
        return false;
    }

    /** False where the driver's column sizes are not the declared ones, so only the type's own "(n)" can be trusted. */
    public boolean reportsColumnSizes() {
        return true;
    }

    /** True where the driver may call a column with an expression default "generated" although it can be written (MySQL, MariaDB). */
    public boolean flagsDefaultsAsGenerated() {
        return false;
    }

    public String generateDefaultsOnlyInsert(String qualifiedTable) {
        return "INSERT INTO " + qualifiedTable + " DEFAULT VALUES";
    }

    /**
     * What to bind for {@code value} in a column of type {@code typeName}, for engines that do not take it as it is.
     */
    public Object parameterValue(String typeName, Object value) {
        return value;
    }
}
