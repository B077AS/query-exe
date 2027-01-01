package io.github.b077as.queryexe.agent;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import io.github.b077as.jolt.AppOptions;
import io.github.b077as.jolt.Rpc;
import io.github.b077as.jolt.mcp.McpActivity;
import io.github.b077as.jolt.mcp.McpBridge;
import io.github.b077as.jolt.mcp.McpCall;
import io.github.b077as.jolt.mcp.McpClient;
import io.github.b077as.jolt.mcp.McpEndpoint;
import io.github.b077as.jolt.mcp.McpOptions;
import io.github.b077as.jpack.Jpack;
import io.github.b077as.queryexe.app.Params;
import io.github.b077as.queryexe.connection.ConnectionProfile;
import io.github.b077as.queryexe.connection.ProfileStore;
import io.github.b077as.queryexe.query.Workspace;
import io.github.b077as.queryexe.query.grid.GridModel;
import lombok.extern.slf4j.Slf4j;

import java.io.File;
import java.io.UncheckedIOException;
import java.nio.file.Path;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.Callable;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.BiConsumer;
import java.util.stream.Collectors;

/**
 * AI agents (Claude Code and other MCP clients) using QueryExe: off until the user switches it on in Settings, then the tools of
 * {@link AgentTools}, {@link AgentTabs} and {@link AgentChanges} on the connections the user picked. Lives as long as the
 * application, across window replacements.
 */
@Slf4j
public final class Agents implements AutoCloseable {

    private static final String NAME = "QueryExe";
    private static final int ACTIVITY_KEPT = 200;
    private static final int SQL_KEPT = 4_000;

    private final AgentSettings settings = new AgentSettings();
    private final AgentClients tools = new AgentClients();
    private final McpEndpoint mcp;
    private final Deque<Map<String, Object>> activity = new ArrayDeque<>();
    private final Map<McpCall, Map<String, Object>> running = new ConcurrentHashMap<>();
    private final AgentPage page = new AgentPage();
    /** The tabs of the window that is open now. */
    private volatile Workspace workspace;
    private volatile Runnable attention = () -> {
    };
    private volatile BiConsumer<String, Object> events = (name, data) -> {
    };
    private volatile String problem;

    private Agents(McpOptions options) {
        this.mcp = McpEndpoint.create(options);
        AgentDatabase database = new AgentDatabase(profile -> events.accept("connections.changed", Map.of()));
        AgentTools.Progress progress = new AgentTools.Progress() {
            @Override
            public <T> T during(McpCall call, String tool, String connection, Callable<T> work) throws Exception {
                running.put(call, doing(call.client().name(), tool, connection));
                showProgress(null);
                try {
                    return work.call();
                } finally {
                    running.remove(call); // what it came to follows from record()
                }
            }
        };
        AgentTools.register(mcp, this::shared, database, progress);
        new AgentTabs(this::shared, settings, database, page, grids(), progress).register(mcp);
        new AgentChanges(this::shared, settings, database, page, () -> attention.run(), progress).register(mcp);
        mcp.onClientsChanged(clients -> events.accept("agents.changed", Map.of()));
        mcp.onActivity(this::record);
    }

    private AgentTabs.Grids grids() {
        return new AgentTabs.Grids() {
            @Override
            public GridModel.Snapshot show(String tabId, String connectionId, Statement statement, long millis) throws SQLException {
                return window().showResult(tabId, connectionId, statement, millis);
            }

            @Override
            public GridModel grid(String gridId) {
                return window().grid(gridId);
            }
        };
    }

    private Workspace window() {
        Workspace now = workspace;
        if (now == null) {
            throw new IllegalStateException("QueryExe's window is not ready yet.");
        }
        return now;
    }

    /** What starts a bridge to this QueryExe, for an agent started by QueryExe itself; empty while agent access is off. */
    public Optional<List<String>> mcpCommand() {
        List<String> command = settings.enabled() ? command() : List.of();
        return command.isEmpty() ? Optional.empty() : Optional.of(command);
    }

    /** Claude Code on this computer. */
    public Optional<Path> claude() {
        return tools.find(AgentClients.Client.CLAUDE).map(program -> Path.of(program.prefix().getFirst()));
    }

    public static Agents create(AppOptions app, String version) {
        return new Agents(McpOptions.of(app, NAME, version).withInstructions(AgentTools.INSTRUCTIONS));
    }

    /** Whether the user has switched agent access on. */
    public static boolean allowed() {
        return new AgentSettings().enabled();
    }

    /** For a run an agent asked for while access is off: leaves the note that stops it being asked again. */
    public static void refuse(AppOptions app) {
        McpEndpoint.create(McpOptions.of(app, NAME, "0")).setEnabled(false);
    }

    /** A deleted connection is no longer shared, whatever later gets its id. */
    public static void forget(String connectionId) {
        new AgentSettings().setAccess(connectionId, AgentSettings.Access.OFF);
    }

    /** Listens or not, as the user chose. */
    public void apply() {
        try {
            mcp.setEnabled(settings.enabled());
            problem = null;
            if (settings.enabled()) {
                command(); // from source: keeps the argument file an agent was given up to date
            }
        } catch (UncheckedIOException e) {
            problem = e.getMessage();
            log.warn("Agents cannot connect: {}", e.getMessage());
        }
    }

    /** Where the page's events go; the window may be replaced. */
    public void sendEventsTo(BiConsumer<String, Object> events) {
        this.events = events;
        page.sendEventsTo(events);
    }

    /** The query tabs agents work in: those of the window that is open now. */
    public void useWorkspace(Workspace workspace) {
        this.workspace = workspace;
    }

    /** Brings the window forward, for a question the user has to answer. */
    public void onAttention(Runnable attention) {
        this.attention = attention;
    }

    /** The page was reloaded or replaced: what it was asked is gone. */
    public void pageReplaced() {
        page.reset();
    }

    public void register(Rpc rpc) {
        rpc.on("agents.status", JsonObject.class, p -> status());
        rpc.on("agents.setEnabled", JsonObject.class, p -> {
            settings.setEnabled(Params.bool(p, "enabled"));
            apply();
            return status();
        });
        rpc.on("agents.setAccess", JsonObject.class, p -> {
            String access = Params.string(p, "access");
            String id = Params.string(p, "id");
            AgentSettings.Access level = switch (access) {
                case "off" -> AgentSettings.Access.OFF;
                case "read" -> AgentSettings.Access.READ;
                case "ask" -> AgentSettings.Access.ASK;
                default -> throw new IllegalArgumentException("Unknown access: " + access);
            };
            if (level == AgentSettings.Access.ASK && ProfileStore.getInstance().loadConnections().stream()
                    .noneMatch(c -> c.getId().equals(id) && AgentSql.canRun(c.getDbType()))) {
                throw new IllegalArgumentException("Agents cannot change data on this kind of database.");
            }
            settings.setAccess(id, level);
            return status();
        });
        rpc.on("agents.disconnect", JsonObject.class, p -> {
            mcp.disconnectAll();
            return status();
        });
        // asked for by the settings page only: it looks for programs and reads their files
        rpc.on("agents.tools", JsonObject.class, p -> toolList());
        rpc.on("agents.addTool", JsonObject.class, p -> {
            AgentClients.Client tool = AgentClients.Client.of(Params.string(p, "id"));
            List<String> command = command();
            if (command.isEmpty()) {
                throw new IllegalStateException("Restart QueryExe once to finish updating.");
            }
            tools.add(tool, command);
            return toolList();
        });
        rpc.on("agents.removeTool", JsonObject.class, p -> {
            tools.remove(AgentClients.Client.of(Params.string(p, "id")));
            return toolList();
        });
        rpc.on("agents.takeRequests", JsonObject.class, p -> Map.of("requests", page.take()));
        rpc.on("agents.reply", JsonObject.class, p -> {
            JsonElement result = p.get("result");
            String error = Params.optionalString(p, "error");
            page.reply(p.get("id").getAsLong(), result != null && result.isJsonObject() ? result.getAsJsonObject() : new JsonObject(),
                    error.isEmpty() ? null : error);
            return Map.of("ok", true);
        });
        rpc.on("agents.clearActivity", JsonObject.class, p -> {
            synchronized (activity) {
                activity.clear();
            }
            return status();
        });
    }

    @Override
    public void close() {
        mcp.close();
    }

    // ------------------------------------------------------------------------------------ what is shared

    /** The saved connections the user lets agents read. */
    private List<ConnectionProfile> shared() {
        List<String> ids = settings.shared();
        return ProfileStore.getInstance().loadConnections().stream()
                .filter(profile -> ids.contains(profile.getId()) && profile.type().isJdbc())
                .toList();
    }

    private static Map<String, Object> doing(String client, String tool, String connection) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("client", client);
        out.put("tool", tool);
        out.put("connection", text(connection, 200));
        return out;
    }

    /** For the status bar: what an agent is doing now, or what it just did. */
    private void showProgress(Map<String, Object> finished) {
        Map<String, Object> now = new LinkedHashMap<>();
        running.values().stream().findFirst().ifPresent(current -> now.put("running", current));
        now.put("finished", finished);
        events.accept("agents.progress", now);
    }

    private Map<String, Object> toolList() {
        List<String> command = command();
        return Map.of("tools", command.isEmpty() ? List.of() : tools.list(command));
    }

    private Map<String, Object> status() {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("enabled", settings.enabled());
        out.put("running", mcp.isRunning());
        out.put("problem", problem);
        out.put("command", command());
        List<Map<String, Object>> clients = new ArrayList<>();
        for (McpClient client : mcp.clients()) {
            clients.add(Map.of("name", client.name(), "version", client.version(), "since", client.connectedAt().toEpochMilli()));
        }
        out.put("clients", clients);
        List<Map<String, Object>> connections = new ArrayList<>();
        for (ConnectionProfile profile : ProfileStore.getInstance().loadConnections()) {
            Map<String, Object> c = new LinkedHashMap<>();
            c.put("id", profile.getId());
            c.put("name", profile.getConnectionName());
            c.put("type", profile.getDbType());
            c.put("available", profile.type().isJdbc());
            c.put("runsSql", AgentSql.canRun(profile.getDbType()));
            c.put("access", settings.access(profile.getId()).name().toLowerCase(java.util.Locale.ROOT));
            connections.add(c);
        }
        out.put("connections", connections);
        synchronized (activity) {
            out.put("activity", new ArrayList<>(activity));
        }
        return out;
    }

    /**
     * What an MCP client has to start to reach this QueryExe. Empty for an installed copy whose stub has no bridge: that is the one
     * run after updating from an older version, because a replaced stub is used from the next start.
     */
    private List<String> command() {
        return Jpack.bridgeCommand().orElseGet(() -> Jpack.isAvailable() ? List.of() : sourceCommand());
    }

    private List<String> sourceCommand() {
        String classPath = Arrays.stream(System.getProperty("java.class.path").split(File.pathSeparator))
                .map(entry -> Path.of(entry).toAbsolutePath().toString()) // the agent starts it from its own folder
                .collect(Collectors.joining(File.pathSeparator));
        Path socket = mcp.options().socket();
        return AgentClients.throughArgumentFile(Path.of(System.getProperty("java.home")), socket.resolveSibling("mcp.args"),
                List.of("-cp", classPath, McpBridge.class.getName(), socket.toString()));
    }

    // ------------------------------------------------------------------------------------ activity

    private void record(McpActivity call) {
        Map<String, Object> notes = AgentTools.takeNotes();
        Map<String, Object> entry = new LinkedHashMap<>();
        entry.put("time", call.startedAt().toEpochMilli());
        entry.put("client", call.client().name());
        entry.put("tool", call.tool());
        // the tools that work in tabs are not told the connection or the SQL: they note what the tab holds
        entry.put("connection", text(notes.getOrDefault("connection", call.arguments().get("connection")), 200));
        entry.put("sql", text(notes.getOrDefault("sql", call.arguments().get("sql")), SQL_KEPT));
        entry.put("rows", notes.get("rows"));
        entry.put("changed", notes.get("changed"));
        entry.put("millis", call.took().toMillis());
        entry.put("outcome", call.outcome().name().toLowerCase(java.util.Locale.ROOT));
        entry.put("error", call.error());
        synchronized (activity) {
            activity.addFirst(entry);
            while (activity.size() > ACTIVITY_KEPT) {
                activity.removeLast();
            }
        }
        // the SQL and what came back stay out of the log file
        log.info("Agent {} used {}: {} in {} ms", oneLine(call.client().name()), call.tool(), call.outcome(), call.took().toMillis());
        events.accept("agents.changed", Map.of());
        Map<String, Object> finished = doing(call.client().name(), call.tool(), (String) entry.get("connection"));
        finished.put("outcome", entry.get("outcome"));
        showProgress(finished);
    }

    private static String text(Object value, int limit) {
        if (!(value instanceof String text)) {
            return null;
        }
        return text.length() <= limit ? text : text.substring(0, limit) + "...";
    }

    /** An agent chooses its own name: it must not be able to write lines into the log. */
    private static String oneLine(String name) {
        String clean = name.replaceAll("\\p{Cntrl}", " ");
        return clean.length() <= 80 ? clean : clean.substring(0, 80);
    }
}
