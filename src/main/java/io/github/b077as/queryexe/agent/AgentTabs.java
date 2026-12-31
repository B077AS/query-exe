package io.github.b077as.queryexe.agent;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import io.github.b077as.jolt.mcp.Describe;
import io.github.b077as.jolt.mcp.McpCall;
import io.github.b077as.jolt.mcp.McpEndpoint;
import io.github.b077as.jolt.mcp.McpToolException;
import io.github.b077as.queryexe.connection.ConnectionProfile;
import io.github.b077as.queryexe.query.Workspace;
import io.github.b077as.queryexe.query.grid.GridModel;
import io.github.b077as.queryexe.query.grid.RedisGridModel;
import org.jspecify.annotations.Nullable;

import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Supplier;

/**
 * The tools that work in the user's editor: the tabs of shared connections, their text and their results. What an agent changes
 * there stays the user's to keep or throw away: new text shows beside the old one, changed cells wait for Apply, and running a
 * tab is as read-only as any other query of an agent.
 */
final class AgentTabs {

    private static final Duration PAGE = Duration.ofSeconds(20);
    private static final String SILENT = "QueryExe's window did not answer.";
    private static final int MAX_CHANGES = 200;

    private static final String TAB = "The tab's id, as list_tabs gives it";
    private static final String CONNECTION = "Name of the connection, as list_connections gives it";

    /** The result grids of the tabs, which Java holds. */
    interface Grids {
        GridModel.Snapshot show(String tabId, String connectionId, Statement statement, long millis) throws SQLException;

        GridModel grid(String gridId);
    }

    record OfTab(@Describe(TAB) String tab) {
    }

    record TabText(@Describe(TAB) String tab, @Describe("The whole new text of the tab") String sql) {
    }

    record TabRows(@Describe(TAB) String tab,
                   @Describe("At most this many rows in the answer: 100 when left out, 1000 at most") @Nullable Integer maxRows) {
    }

    record CellChange(@Describe("The row, by the number read_result gives") int row,
                      @Describe("The column's name") String column,
                      @Describe("The new value; leave it out for NULL") @Nullable String value) {
    }

    record ResultChange(@Describe(TAB) String tab, @Describe("All the cells to change, at once") List<CellChange> changes) {
    }

    record Editor(@Describe(CONNECTION) String connection, @Describe("The SQL to put in a new editor tab") String sql,
                  @Describe("The tab's title") @Nullable String title) {
    }

    /** A tab as the page describes it, on a connection that is shared. */
    private record Tab(String id, ConnectionProfile profile, String title, String text, String gridId, List<String> gridIds,
                       boolean running, boolean busy) {
    }

    private final Supplier<List<ConnectionProfile>> shared;
    private final AgentSettings settings;
    private final AgentDatabase database;
    private final AgentPage page;
    private final Grids grids;
    private final AgentTools.Progress progress;

    AgentTabs(Supplier<List<ConnectionProfile>> shared, AgentSettings settings, AgentDatabase database, AgentPage page,
              Grids grids, AgentTools.Progress progress) {
        this.shared = shared;
        this.settings = settings;
        this.database = database;
        this.page = page;
        this.grids = grids;
        this.progress = progress;
    }

    void register(McpEndpoint mcp) {
        mcp.tool("list_tabs", this::list)
                .title("List tabs").description("The user's editor tabs on shared connections.").readOnly();

        mcp.tool("read_tab", OfTab.class, (call, p) -> {
                    Tab tab = tab(call, p.tab());
                    Map<String, Object> out = new LinkedHashMap<>();
                    out.put("tab", tab.id());
                    out.put("title", tab.title());
                    out.put("connection", tab.profile().getConnectionName());
                    out.put("sql", tab.text());
                    return out;
                })
                .title("Read a tab").description("The text of an editor tab.").readOnly();

        mcp.tool("show_tab", OfTab.class, (call, p) -> {
                    Tab tab = tab(call, p.tab());
                    return progress.during(call, "show_tab", tab.profile().getConnectionName(), () -> {
                        boolean shown = flag(ask(call, "show", Map.of("tab", tab.id())), "shown");
                        return shown ? "The tab is in front."
                                : "The user is typing or has a window open, so the tab was not brought to the front.";
                    });
                })
                .title("Show a tab").description("Brings a tab to the front.").additive();

        mcp.tool("edit_tab", TabText.class, (call, p) -> {
                    AgentTools.limited(p.sql());
                    Tab tab = tab(call, p.tab());
                    AgentTools.note("sql", p.sql());
                    return progress.during(call, "edit_tab", tab.profile().getConnectionName(), () -> {
                        ask(call, "edit", Map.of("tab", tab.id(), "sql", p.sql(), "client", call.client().name()));
                        return "The tab shows the new text next to the old one. The user keeps it or undoes it. It has not been run.";
                    });
                })
                .title("Edit a tab")
                .description("Replaces the text of a tab. The user sees what changed and keeps or undoes it. Nothing is run.");

        mcp.tool("run_tab", TabRows.class, (call, p) -> {
                    Tab tab = tab(call, p.tab());
                    AgentTools.note("sql", tab.text());
                    return progress.during(call, "run_tab", tab.profile().getConnectionName(), () -> run(call, tab, p.maxRows()));
                })
                .title("Run a tab")
                .description("Runs the one statement in a tab, read-only, and shows the result in the tab's grid for the user. "
                        + "The answer holds the rows, numbered for edit_result.")
                .additive();

        mcp.tool("read_result", TabRows.class, (call, p) -> {
                    Tab tab = tab(call, p.tab());
                    return progress.during(call, "read_result", tab.profile().getConnectionName(),
                            () -> answer(result(tab).snapshot(), p.maxRows()));
                })
                .title("Read a tab's result").description("The rows in the result grid of a tab, numbered for edit_result.")
                .readOnly();

        mcp.tool("edit_result", ResultChange.class, (call, p) -> {
                    Tab tab = tab(call, p.tab());
                    return progress.during(call, "edit_result", tab.profile().getConnectionName(), () -> edit(call, tab, p.changes()));
                })
                .title("Change values in a result")
                .description("Changes cells in a tab's result grid. Nothing is saved until the user presses Apply. Only on "
                        + "connections the user set to Ask before changes, and on results of one table with a primary key.");

        mcp.tool("open_in_editor", Editor.class, (call, p) -> {
                    ConnectionProfile profile = AgentTools.find(shared, p.connection());
                    AgentTools.limited(p.sql());
                    AgentTools.note("connection", profile.getConnectionName());
                    return progress.during(call, "open_in_editor", profile.getConnectionName(), () -> {
                        JsonObject opened = ask(call, "open", Map.of("connectionId", profile.getId(), "sql", p.sql(),
                                "title", p.title() == null ? "" : p.title(), "client", call.client().name()));
                        return "Opened in a new tab (" + text(opened, "tab") + "). It has not been run.";
                    });
                })
                .title("Open SQL in the editor")
                .description("Puts SQL in a new editor tab for the user to review and run.")
                .additive();
    }

    private Object list(McpCall call) throws Exception {
        JsonObject reply = ask(call, "tabs", Map.of());
        List<Map<String, Object>> out = new ArrayList<>();
        for (JsonElement element : reply.getAsJsonArray("tabs")) {
            JsonObject tab = element.getAsJsonObject();
            ConnectionProfile profile = sharedProfile(text(tab, "connectionId"));
            if (profile == null) {
                continue;
            }
            Map<String, Object> entry = new LinkedHashMap<>();
            entry.put("tab", text(tab, "id"));
            entry.put("title", text(tab, "title"));
            entry.put("connection", profile.getConnectionName());
            entry.put("front", flag(tab, "front"));
            entry.put("hasResult", flag(tab, "hasResult"));
            out.add(entry);
        }
        return out.isEmpty() ? "No tab is open on a shared connection." : out;
    }

    private Object run(McpCall call, Tab tab, Integer maxRows) throws Exception {
        if (tab.running()) {
            throw new McpToolException("The tab is running something already.");
        }
        if (tab.busy()) {
            throw new McpToolException("The user is working in that tab. Try again in a moment.");
        }
        refuseUnapplied(tab);
        GridModel.Snapshot snapshot;
        try {
            snapshot = database.show(call, tab.profile(), tab.text(), Workspace.MAX_ROWS,
                    (statement, millis) -> grids.show(tab.id(), tab.profile().getId(), statement, millis));
        } catch (IllegalStateException e) {
            throw new McpToolException(e.getMessage());
        }
        ask(call, "result", Map.of("tab", tab.id(), "sql", tab.text().strip(), "grid", snapshot, "client", call.client().name()));
        return answer(snapshot, maxRows);
    }

    private Object edit(McpCall call, Tab tab, List<CellChange> changes) throws Exception {
        if (settings.access(tab.profile().getId()) != AgentSettings.Access.ASK) {
            throw new McpToolException(AgentChanges.notAllowed(tab.profile()));
        }
        if (changes.isEmpty() || changes.size() > MAX_CHANGES) {
            throw new McpToolException("Send between 1 and " + MAX_CHANGES + " changes.");
        }
        if (tab.busy()) {
            throw new McpToolException("The user is working in that tab. Try again in a moment.");
        }
        GridModel grid = result(tab);
        refuseUnapplied(tab);
        GridModel.Snapshot before = grid.snapshot();
        if (grid instanceof RedisGridModel || !before.isEditable()) {
            throw new McpToolException("This result cannot be edited: it has to come from one table with a primary key.");
        }
        Map<Integer, GridModel.RowDto> rows = new LinkedHashMap<>();
        try {
            for (CellChange change : changes) {
                int column = column(before, change.column());
                for (GridModel.RowDto row : grid.edit(change.row(), column, change.value()).getRows()) {
                    rows.put(row.getId(), row);
                }
            }
            ask(call, "patch", Map.of("tab", tab.id(), "gridId", tab.gridId(), "rows", List.copyOf(rows.values()),
                    "pending", grid.pending(), "client", call.client().name()));
        } catch (IllegalArgumentException | IllegalStateException e) {
            grid.revert(); // all or nothing; there was nothing else to lose
            throw new McpToolException(e.getMessage());
        } catch (Exception e) {
            grid.revert();
            throw e;
        }
        return "The values are changed in the grid, not saved. The user presses Apply changes or Revert.";
    }

    private static int column(GridModel.Snapshot grid, String name) {
        for (int i = 0; i < grid.getColumns().size(); i++) {
            if (grid.getColumns().get(i).getLabel().equalsIgnoreCase(name)) {
                return i;
            }
        }
        throw new McpToolException("The result has no column '" + name + "'.");
    }

    private GridModel result(Tab tab) {
        if (tab.gridId() == null) {
            throw new McpToolException("The tab has no result. Run it first with run_tab.");
        }
        try {
            return grids.grid(tab.gridId());
        } catch (IllegalStateException e) {
            throw new McpToolException(e.getMessage());
        }
    }

    /** What the user changed and has not applied is theirs: nothing of an agent goes over it. */
    private void refuseUnapplied(Tab tab) {
        for (String gridId : tab.gridIds()) {
            boolean pending;
            try {
                pending = grids.grid(gridId).hasPendingChanges();
            } catch (IllegalStateException e) {
                continue; // gone already
            }
            if (pending) {
                throw new McpToolException("The tab's result has changes that are not applied. The user applies or reverts them first.");
            }
        }
    }

    private static Map<String, Object> answer(GridModel.Snapshot grid, Integer maxRows) {
        int limit = maxRows == null ? AgentDatabase.DEFAULT_ROWS : Math.clamp(maxRows, 1, AgentDatabase.MAX_ROWS);
        List<Map<String, Object>> rows = new ArrayList<>();
        int size = 0;
        for (GridModel.RowDto row : grid.getRows()) {
            if (rows.size() == limit || size > AgentDatabase.ANSWER_CHARS) {
                break;
            }
            List<String> values = new ArrayList<>();
            for (String value : row.getC()) {
                String cut = value != null && value.length() > AgentDatabase.CELL_CHARS
                        ? value.substring(0, AgentDatabase.CELL_CHARS) + "..." : value;
                size += cut == null ? 6 : cut.length() + 3;
                values.add(cut);
            }
            Map<String, Object> entry = new LinkedHashMap<>();
            entry.put("row", row.getId());
            entry.put("values", values);
            rows.add(entry);
        }
        AgentTools.note("rows", rows.size());
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("columns", grid.getColumns().stream().map(GridModel.Column::getLabel).toList());
        out.put("rows", rows);
        out.put("editable", grid.isEditable());
        if (rows.size() < grid.getRows().size() || grid.isTruncated()) {
            out.put("truncated", "only the first " + rows.size() + " rows");
        }
        return out;
    }

    private Tab tab(McpCall call, String id) throws Exception {
        JsonObject reply = ask(call, "tab", Map.of("tab", id));
        ConnectionProfile profile = sharedProfile(text(reply, "connectionId"));
        if (profile == null) {
            // a tab of a connection that is not shared looks exactly like one that does not exist
            throw new McpToolException("There is no tab '" + id + "' on a shared connection. Use list_tabs.");
        }
        AgentTools.note("connection", profile.getConnectionName());
        List<String> gridIds = new ArrayList<>();
        if (reply.get("gridIds") != null) {
            reply.getAsJsonArray("gridIds").forEach(e -> gridIds.add(e.getAsString()));
        }
        return new Tab(id, profile, text(reply, "title"), text(reply, "text"), text(reply, "gridId"), gridIds,
                flag(reply, "running"), flag(reply, "busy"));
    }

    private ConnectionProfile sharedProfile(String connectionId) {
        return shared.get().stream().filter(p -> p.getId().equals(connectionId)).findFirst().orElse(null);
    }

    private JsonObject ask(McpCall call, String action, Map<String, Object> args) throws InterruptedException {
        return page.ask(call, action, args, PAGE, SILENT);
    }

    private static String text(JsonObject object, String key) {
        JsonElement value = object.get(key);
        return value == null || value.isJsonNull() ? null : value.getAsString();
    }

    private static boolean flag(JsonObject object, String key) {
        JsonElement value = object.get(key);
        return value != null && !value.isJsonNull() && value.getAsBoolean();
    }
}
