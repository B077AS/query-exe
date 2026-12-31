package io.github.b077as.queryexe.agent;

import io.github.b077as.jolt.mcp.McpBridge;
import io.github.b077as.jolt.mcp.McpCall;
import io.github.b077as.jolt.mcp.McpEndpoint;
import io.github.b077as.jolt.mcp.McpOptions;
import io.github.b077as.queryexe.connection.ConnectionProfile;
import io.github.b077as.queryexe.connection.DatabaseConnection;
import io.modelcontextprotocol.client.McpClient;
import io.modelcontextprotocol.client.McpSyncClient;
import io.modelcontextprotocol.client.transport.ServerParameters;
import io.modelcontextprotocol.client.transport.StdioClientTransport;
import io.modelcontextprotocol.json.jackson3.JacksonMcpJsonMapper;
import io.modelcontextprotocol.spec.McpSchema;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.json.JsonMapper;

import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.Statement;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The path an agent takes: the official SDK's client starts the bridge and calls QueryExe's tools on a real database. */
class AgentToolsTest {

    @TempDir
    Path folder;

    private McpSyncClient agent;

    private record Answer(boolean failed, String text) {
    }

    private Answer call(String tool, Map<String, Object> arguments) {
        var result = agent.callTool(McpSchema.CallToolRequest.builder(tool).arguments(arguments).build());
        return new Answer(Boolean.TRUE.equals(result.isError()), ((McpSchema.TextContent) result.content().get(0)).text());
    }

    @Test
    void anAgentReadsOnlyWhatIsShared() throws Exception {
        String url = "jdbc:sqlite:" + folder.resolve("shop.db");
        try (Connection owner = DriverManager.getConnection(url); Statement statement = owner.createStatement()) {
            statement.execute("create table orders (id integer primary key, total real)");
            statement.execute("insert into orders values (1, 9.5), (2, 20)");
        }
        ConnectionProfile shop = ConnectionProfile.custom(UUID.randomUUID().toString(), "Shop", "SQLite", url, null, "", null);
        List<String> shown = new CopyOnWriteArrayList<>();
        try (McpEndpoint mcp = McpEndpoint.create(McpOptions.of("QueryExe", "1", folder.resolve("m.sock"))
                .withInstructions(AgentTools.INSTRUCTIONS))) {
            AgentTools.register(mcp, () -> List.of(shop), new AgentDatabase(profile -> {
            }), new AgentTools.Progress() {
                @Override
                public <T> T during(McpCall call, String tool, String connection, Callable<T> work) throws Exception {
                    shown.add(tool + " " + connection);
                    return work.call();
                }
            });
            mcp.start();

            agent = McpClient.sync(new StdioClientTransport(ServerParameters
                            .builder(Path.of(System.getProperty("java.home"), "bin", "java").toString())
                            .args("-cp", System.getProperty("java.class.path"), McpBridge.class.getName(),
                                    mcp.options().socket().toString())
                            .build(), new JacksonMcpJsonMapper(JsonMapper.builder().build())))
                    .jsonSchemaValidator((schema, content) ->
                            io.modelcontextprotocol.json.schema.JsonSchemaValidator.ValidationResponse.asValid(null))
                    .requestTimeout(Duration.ofSeconds(30))
                    .build();
            try {
                agent.initialize();
                assertEquals(List.of("describe_table", "explain", "list_connections", "list_schemas", "list_tables", "run_query"),
                        agent.listTools().tools().stream().map(McpSchema.Tool::name).sorted().toList());

                Answer connections = call("list_connections", Map.of());
                assertEquals("[{\"connection\":\"Shop\",\"engine\":\"SQLite\",\"runsSql\":true}]", connections.text());

                Answer rows = call("run_query", Map.of("connection", "shop", "sql", "select id, total from orders order by id"));
                assertEquals("{\"columns\":[\"id\",\"total\"],\"rows\":[[1,9.5],[2,20]]}", rows.text());

                assertEquals(List.of("run_query shop"), shown, "what the status bar is told");

                Answer write = call("run_query", Map.of("connection", "Shop", "sql", "delete from orders"));
                assertTrue(write.failed());
                assertTrue(write.text().startsWith("Only statements that read"), write.text());

                Answer other = call("run_query", Map.of("connection", "Production", "sql", "select 1"));
                assertTrue(other.failed() && other.text().startsWith("No shared connection"), other.text());
            } finally {
                agent.closeGracefully();
                DatabaseConnection.getInstance().close(shop.getId());
            }
        }
    }
}
