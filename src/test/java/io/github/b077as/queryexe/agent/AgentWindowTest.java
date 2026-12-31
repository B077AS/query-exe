package io.github.b077as.queryexe.agent;

import com.google.gson.Gson;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import io.github.b077as.jolt.mcp.McpBridge;
import io.github.b077as.jolt.mcp.McpCall;
import io.github.b077as.jolt.mcp.McpEndpoint;
import io.github.b077as.jolt.mcp.McpOptions;
import io.github.b077as.queryexe.connection.ConnectionProfile;
import io.github.b077as.queryexe.connection.DatabaseConnection;
import io.github.b077as.queryexe.query.Workspace;
import io.github.b077as.queryexe.query.grid.GridModel;
import io.modelcontextprotocol.client.McpClient;
import io.modelcontextprotocol.client.McpSyncClient;
import io.modelcontextprotocol.client.transport.ServerParameters;
import io.modelcontextprotocol.client.transport.StdioClientTransport;
import io.modelcontextprotocol.json.jackson3.JacksonMcpJsonMapper;
import io.modelcontextprotocol.spec.McpSchema;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.json.JsonMapper;

import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Callable;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** An agent working in the window, end to end against a real database, with a stand-in for the page. */
class AgentWindowTest {

    private record Answer(boolean failed, String text) {
    }

    @TempDir
    Path folder;

    private final Gson gson = new Gson();
    private final AgentSettings settings = new AgentSettings();
    private final AgentPage page = new AgentPage();
    private final Workspace workspace = new Workspace((name, data) -> {
    });
    private final Map<String, JsonObject> tabs = new LinkedHashMap<>();
    private final List<String> done = new ArrayList<>();
    private JsonObject question;
    /** What the person at the window does when asked. */
    private Callable<String> user = () -> "reject";
    private String url;
    private ConnectionProfile shop;
    private McpEndpoint mcp;
    private McpSyncClient agent;

    @BeforeEach
    void start() throws Exception {
        url = "jdbc:sqlite:" + folder.resolve("shop.db");
        try (Connection owner = DriverManager.getConnection(url); Statement statement = owner.createStatement()) {
            statement.execute("create table orders (id integer primary key, customer text, total real)");
            statement.execute("insert into orders values (1, 'Ada', 9.5), (2, 'Linus', 20)");
        }
        shop = ConnectionProfile.custom(UUID.randomUUID().toString(), "Shop", "SQLite", url, null, "", null);
        settings.setEnabled(true);
        settings.setAccess(shop.getId(), AgentSettings.Access.READ);
        tab("t1", shop.getId(), "select id, total from orders order by id;");
        tab("secret", "another-connection", "select password from users");

        AgentDatabase database = new AgentDatabase(profile -> {
        });
        AgentTools.Progress progress = new AgentTools.Progress() {
            @Override
            public <T> T during(McpCall call, String tool, String connection, Callable<T> work) throws Exception {
                return work.call();
            }
        };
        page.sendEventsTo((name, data) -> {
            if (name.equals("agents.request")) {
                page.take().forEach(this::answer);
            }
        });
        mcp = McpEndpoint.create(McpOptions.of("QueryExe", "1", folder.resolve("m.sock")));
        AgentTools.register(mcp, () -> List.of(shop), database, progress);
        new AgentTabs(() -> List.of(shop), settings, database, page, new AgentTabs.Grids() {
            @Override
            public GridModel.Snapshot show(String tabId, String connectionId, Statement statement, long millis) throws SQLException {
                return workspace.showResult(tabId, connectionId, statement, millis);
            }

            @Override
            public GridModel grid(String gridId) {
                return workspace.grid(gridId);
            }
        }, progress).register(mcp);
        new AgentChanges(() -> List.of(shop), settings, database, page, () -> done.add("attention"), progress).register(mcp);
        mcp.start();

        agent = McpClient.sync(new StdioClientTransport(ServerParameters
                        .builder(Path.of(System.getProperty("java.home"), "bin", "java").toString())
                        .args("-cp", System.getProperty("java.class.path"), McpBridge.class.getName(), mcp.options().socket().toString())
                        .build(), new JacksonMcpJsonMapper(JsonMapper.builder().build())))
                .jsonSchemaValidator((schema, content) ->
                        io.modelcontextprotocol.json.schema.JsonSchemaValidator.ValidationResponse.asValid(null))
                .requestTimeout(Duration.ofSeconds(30))
                .build();
        agent.initialize();
    }

    @AfterEach
    void stop() {
        agent.closeGracefully();
        mcp.close();
        workspace.closeAllTabs().join();
        DatabaseConnection.getInstance().close(shop.getId());
        settings.setAccess(shop.getId(), AgentSettings.Access.OFF);
        settings.setEnabled(false);
    }

    private void tab(String id, String connectionId, String sql) {
        JsonObject tab = new JsonObject();
        tab.addProperty("connectionId", connectionId);
        tab.addProperty("title", id);
        tab.addProperty("text", sql);
        tab.addProperty("running", false);
        tab.addProperty("busy", false);
        tabs.put(id, tab);
    }

    /** What the page does with a request. */
    private void answer(Map<String, Object> request) {
        long id = (long) request.get("id");
        String action = (String) request.get("action");
        JsonObject args = gson.toJsonTree(request.get("args")).getAsJsonObject();
        done.add(action);
        JsonObject reply = new JsonObject();
        try {
            switch (action) {
                case "tabs" -> {
                    JsonArray all = new JsonArray();
                    tabs.forEach((key, tab) -> {
                        JsonObject copy = tab.deepCopy();
                        copy.addProperty("id", key);
                        all.add(copy);
                    });
                    reply.add("tabs", all);
                }
                case "tab" -> {
                    JsonObject tab = tabs.get(args.get("tab").getAsString());
                    if (tab != null) {
                        reply = tab.deepCopy();
                    }
                }
                case "result" -> {
                    JsonObject tab = tabs.get(args.get("tab").getAsString());
                    String gridId = args.getAsJsonObject("grid").get("id").getAsString();
                    tab.addProperty("gridId", gridId);
                    JsonArray ids = new JsonArray();
                    ids.add(gridId);
                    tab.add("gridIds", ids);
                }
                case "confirm" -> {
                    question = args;
                    reply.addProperty("answer", user.call());
                }
                case "open" -> reply.addProperty("tab", "t9");
                case "edit" -> tabs.get(args.get("tab").getAsString()).addProperty("text", args.get("sql").getAsString());
                default -> {
                }
            }
            page.reply(id, reply, null);
        } catch (Exception e) {
            page.reply(id, null, e.getMessage());
        }
    }

    private Answer call(String tool, Map<String, Object> arguments) {
        McpSchema.CallToolResult result = agent.callTool(McpSchema.CallToolRequest.builder(tool).arguments(arguments).build());
        String text = ((McpSchema.TextContent) result.content().get(0)).text();
        return new Answer(Boolean.TRUE.equals(result.isError()), text);
    }

    private String totals() throws SQLException {
        try (Connection owner = DriverManager.getConnection(url); Statement statement = owner.createStatement();
             ResultSet rs = statement.executeQuery("select group_concat(total) from (select total from orders order by id)")) {
            rs.next();
            return rs.getString(1);
        }
    }

    @Test
    void worksOnlyInTabsOfSharedConnections() {
        Answer list = call("list_tabs", Map.of());
        assertTrue(list.text().contains("\"t1\"") && !list.text().contains("secret"), list.text());
        for (String tool : List.of("read_tab", "run_tab", "read_result", "show_tab")) {
            Answer other = call(tool, Map.of("tab", "secret"));
            assertTrue(other.failed() && other.text().startsWith("There is no tab"), tool + ": " + other.text());
        }
        assertTrue(call("read_tab", Map.of("tab", "t1")).text().contains("select id, total from orders"));
        assertFalse(call("edit_tab", Map.of("tab", "t1", "sql", "delete from orders")).failed());
        Answer run = call("run_tab", Map.of("tab", "t1"));
        assertTrue(run.failed() && run.text().startsWith("Only statements that read"), "a tab is run read-only: " + run.text());
        assertTrue(call("open_in_editor", Map.of("connection", "Shop", "sql", "select 1")).text().contains("t9"));
    }

    @Test
    void changedValuesWaitForTheUser() throws Exception {
        Answer run = call("run_tab", Map.of("tab", "t1"));
        assertEquals("{\"columns\":[\"id\",\"total\"],\"rows\":[{\"row\":1,\"values\":[\"1\",\"9.5\"]},"
                + "{\"row\":2,\"values\":[\"2\",\"20.0\"]}],\"editable\":true}", run.text());
        assertEquals(run.text(), call("read_result", Map.of("tab", "t1")).text());

        Map<String, Object> change = Map.of("tab", "t1", "changes", List.of(Map.of("row", 1, "column", "total", "value", "99")));
        Answer refused = call("edit_result", change);
        assertTrue(refused.failed() && refused.text().contains("Ask before changes"), refused.text());

        settings.setAccess(shop.getId(), AgentSettings.Access.ASK);
        Answer wrong = call("edit_result", Map.of("tab", "t1", "changes", List.of(
                Map.of("row", 1, "column", "total", "value", "99"), Map.of("row", 2, "column", "total", "value", "lots"))));
        assertTrue(wrong.failed(), wrong.text());
        GridModel grid = workspace.grid(tabs.get("t1").get("gridId").getAsString());
        assertFalse(grid.hasPendingChanges(), "all or nothing");

        assertFalse(call("edit_result", change).failed());
        assertEquals("9.5,20.0", totals(), "nothing is saved until the user applies");
        assertTrue(grid.pendingPreview().contains("99") && grid.pendingPreview().startsWith("UPDATE"), grid.pendingPreview());
        for (String tool : List.of("run_tab", "edit_result")) {
            Answer over = call(tool, tool.equals("run_tab") ? Map.of("tab", "t1") : change);
            assertTrue(over.failed() && over.text().contains("not applied"), tool + ": " + over.text());
        }

        // the user presses Apply: on the tab's own connection, which may write
        workspace.applyGrid(grid.getId());
        assertEquals("99.0,20.0", totals());
    }

    @Test
    void aStatementRunsOnlyWhenTheUserAllowsIt() throws Exception {
        Map<String, Object> delete = Map.of("connection", "Shop", "sql", "delete from orders where total < 10");
        Answer readOnly = call("run_statement", delete);
        assertTrue(readOnly.failed() && readOnly.text().contains("Ask before changes"), readOnly.text());
        assertFalse(done.contains("confirm"), "the user is not even asked");

        settings.setAccess(shop.getId(), AgentSettings.Access.ASK);
        Answer rejected = call("run_statement", delete);
        assertTrue(rejected.failed() && rejected.text().contains("rejected"), rejected.text());
        assertEquals("Deletes 1 row from orders", question.get("summary").getAsString());
        assertEquals("delete from orders where total < 10", question.get("sql").getAsString());
        assertTrue(done.contains("attention"));
        assertEquals("9.5,20.0", totals());

        user = () -> "tab";
        assertFalse(call("run_statement", delete).failed());
        assertEquals("9.5,20.0", totals());

        // the data changes while the question is open: what would run is no longer what the user was told
        user = () -> {
            try (Connection owner = DriverManager.getConnection(url); Statement statement = owner.createStatement()) {
                statement.execute("insert into orders values (3, 'Grace', 1)");
            }
            return "run";
        };
        Answer stale = call("run_statement", delete);
        assertTrue(stale.failed() && stale.text().contains("2 rows instead of the 1"), stale.text());
        assertEquals("9.5,20.0,1.0", totals());

        // the user takes the permission away while the question is open
        user = () -> {
            settings.setAccess(shop.getId(), AgentSettings.Access.READ);
            return "run";
        };
        assertTrue(call("run_statement", delete).failed());
        assertEquals("9.5,20.0,1.0", totals());

        settings.setAccess(shop.getId(), AgentSettings.Access.ASK);
        user = () -> "run";
        Answer ran = call("run_statement", delete);
        assertEquals("The user allowed it and it ran. Rows touched: 2.", ran.text());
        assertEquals("20.0", totals());

        // and a read is still a read
        assertTrue(call("run_query", Map.of("connection", "Shop", "sql", "delete from orders")).failed());
    }
}
