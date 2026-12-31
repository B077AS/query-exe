package io.github.b077as.queryexe.agent;

import com.google.gson.JsonObject;
import io.github.b077as.jolt.mcp.Describe;
import io.github.b077as.jolt.mcp.McpCall;
import io.github.b077as.jolt.mcp.McpEndpoint;
import io.github.b077as.jolt.mcp.McpToolException;
import io.github.b077as.queryexe.connection.ConnectionProfile;
import org.jspecify.annotations.Nullable;

import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Supplier;

/**
 * The one way an agent changes data or structure: it hands over a statement, QueryExe shows it to the person at the window, and
 * it runs only if they press the button. Only on connections set to {@link AgentSettings.Access#ASK}.
 */
final class AgentChanges {

    /** How long the question stays on screen. */
    private static final Duration DECIDE = Duration.ofMinutes(5);

    record ChangeRequest(@Describe("Name of the connection, as list_connections gives it") String connection,
                         @Describe("One statement that changes data or structure, without semicolons") String sql,
                         @Describe("Schema or database; the connection's own when left out") @Nullable String schema) {
    }

    private final Supplier<List<ConnectionProfile>> shared;
    private final AgentSettings settings;
    private final AgentDatabase database;
    private final AgentPage page;
    private final Runnable attention;
    private final AgentTools.Progress progress;
    /** One question at a time: a second one must not appear under the pointer that answers the first. */
    private final AtomicBoolean asking = new AtomicBoolean();

    AgentChanges(Supplier<List<ConnectionProfile>> shared, AgentSettings settings, AgentDatabase database, AgentPage page,
                 Runnable attention, AgentTools.Progress progress) {
        this.shared = shared;
        this.settings = settings;
        this.database = database;
        this.page = page;
        this.attention = attention;
        this.progress = progress;
    }

    void register(McpEndpoint mcp) {
        mcp.tool("run_statement", ChangeRequest.class, (call, p) -> {
                    ConnectionProfile profile = AgentTools.find(shared, p.connection());
                    AgentTools.note("connection", profile.getConnectionName());
                    allowed(profile);
                    String sql = ChangeSql.check(profile.getDbType(), p.sql());
                    AgentTools.note("sql", sql);
                    return progress.during(call, "run_statement", profile.getConnectionName(),
                            () -> askAndRun(call, profile, sql, p.schema()));
                })
                .title("Run a statement the user allows")
                .description("Changes data or structure. QueryExe shows the statement to the user and runs it only if they "
                        + "allow it, which can take minutes. Only on connections the user set to Ask before changes.")
                .timeout(Duration.ofMinutes(20));
    }

    static String notAllowed(ConnectionProfile profile) {
        return "The user has not allowed changes on '" + profile.getConnectionName() + "'. They can choose Ask before changes "
                + "for it in QueryExe under Settings, AI agents (MCP). Or hand them the SQL with open_in_editor.";
    }

    private void allowed(ConnectionProfile profile) {
        if (!settings.enabled() || settings.access(profile.getId()) != AgentSettings.Access.ASK) {
            throw new McpToolException(notAllowed(profile));
        }
    }

    private Object askAndRun(McpCall call, ConnectionProfile profile, String sql, String schema) throws Exception {
        if (!asking.compareAndSet(false, true)) {
            throw new McpToolException("The user is being asked about another statement. Wait for that one.");
        }
        try {
            ChangeSql.Change change = ChangeSql.of(profile.getDbType(), sql);
            Long rows = null;
            if (change.countable()) {
                rows = database.count(call, profile, schema, change.table(), change.where());
            } else {
                database.reach(call, profile); // a connection that cannot be opened is said before the user is asked
            }
            Map<String, Object> question = new LinkedHashMap<>();
            question.put("client", call.client().name());
            question.put("connection", profile.getConnectionName());
            question.put("connectionId", profile.getId());
            question.put("schema", schema);
            question.put("sql", sql);
            question.put("summary", change.summary(rows));
            question.put("drastic", change.drastic());
            attention.run();
            JsonObject reply = page.ask(call, "confirm", question, DECIDE, "The user did not answer in time. Nothing ran.");
            String answer = reply.get("answer") == null ? "" : reply.get("answer").getAsString();
            if (answer.equals("tab")) {
                return "The user opened it in a tab to look at it first. It has not run.";
            }
            if (!answer.equals("run")) {
                throw new McpToolException("The user rejected the statement. Nothing ran.");
            }
            allowed(profile); // the user may have changed their mind in Settings while the question was open
            call.throwIfCancelled();
            long touched = database.change(call, profile, schema, sql, rows);
            if (touched >= 0) {
                AgentTools.note("changed", touched);
            }
            return "The user allowed it and it ran." + (touched >= 0 ? " Rows touched: " + touched + "." : "");
        } finally {
            asking.set(false);
        }
    }
}
