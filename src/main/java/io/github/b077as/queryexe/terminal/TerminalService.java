package io.github.b077as.queryexe.terminal;

import com.google.gson.Gson;
import io.github.b077as.jolt.Shell;
import io.github.b077as.jolt.Terminal;
import io.github.b077as.jolt.Terminals;
import io.github.b077as.queryexe.Launcher;
import io.github.b077as.queryexe.agent.Agents;
import io.github.b077as.queryexe.connection.ConnectionProfile;
import io.github.b077as.queryexe.connection.DatabaseConnection;
import io.github.b077as.queryexe.connection.SshConfig;
import lombok.extern.slf4j.Slf4j;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * The terminals QueryExe starts itself: a connection's database client, an SSH shell and the AI agent. The page opens plain shells
 * on its own through Jolt; what is started here appears there too ({@code jolt.terminal.onOpen}), told apart by the shell's id.
 */
@Slf4j
public class TerminalService {

    public static final String AGENT = "agent";
    public static final String DATABASE = "db:";
    public static final String SSH = "ssh:";

    /** The programs the settings page lists. */
    public static final List<String> PROGRAMS = List.of("psql", "mysql", "mariadb", "sqlcmd", "sqlite3", "redis-cli", "ssh", "claude");

    private static final int MAX_TERMINALS = 16;

    private static final String AGENT_HINT = "You run in a terminal inside QueryExe, the user's database client. Its queryexe tools "
            + "work with the connections the user shared and with their editor tabs: start with list_tabs or list_connections.";

    private Terminals terminals;
    private Agents agents;
    private CliPrograms programs = new CliPrograms();
    private TerminalSettings settings = new TerminalSettings();

    public TerminalService(Terminals terminals, Agents agents) {
        this.terminals = terminals;
        this.agents = agents;
    }

    public TerminalSettings settings() {
        return settings;
    }

    /** Where shells opened from now on start. */
    public void setDirectory(Path folder) {
        settings.setDirectory(folder);
        terminals.setDirectory(folder != null ? folder : Path.of(System.getProperty("user.home")));
    }

    /** A program as it would be started: the one the user chose, else the one found. */
    public Optional<Path> program(String name) {
        Optional<Path> chosen = settings.program(name);
        if (chosen.isPresent()) {
            return chosen;
        }
        return name.equals("claude") ? agents.claude() : programs.find(name);
    }

    public void openClient(String connectionId) throws SQLException {
        ConnectionProfile profile = connected(connectionId);
        ClientCommand command = ClientCommand.of(profile, DatabaseConnection.getInstance().reachableUrl(connectionId));
        start(DATABASE + connectionId, command);
    }

    public void openSsh(String connectionId) throws SQLException {
        SshConfig ssh = connected(connectionId).getSsh();
        Terminal terminal = start(SSH + connectionId, ClientCommand.ssh(ssh));
        SshLogin.of(ssh).ifPresent(login -> terminal.onOutput(output -> {
            if (login.asks(output)) {
                terminal.write(ssh.getSecret() + "\r");
            }
        }));
    }

    /** The client's command line without the password, with the server as the connection names it. */
    public String commandLine(String connectionId) throws SQLException {
        ConnectionProfile profile = connected(connectionId);
        return ClientCommand.of(profile, profile.getFullUrl()).toLine();
    }

    /**
     * Starts Claude Code in a folder of QueryExe's own, told how to reach this QueryExe. It gets no password: what it may do with
     * a database is what the user set for agents.
     *
     * @return false when agent access is switched off
     */
    public boolean openAgent() {
        Optional<List<String>> bridge = agents.mcpCommand();
        if (bridge.isEmpty()) {
            return false;
        }
        Path claude = program("claude").orElseThrow(() -> new IllegalStateException("Claude Code was not found on this computer."));
        Path folder = Launcher.getAppDataDirectory().resolve("agent");
        Path config = folder.resolve("mcp.json");
        Map<String, Object> server = new LinkedHashMap<>();
        server.put("command", bridge.get().getFirst());
        server.put("args", bridge.get().subList(1, bridge.get().size()));
        try {
            Files.createDirectories(folder);
            Files.writeString(config, new Gson().toJson(Map.of("mcpServers", Map.of("queryexe", server))));
        } catch (IOException e) {
            throw new UncheckedIOException("Could not write the agent's settings: " + e.getMessage(), e);
        }
        room();
        terminals.open(Shell.of(AGENT, "Claude Code", claude.toString(), "--mcp-config", config.toString(),
                "--append-system-prompt", AGENT_HINT), folder);
        return true;
    }

    /**
     * The terminals whose end would lose something: database, SSH and agent sessions, and shells that are running a program. A
     * shell waiting at its prompt is not one.
     */
    public List<String> busy() {
        List<String> names = new ArrayList<>();
        for (Terminal terminal : terminals.running()) {
            String id = terminal.shell().id();
            if (id.startsWith(DATABASE) || id.startsWith(SSH)) {
                ConnectionProfile profile = DatabaseConnection.getInstance().getProfile(id.substring(id.indexOf(':') + 1));
                names.add(terminal.shell().name() + (profile == null ? "" : " on " + profile.getConnectionName()));
            } else if (id.equals(AGENT) || runsSomething(terminal.processId())) {
                names.add(terminal.shell().name());
            }
        }
        return names;
    }

    /**
     * Whether a process has a program under it. One of the shell's own name does not count: Git Bash's {@code bash.exe} is a
     * starter for a second one. A WSL shell's programs live in Linux and are not seen.
     */
    static boolean runsSomething(long pid) {
        return ProcessHandle.of(pid).map(shell -> {
            String own = name(shell);
            return shell.descendants().map(TerminalService::name)
                    .anyMatch(child -> !child.equalsIgnoreCase("conhost.exe") && !child.equalsIgnoreCase(own));
        }).orElse(false);
    }

    private static String name(ProcessHandle process) {
        return process.info().command().map(command -> Path.of(command).getFileName().toString()).orElse("");
    }

    private ConnectionProfile connected(String connectionId) throws SQLException {
        ConnectionProfile profile = DatabaseConnection.getInstance().getProfile(connectionId);
        if (profile == null) {
            throw new SQLException("Connect to it first.");
        }
        return profile;
    }

    private Terminal start(String id, ClientCommand command) {
        String name = null;
        Path program = null;
        for (String candidate : command.getPrograms()) {
            Optional<Path> found = program(candidate);
            if (found.isPresent()) {
                name = candidate;
                program = found.get();
                break;
            }
        }
        if (program == null) {
            throw new ProgramNotFoundException(command.getPrograms().getFirst());
        }
        List<String> line = new ArrayList<>();
        line.add(program.toString());
        line.addAll(command.getArguments());
        room();
        log.info("Starting {} for {}", name, id);
        return terminals.open(new Shell(id, name, line, command.getEnvironment()));
    }

    private void room() {
        if (terminals.running().size() >= MAX_TERMINALS) {
            throw new IllegalStateException("Too many terminals are open.");
        }
    }
}
