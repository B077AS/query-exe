package io.github.b077as.queryexe.generate;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.BiConsumer;

import io.github.b077as.queryexe.app.Async;
import io.github.b077as.queryexe.connection.ConnectionProfile;
import io.github.b077as.queryexe.connection.DatabaseConnection;
import io.github.b077as.queryexe.engine.Dialect;
import io.github.b077as.queryexe.engine.SchemaReader;
import io.github.b077as.queryexe.generate.TableModel.Column;
import io.github.b077as.queryexe.generate.TableModel.ForeignKey;
import io.github.b077as.queryexe.schema.SchemaService;

import lombok.extern.slf4j.Slf4j;

/**
 * Fills tables with generated rows. Every call works on a connection of its own. A run happens in the background and
 * reports through the events {@code generate.progress} and {@code generate.finished}. Blocking JDBC otherwise: call
 * off the UI thread.
 */
@Slf4j
public class GeneratorService {

    public static final long MAX_ROWS = 100_000_000;
    public static final int MAX_BATCH = 50_000;
    private static final int TEST_ROWS = 100;
    private static final int PREVIEW_ROWS = 6;
    private static final int SIZE_SAMPLE_ROWS = 50;
    private static final long PROGRESS_EVERY_MILLIS = 200;

    /** What a request fills: a table of an open connection. */
    public record Target(String connectionId, String container, String table) {
    }

    public record Settings(long rows, int batch, long seed, Map<String, Rule> rules) {
        public Settings {
            if (rows < 1 || rows > MAX_ROWS) {
                throw new IllegalArgumentException("Choose between 1 and 100,000,000 rows.");
            }
            if (batch < 1 || batch > MAX_BATCH) {
                throw new IllegalArgumentException("Choose a batch size between 1 and 50,000.");
            }
        }
    }

    public record ColumnView(String name, String type, boolean primaryKey, boolean unique, boolean notNull, String references,
                             List<String> kinds, Rule rule) {
    }

    public record Description(long rowCount, List<ColumnView> columns) {
    }

    public record Preview(List<String> columns, List<List<String>> rows, long bytesPerRow) {
    }

    /** The rows a run added, told apart by a number that only grows: {@code column > after AND column <= upTo}. */
    private record Range(String column, long after, long upTo) {
    }

    private static final class Job {
        final Target target;
        volatile boolean stopped;
        volatile boolean finished;
        volatile PreparedStatement running;
        volatile Range range;
        String qualifiedName;

        Job(Target target) {
            this.target = target;
        }

        /** Waits for a cancel under way, so that it cannot reach what the connection does next. */
        synchronized void running(PreparedStatement statement) {
            running = statement;
        }

        synchronized void stop() {
            stopped = true;
            if (running != null) {
                try {
                    running.cancel();
                } catch (SQLException | RuntimeException e) {
                    log.debug("Cancel failed: {}", e.getMessage());
                }
            }
        }
    }

    @FunctionalInterface
    private interface Work<T> {
        T run(Connection connection, SchemaReader reader) throws SQLException;
    }

    private final Map<String, Job> jobs = new ConcurrentHashMap<>();
    private final BiConsumer<String, Object> events;

    public GeneratorService(BiConsumer<String, Object> events) {
        this.events = events;
    }

    private <T> T onSession(String connectionId, Work<T> work) throws SQLException {
        DatabaseConnection databases = DatabaseConnection.getInstance();
        ConnectionProfile profile = databases.getProfile(connectionId);
        if (profile == null) {
            throw new IllegalStateException("This connection is not open. Connect first.");
        }
        Connection session = databases.openSession(profile);
        try {
            return work.run(session, profile.type().reader(session, profile));
        } finally {
            databases.closeSession(connectionId, session);
        }
    }

    public Description describe(Target target) throws SQLException {
        return onSession(target.connectionId(), (connection, reader) -> {
            TableModel model = TableModel.read(reader, target.container(), target.table());
            List<ColumnView> columns = new ArrayList<>();
            for (Column column : model.columns()) {
                ForeignKey key = model.foreignKeyOf(column.name());
                String references = key == null ? null
                        : key.parentName() + "." + key.parentColumns().get(Math.max(0, key.columns().indexOf(column.name())));
                columns.add(new ColumnView(column.name(), typeLabel(column), column.primaryKey(), model.uniqueByItself(column.name()),
                        column.notNull(), references, Suggestions.kinds(model, column),
                        Suggestions.suggest(connection, reader.getDialect(), model, column)));
            }
            return new Description(TableModel.count(connection, model.qualifiedName()), columns);
        });
    }

    private static String typeLabel(Column column) {
        String type = column.typeName().toLowerCase(java.util.Locale.ROOT);
        if (type.contains("(") || column.size() <= 0 || column.size() > 1_000_000) {
            return type;
        }
        if (column.category() == Category.TEXT) {
            return type + "(" + column.size() + ")";
        }
        if (column.category() == Category.DECIMAL && column.size() <= 38 && column.scale() > 0) {
            return type + "(" + column.size() + "," + column.scale() + ")";
        }
        return type;
    }

    /** The first rows a run with these settings would insert, and about how much room one row takes. */
    public Preview preview(Target target, Settings settings) throws SQLException {
        return onSession(target.connectionId(), (connection, reader) -> {
            TableModel model = TableModel.read(reader, target.container(), target.table());
            RowSource source = new RowSource(connection, reader.getDialect(), model, settings.rules(), settings.rows(), settings.seed());
            List<List<String>> rows = new ArrayList<>();
            long bytes = 0;
            long sampled = Math.min(settings.rows(), SIZE_SAMPLE_ROWS);
            for (int row = 0; row < sampled; row++) {
                Object[] values = source.next(row);
                // what a row costs besides its values: its header and the columns the database fills in
                bytes += 24 + 8L * (model.columns().size() - values.length);
                for (Object value : values) {
                    bytes += size(value);
                }
                if (row < PREVIEW_ROWS) {
                    List<String> shown = new ArrayList<>();
                    for (Object value : values) {
                        shown.add(value == null ? null : value.toString().replace('T', value instanceof java.time.temporal.Temporal ? ' ' : 'T'));
                    }
                    rows.add(shown);
                }
            }
            return new Preview(source.columns().stream().map(Column::name).toList(), rows, bytes / sampled);
        });
    }

    private static long size(Object value) {
        if (value == null || value instanceof Boolean) {
            return 1;
        }
        return value instanceof String text ? text.length() + 1 : 8;
    }

    /** Inserts up to 100 rows and takes them back, so that constraints and triggers have their say before a long run. */
    public int test(Target target, Settings settings) throws SQLException {
        return onSession(target.connectionId(), (connection, reader) -> {
            TableModel model = TableModel.read(reader, target.container(), target.table());
            RowSource source = new RowSource(connection, reader.getDialect(), model, settings.rules(), settings.rows(), settings.seed());
            int rows = (int) Math.min(TEST_ROWS, settings.rows());
            boolean autoCommit = connection.getAutoCommit();
            connection.setAutoCommit(false);
            try {
                Inserter.insert(connection, reader.getDialect(), model, source, rows, rows, false, () -> false, s -> {
                }, n -> {
                });
            } finally {
                connection.rollback();
                connection.setAutoCommit(autoCommit);
            }
            return rows;
        });
    }

    // ------------------------------------------------------------------------------------ a run

    /** Starts the run in the background; {@code jobId} is the page's name for it, carried by its events. */
    public void start(String jobId, Target target, Settings settings) {
        if (jobs.values().stream().anyMatch(j -> !j.finished && j.target.equals(target))) {
            throw new IllegalStateException("Rows are already being added to this table.");
        }
        Job job = new Job(target);
        if (jobs.putIfAbsent(jobId, job) != null) {
            throw new IllegalStateException("This run was already started.");
        }
        Async.run(() -> run(jobId, job, settings));
    }

    private void run(String jobId, Job job, Settings settings) {
        long started = System.currentTimeMillis();
        long[] inserted = {0};
        Map<String, Object> done = new HashMap<>();
        done.put("jobId", jobId);
        try {
            onSession(job.target.connectionId(), (connection, reader) -> {
                Dialect dialect = reader.getDialect();
                TableModel model = TableModel.read(reader, job.target.container(), job.target.table());
                job.qualifiedName = model.qualifiedName();
                RowSource source = new RowSource(connection, dialect, model, settings.rules(), settings.rows(), settings.seed());
                Column numbered = numberedKey(model, settings.rules());
                Long before = numbered == null ? null : maximum(connection, dialect, model, numbered);

                boolean autoCommit = connection.getAutoCommit();
                connection.setAutoCommit(false);
                long[] reported = {0};
                try {
                    Inserter.insert(connection, dialect, model, source, settings.rows(), settings.batch(), true, () -> job.stopped,
                            job::running, count -> {
                                inserted[0] = count;
                                long now = System.currentTimeMillis();
                                if (now - reported[0] >= PROGRESS_EVERY_MILLIS) {
                                    reported[0] = now;
                                    events.accept("generate.progress", Map.of("jobId", jobId, "inserted", count, "millis", now - started));
                                }
                            });
                } catch (SQLException e) {
                    // cancelling the statement under way is how Stop ends it
                    if (!job.stopped) {
                        throw e;
                    }
                } finally {
                    try {
                        // drops the batch that was under way; the committed ones stay
                        connection.rollback();
                        if (numbered != null && inserted[0] > 0) {
                            Long after = maximum(connection, dialect, model, numbered);
                            if (after != null) {
                                job.range = new Range(numbered.name(), before == null ? Long.MIN_VALUE : before, after);
                            }
                            connection.rollback();
                        }
                        connection.setAutoCommit(autoCommit);
                    } catch (SQLException e) {
                        log.warn("Could not wrap up the run: {}", e.getMessage());
                    }
                }
                done.put("millis", System.currentTimeMillis() - started);
                done.put("statistics", inserted[0] > 0 && analyze(connection, dialect, model));
                done.put("rowCount", TableModel.count(connection, model.qualifiedName()));
                return null;
            });
            done.put("status", job.stopped ? "stopped" : "done");
        } catch (SQLException | RuntimeException e) {
            if (job.stopped) {
                done.put("status", "stopped");
            } else {
                log.warn("Generating rows failed: {}", e.getMessage());
                done.put("status", "failed");
                done.put("error", e.getMessage() == null ? e.toString() : e.getMessage().strip());
            }
        } finally {
            job.finished = true;
        }
        done.putIfAbsent("millis", System.currentTimeMillis() - started);
        done.put("inserted", inserted[0]);
        Range range = job.range;
        if (range != null) {
            Map<String, Object> shown = new LinkedHashMap<>();
            shown.put("column", range.column());
            shown.put("from", range.after() == Long.MIN_VALUE ? null : String.valueOf(range.after()));
            shown.put("upTo", String.valueOf(range.upTo()));
            done.put("range", shown);
        }
        done.put("sizeMb", sizeOf(job.target));
        events.accept("generate.finished", done);
    }

    /** The single whole-number key that grows with every inserted row, which is what makes removing them possible. */
    private static Column numberedKey(TableModel model, Map<String, Rule> rules) {
        List<Column> key = model.columns().stream().filter(Column::primaryKey).toList();
        if (key.size() != 1 || key.get(0).category() != Category.INTEGER) {
            return null;
        }
        Column column = key.get(0);
        Rule rule = rules.get(column.name());
        boolean counted = rule.kind().equals(Rule.DATABASE) && column.auto();
        boolean sequence = rule.kind().equals(Rule.SEQUENCE) && rule.option("start", "").isEmpty();
        return counted || sequence ? column : null;
    }

    private static Long maximum(Connection connection, Dialect dialect, TableModel model, Column column) throws SQLException {
        try (Statement statement = connection.createStatement(); ResultSet rs = statement.executeQuery(
                "SELECT MAX(" + dialect.quoteIdentifier(column.name()) + ") FROM " + model.qualifiedName())) {
            rs.next();
            long value = rs.getLong(1);
            return rs.wasNull() ? null : value;
        }
    }

    /** Refreshes the table's statistics so that query plans see its new size. Best effort: it may need more rights. */
    private static boolean analyze(Connection connection, Dialect dialect, TableModel model) {
        try (Statement statement = connection.createStatement()) {
            statement.execute(dialect.analyzeStatement(model.qualifiedName()));
            return true;
        } catch (SQLException e) {
            log.warn("Could not refresh the statistics: {}", e.getMessage());
            return false;
        }
    }

    private static Double sizeOf(Target target) {
        try {
            double size = SchemaService.get().read(target.connectionId(), r -> r.getTableSize(target.container(), target.table()));
            return size >= 0 ? size : null;
        } catch (SQLException | RuntimeException e) {
            log.debug("No table size: {}", e.getMessage());
            return null;
        }
    }

    public void cancel(String jobId) {
        Job job = jobs.get(jobId);
        if (job != null) {
            job.stop();
        }
    }

    /**
     * The page that asked for the runs is gone. Does not wait for a database: the runs are marked as stopped at once, and the
     * returned future completes when their running statements are cancelled.
     */
    public CompletableFuture<Void> cancelAll() {
        List<Job> gone = new ArrayList<>(jobs.values());
        gone.forEach(job -> job.stopped = true);
        jobs.values().removeIf(j -> j.finished);
        return CompletableFuture.runAsync(() -> gone.forEach(Job::stop), Async::run);
    }

    /** Deletes the rows a finished run added. */
    public long removeRows(String jobId) throws SQLException {
        Job job = jobs.get(jobId);
        if (job == null || !job.finished || job.range == null) {
            throw new IllegalStateException("These rows can no longer be told apart from the others.");
        }
        Range range = job.range;
        return onSession(job.target.connectionId(), (connection, reader) -> {
            String column = reader.getDialect().quoteIdentifier(range.column());
            try (PreparedStatement statement = connection.prepareStatement(
                    "DELETE FROM " + job.qualifiedName + " WHERE " + column + " > ? AND " + column + " <= ?")) {
                statement.setLong(1, range.after());
                statement.setLong(2, range.upTo());
                long deleted = statement.executeUpdate();
                if (!connection.getAutoCommit()) {
                    connection.commit();
                }
                job.range = null;
                return deleted;
            }
        });
    }

    /** Forgets a finished run when its dialog closes. */
    public void forget(String jobId) {
        jobs.computeIfPresent(jobId, (id, job) -> job.finished ? null : job);
    }
}
