package io.github.b077as.queryexe.generate;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.LongConsumer;

import io.github.b077as.queryexe.engine.Dialect;
import io.github.b077as.queryexe.generate.TableModel.Column;
import io.github.b077as.queryexe.query.ChangeApplier;

import lombok.experimental.UtilityClass;

/** Writes the rows of a {@link RowSource} with INSERT statements that carry many rows each. */
@UtilityClass
class Inserter {

    /** What every supported engine accepts in one statement (SQL Server stops at 2100 parameters and 1000 rows). */
    private static final int MAX_PARAMETERS = 2_000;
    private static final int MAX_ROWS_PER_STATEMENT = 1_000;

    /**
     * Inserts {@code total} rows, committing after every {@code batch} of them when {@code commit} is set; otherwise
     * everything stays in the caller's transaction. The connection must not be in autocommit mode.
     *
     * @param running   told each statement while it runs, so it can be cancelled, and null once it is done
     * @param committed told how many rows are in after each batch
     */
    static void insert(Connection connection, Dialect dialect, TableModel model, RowSource source, long total, int batch, boolean commit,
                       BooleanSupplier stopped, Consumer<PreparedStatement> running, LongConsumer committed) throws SQLException {
        List<Column> columns = source.columns();
        int parameters = 0;
        for (int i = 0; i < columns.size(); i++) {
            parameters += source.alwaysNull(i) ? 0 : 1;
        }
        // with no columns to name there is only the engine's "all defaults" insert, one row at a time
        int perStatement = columns.isEmpty() ? 1
                : Math.max(1, Math.min(Math.min(batch, MAX_ROWS_PER_STATEMENT), MAX_PARAMETERS / Math.max(1, parameters)));

        PreparedStatement full = null;
        try {
            long done = 0;
            while (done < total && !stopped.getAsBoolean()) {
                long end = Math.min(total, done + batch);
                long row = done;
                while (row < end && !stopped.getAsBoolean()) {
                    int rows = (int) Math.min(perStatement, end - row);
                    boolean whole = rows == perStatement;
                    PreparedStatement statement = whole && full != null ? full
                            : connection.prepareStatement(sql(dialect, model, source, rows));
                    if (whole) {
                        full = statement;
                    }
                    try {
                        List<Object> values = new ArrayList<>(rows * parameters);
                        for (int r = 0; r < rows; r++) {
                            Object[] next = source.next(row + r);
                            for (int c = 0; c < next.length; c++) {
                                if (!source.alwaysNull(c)) {
                                    values.add(next[c] == null ? null : dialect.generatedValue(columns.get(c).typeName(), next[c]));
                                }
                            }
                        }
                        ChangeApplier.bindParameters(statement, values);
                        running.accept(statement);
                        try {
                            statement.executeUpdate();
                        } finally {
                            // only an insert may be cancelled: SQLite interrupts the whole connection, a commit included
                            running.accept(null);
                        }
                    } finally {
                        if (!whole) {
                            statement.close();
                        }
                    }
                    row += rows;
                }
                if (row < end) {
                    break; // stopped inside a batch: the caller rolls it back
                }
                if (commit) {
                    connection.commit();
                }
                done = end;
                committed.accept(done);
            }
        } finally {
            if (full != null) {
                full.close();
            }
        }
    }

    private static String sql(Dialect dialect, TableModel model, RowSource source, int rows) {
        List<Column> columns = source.columns();
        if (columns.isEmpty()) {
            return dialect.generateDefaultsOnlyInsert(model.qualifiedName());
        }
        List<String> names = new ArrayList<>();
        List<String> marks = new ArrayList<>();
        for (int i = 0; i < columns.size(); i++) {
            names.add(dialect.quoteIdentifier(columns.get(i).name()));
            marks.add(source.alwaysNull(i) ? "NULL" : "?");
        }
        String tuple = "(" + String.join(", ", marks) + ")";
        return "INSERT INTO " + model.qualifiedName() + " (" + String.join(", ", names) + ") VALUES "
                + String.join(", ", Collections.nCopies(rows, tuple));
    }
}
