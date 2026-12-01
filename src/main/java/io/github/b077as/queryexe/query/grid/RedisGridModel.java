package io.github.b077as.queryexe.query.grid;

import java.nio.charset.StandardCharsets;
import java.sql.Types;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Objects;
import java.util.Set;

import io.github.b077as.queryexe.connection.ConnectionProfile;
import io.github.b077as.queryexe.redis.RedisChanges;
import io.github.b077as.queryexe.redis.RedisClient;
import io.github.b077as.queryexe.redis.RedisCommands;
import io.github.b077as.queryexe.redis.RedisResult;
import io.github.b077as.queryexe.redis.RedisTarget;

/**
 * The reply of a Redis command as a grid. When it shows the contents of one key ({@link RedisTarget}), cells can be
 * edited and entries added and deleted; {@link #apply(RedisClient)} writes them. Anything else is read-only.
 */
public class RedisGridModel extends GridModel {

    /** Null when the result cannot be edited. */
    private final RedisTarget target;
    /** The whole reply in redis-cli form, which is the text view. */
    private String printed;
    private long ttl;

    /**
     * @param ttl seconds the target key has left, -1 when it does not expire
     */
    public RedisGridModel(String id, RedisResult result, String printed, long millis, ConnectionProfile profile,
                          RedisTarget target, long ttl) {
        super(id, millis, profile);
        this.target = target;
        this.ttl = ttl;
        for (int i = 0; i < result.getColumns().size(); i++) {
            RedisResult.Column column = result.getColumns().get(i);
            columnNames.add(column.name());
            columnSqlTypes.add(column.sqlType());
            columnTypeNames.add(column.type());
            // the position of a list element is not something to type over
            boolean cellEditable = target != null && !(target.kind() == RedisTarget.Kind.LIST && i == 0);
            columns.add(new Column(column.name(), column.name(), column.type(), column.sqlType(), false, cellEditable,
                    column.sqlType() != Types.VARCHAR));
        }
        this.editable = target != null;
        load(result, printed);
    }

    private void load(RedisResult result, String reply) {
        this.printed = reply;
        this.tableName = result.getLabel();
        this.truncated = result.isTruncated();
        rows = new ArrayList<>();
        for (Object[] cells : result.getRows()) {
            String[] text = new String[cells.length];
            for (int i = 0; i < cells.length; i++) {
                if (cells[i] instanceof byte[] bytes) {
                    String decoded = RedisCommands.text(bytes);
                    text[i] = decoded != null ? decoded : String.format("[Data: %d bytes]", bytes.length);
                    if (decoded != null) {
                        cells[i] = decoded;
                    }
                } else if (cells[i] instanceof List<?>) {
                    text[i] = RedisCommands.print(cells[i]).strip();
                } else if (cells[i] != null) {
                    text[i] = cells[i].toString();
                }
            }
            rows.add(new Row(nextRowId++, cells, text));
        }
        loadedRows = new ArrayList<>(rows);
        loadedValues.clear();
    }

    public RedisTarget target() {
        return target;
    }

    @Override
    public synchronized Snapshot snapshot() {
        Snapshot snapshot = super.snapshot();
        snapshot.setSource("redis");
        if (target != null) {
            snapshot.setRedisKey(new RedisKey(RedisCommands.quote(target.key()), target.database(), ttl,
                    target.kind() == RedisTarget.Kind.STRING));
        }
        return snapshot;
    }

    @Override
    public synchronized String textTable(List<Integer> rowIds, io.github.b077as.queryexe.query.TextTable.Style style) {
        return printed;
    }

    @Override
    public synchronized String rowInsertScript(int rowId) {
        throw new IllegalStateException("Redis values have no INSERT statement.");
    }

    // ------------------------------------------------------------------------------------ editing

    @Override
    RowDto dto(Row row) {
        RowDto dto = super.dto(row);
        LoadedValues saved = loadedValues.get(row);
        if (saved != null) {
            dto.setM(java.util.stream.IntStream.range(0, row.text.length)
                    .filter(i -> !Objects.equals(row.text[i], saved.text[i])).toArray());
        }
        return dto;
    }

    @Override
    public synchronized Patch edit(int rowId, int column, String newValue) {
        requireEditable();
        Row row = find(rowId);
        if (row == null || column < 0 || column >= columns.size()) {
            throw new IllegalArgumentException("No such cell");
        }
        if (!columns.get(column).isEditable()) {
            throw new IllegalStateException("This cell cannot be edited.");
        }
        if (newValue == null) {
            throw new IllegalArgumentException("Redis has no NULL. Delete the entry instead.");
        }
        if (row.original[column] instanceof byte[]) {
            throw new IllegalStateException("Binary values cannot be edited here.");
        }
        if (!row.newRow && target.kind() == RedisTarget.Kind.STREAM) {
            throw new IllegalStateException("Stream entries cannot be changed. Add a new entry, or delete this one.");
        }
        if (Objects.equals(row.text[column], newValue)) {
            return patchOf(List.of(row), List.of());
        }
        if (target.kind() == RedisTarget.Kind.ZSET && column == 1) {
            RedisChanges.score(newValue.getBytes(StandardCharsets.UTF_8));
        }
        if (!row.newRow) {
            loadedValues.computeIfAbsent(row, LoadedValues::new);
        }
        row.text[column] = newValue;
        row.original[column] = newValue;
        LoadedValues saved = loadedValues.get(row);
        if (saved != null && Arrays.equals(saved.text, row.text)) {
            loadedValues.remove(row); // typed back to what it was
        }
        return patchOf(List.of(row), List.of());
    }

    @Override
    public synchronized Patch addRow() {
        requireEntries();
        String[] text = new String[columns.size()];
        Arrays.fill(text, "");
        if (target.kind() == RedisTarget.Kind.LIST) {
            text[0] = null; // appended at the end: it has no position yet
        }
        return add(new Row(nextRowId++, text.clone(), text));
    }

    @Override
    public synchronized Patch duplicateRow(int rowId) {
        requireEntries();
        Row source = find(rowId);
        if (source == null) {
            throw new IllegalArgumentException("No such row");
        }
        Row row = new Row(nextRowId++, source.original.clone(), source.text.clone());
        // what identifies the entry (field, member, position, id) has to be new
        row.text[0] = target.kind() == RedisTarget.Kind.LIST ? null : "";
        row.original[0] = row.text[0];
        return add(row);
    }

    private Patch add(Row row) {
        row.newRow = true;
        rows.add(row);
        Patch patch = patchOf(List.of(row), List.of());
        patch.setFocusRow(row.id);
        return patch;
    }

    @Override
    public synchronized Patch deleteRows(List<Integer> rowIds) {
        requireEntries();
        List<Integer> removed = new ArrayList<>();
        for (int rowId : rowIds) {
            Row row = find(rowId);
            if (row != null) {
                LoadedValues saved = loadedValues.remove(row);
                if (saved != null) {
                    // delete what the server has, not what was typed over it
                    System.arraycopy(saved.original, 0, row.original, 0, saved.original.length);
                    System.arraycopy(saved.text, 0, row.text, 0, saved.text.length);
                }
                rows.remove(row);
                removed.add(rowId);
            }
        }
        return patchOf(List.of(), removed);
    }

    @Override
    public synchronized Pending pending() {
        int inserts = (int) rows.stream().filter(row -> row.newRow).count();
        return new Pending(loadedValues.size(), inserts, loadedRows.size() - (rows.size() - inserts));
    }

    @Override
    public synchronized boolean hasPendingChanges() {
        Pending pending = pending();
        return pending.getUpdates() + pending.getInserts() + pending.getDeletes() > 0;
    }

    private void requireEditable() {
        if (target == null) {
            throw new IllegalStateException("This result cannot be edited.");
        }
    }

    private void requireEntries() {
        requireEditable();
        if (target.kind() == RedisTarget.Kind.STRING) {
            throw new IllegalStateException("A string holds one value. Edit it, or delete the key.");
        }
    }

    // ------------------------------------------------------------------------------------ applying

    /** The pending edits as changes to the key. */
    synchronized List<RedisChanges.Change> changes() {
        List<RedisChanges.Change> out = new ArrayList<>();
        Set<Row> kept = Collections.newSetFromMap(new IdentityHashMap<>());
        kept.addAll(rows);
        for (Row row : loadedRows) {
            if (!kept.contains(row)) {
                out.add(new RedisChanges.Change(bytes(row.original), null));
            }
        }
        for (Row row : rows) {
            LoadedValues saved = loadedValues.get(row);
            if (row.newRow) {
                out.add(new RedisChanges.Change(null, bytes(row.original)));
            } else if (saved != null) {
                out.add(new RedisChanges.Change(bytes(saved.original), bytes(row.original)));
            }
        }
        return out;
    }

    private static List<byte[]> bytes(Object[] cells) {
        List<byte[]> out = new ArrayList<>(cells.length);
        for (Object cell : cells) {
            out.add(cell == null ? null : cell instanceof byte[] raw ? raw : cell.toString().getBytes(StandardCharsets.UTF_8));
        }
        return out;
    }

    /**
     * Writes the pending edits in one MULTI/EXEC and reads the value again. Blocking.
     *
     * @param client a connection of its own: it is left on the key's database
     */
    public Snapshot apply(RedisClient client, int maxRows) {
        List<RedisChanges.Change> changes = changes();
        if (changes.isEmpty()) {
            return snapshot();
        }
        List<String> fields;
        boolean wasEmpty;
        synchronized (this) {
            fields = columnNames.stream().skip(1).toList();
            wasEmpty = loadedRows.isEmpty();
        }
        RedisChanges.apply(client, target, changes, fields, wasEmpty);

        Object reply = client.command(target.command());
        long left = (Long) client.command(List.of("TTL".getBytes(StandardCharsets.UTF_8), target.key()));
        RedisResult result = RedisResult.of(target.command(), reply, maxRows);
        synchronized (this) {
            ttl = Math.max(-1, left);
            // a stream read again may have more or fewer fields than before; the columns stay, so keep the old ones
            if (target.kind() == RedisTarget.Kind.STREAM) {
                result = result.withColumns(List.copyOf(columnNames));
            }
            load(result, "> " + String.join(" ", target.command().stream().map(RedisCommands::quote).toList()) + "\n"
                    + RedisCommands.print(reply));
            return snapshot();
        }
    }
}
