package io.github.b077as.queryexe.agent;

import com.google.gson.Gson;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * The agent programs on this computer that QueryExe can add itself to with one click. Each is asked to do it through its own command
 * line, so QueryExe never writes their settings; it only reads them to show whether it is already there.
 *
 * <p>Nothing the page sends ends up on a command line: the page names one of {@link Client}, everything else is QueryExe's own.
 */
final class AgentClients {

    private static final String SERVER = "queryexe";
    private static final int TIMEOUT_SECONDS = 30;
    /** Where {@code code.cmd} says the script of its command line is, relative to the {@code bin} folder it is in. */
    private static final Pattern CODE_CLI = Pattern.compile("%~dp0\\.\\.\\\\((?:[^\"\\r\\n]*\\\\)?resources\\\\app\\\\out\\\\cli\\.js)");

    enum Client {
        CLAUDE("claude", "Claude Code", true),
        /** Its command line can add a server but not remove one. */
        VSCODE("vscode", "VS Code", false);

        final String id;
        final String label;
        final boolean removable;

        Client(String id, String label, boolean removable) {
            this.id = id;
            this.label = label;
            this.removable = removable;
        }

        static Client of(String id) {
            for (Client client : values()) {
                if (client.id.equals(id)) {
                    return client;
                }
            }
            throw new IllegalArgumentException("Unknown agent tool: " + id);
        }
    }

    enum State {
        ADDED,
        /** There is a QueryExe entry, but it starts something else: another copy, or one that has moved. */
        OUTDATED,
        MISSING
    }

    /** How to start a tool's command line: what goes before our arguments, and what its environment needs. */
    record Program(List<String> prefix, Map<String, String> environment) {
    }

    private final Map<String, String> environment;
    private final Path home;
    private final boolean windows;

    AgentClients() {
        this(System.getenv(), Path.of(System.getProperty("user.home")),
                System.getProperty("os.name", "").toLowerCase().contains("win"));
    }

    AgentClients(Map<String, String> environment, Path home, boolean windows) {
        this.environment = environment;
        this.home = home;
        this.windows = windows;
    }

    /** The tools found on this computer, as the settings page shows them. */
    List<Map<String, Object>> list(List<String> command) {
        List<Map<String, Object>> tools = new ArrayList<>();
        for (Client client : Client.values()) {
            if (find(client).isEmpty()) {
                continue;
            }
            Map<String, Object> tool = new LinkedHashMap<>();
            tool.put("id", client.id);
            tool.put("name", client.label);
            tool.put("removable", client.removable);
            tool.put("state", state(client, command).name().toLowerCase(java.util.Locale.ROOT));
            tools.add(tool);
        }
        return tools;
    }

    void add(Client client, List<String> command) {
        Program program = require(client);
        switch (client) {
            case CLAUDE -> {
                // it refuses to add a name that is taken
                if (state(client, command) != State.MISSING) {
                    remove(client);
                }
                List<String> arguments = new ArrayList<>(List.of("mcp", "add", "--scope", "user", SERVER, "--"));
                arguments.addAll(command);
                run(client, program, arguments);
            }
            case VSCODE -> {
                Map<String, Object> server = new LinkedHashMap<>();
                server.put("name", SERVER);
                server.put("command", command.getFirst());
                server.put("args", command.subList(1, command.size()));
                run(client, program, List.of("--add-mcp", new Gson().toJson(server)));
            }
        }
    }

    void remove(Client client) {
        if (!client.removable) {
            throw new IllegalStateException(client.label + " removes its servers itself.");
        }
        run(client, require(client), List.of("mcp", "remove", "--scope", "user", SERVER));
    }

    // ------------------------------------------------------------------------------------ a short command from source

    /**
     * {@code java @file}, with the arguments written into the file: a QueryExe run from source is started by Java with every library
     * named on the command line, too long to read, and out of date as soon as one of them changes. The file is rewritten at each
     * start. When it cannot be written the arguments go on the command line themselves.
     */
    static List<String> throughArgumentFile(Path javaHome, Path file, List<String> arguments) {
        Path java = javaHome.resolve("bin").resolve("java.exe");
        String program = (Files.isRegularFile(java) ? java : javaHome.resolve("bin").resolve("java")).toString();
        StringBuilder lines = new StringBuilder();
        for (String argument : arguments) {
            // inside quotes the Java launcher takes a backslash as an escape
            lines.append('"').append(argument.replace("\\", "\\\\").replace("\"", "\\\"")).append("\"\n");
        }
        try {
            // the launcher reads the file in the system's own encoding, not UTF-8
            byte[] content = lines.toString().getBytes(Charset.forName(System.getProperty("native.encoding", "UTF-8")));
            if (!Files.isRegularFile(file) || !Arrays.equals(Files.readAllBytes(file), content)) {
                Files.createDirectories(file.getParent());
                Files.write(file, content);
            }
            return List.of(program, "@" + file);
        } catch (IOException e) {
            List<String> whole = new ArrayList<>(List.of(program));
            whole.addAll(arguments);
            return whole;
        }
    }

    // ------------------------------------------------------------------------------------ is it there

    State state(Client client, List<String> command) {
        Path file = settingsFile(client);
        if (file == null || !Files.isRegularFile(file)) {
            return State.MISSING;
        }
        try {
            // Gson reads leniently: VS Code allows comments in its file
            JsonElement root = JsonParser.parseString(Files.readString(file));
            String section = client == Client.CLAUDE ? "mcpServers" : "servers";
            JsonObject entry = object(object(root, section), SERVER);
            if (entry == null) {
                return State.MISSING;
            }
            List<String> registered = new ArrayList<>();
            registered.add(entry.get("command").getAsString());
            if (entry.has("args")) {
                entry.getAsJsonArray("args").forEach(a -> registered.add(a.getAsString()));
            }
            return registered.equals(command) ? State.ADDED : State.OUTDATED;
        } catch (IOException | RuntimeException e) {
            return State.MISSING; // not ours to judge: the tool itself will say what is wrong when asked to add
        }
    }

    private static JsonObject object(JsonElement parent, String name) {
        if (parent == null || !parent.isJsonObject()) {
            return null;
        }
        JsonElement child = parent.getAsJsonObject().get(name);
        return child != null && child.isJsonObject() ? child.getAsJsonObject() : null;
    }

    private Path settingsFile(Client client) {
        if (client == Client.CLAUDE) {
            Path folder = folder("CLAUDE_CONFIG_DIR");
            return (folder != null ? folder : home).resolve(".claude.json");
        }
        Path data = folder("VSCODE_APPDATA");
        if (data == null) {
            data = windows ? folder("APPDATA") : folder("XDG_CONFIG_HOME");
        }
        if (data == null) {
            data = windows ? null : home.resolve(".config");
        }
        return data == null ? null : data.resolve("Code").resolve("User").resolve("mcp.json");
    }

    private Path folder(String variable) {
        String value = environment.get(variable);
        return value == null || value.isBlank() ? null : Path.of(value);
    }

    // ------------------------------------------------------------------------------------ finding them

    /**
     * On Windows the real programs rather than their {@code .cmd} starters: arguments that pass through {@code cmd.exe} lose their
     * quotes, and {@code cmd.exe} acts on characters a folder name may hold.
     */
    Optional<Program> find(Client client) {
        for (Path folder : searchPath(client)) {
            Optional<Program> found = client == Client.CLAUDE ? claudeIn(folder) : codeIn(folder);
            if (found.isPresent()) {
                return found;
            }
        }
        return Optional.empty();
    }

    private List<Path> searchPath(Client client) {
        List<Path> folders = new ArrayList<>();
        String path = environment.getOrDefault("PATH", environment.getOrDefault("Path", ""));
        for (String entry : path.split(windows ? ";" : ":")) {
            try {
                Path folder = Path.of(entry.replace("\"", ""));
                if (folder.isAbsolute()) { // never whatever folder QueryExe happens to run in
                    folders.add(folder);
                }
            } catch (RuntimeException ignored) {
                // an entry that is no path at all
            }
        }
        // where their installers put them, for a PATH that does not say
        if (client == Client.CLAUDE) {
            folders.add(home.resolve(".local").resolve("bin"));
        } else if (windows) {
            Path local = folder("LOCALAPPDATA");
            if (local != null) {
                folders.add(local.resolve("Programs").resolve("Microsoft VS Code").resolve("bin"));
            }
        }
        return folders;
    }

    private Optional<Program> claudeIn(Path folder) {
        if (!windows) {
            return executable(folder.resolve("claude"));
        }
        Path program = folder.resolve("claude.exe");
        if (!Files.isRegularFile(program) && Files.isRegularFile(folder.resolve("claude.cmd"))) {
            // installed with npm
            program = folder.resolve("node_modules").resolve("@anthropic-ai").resolve("claude-code").resolve("bin").resolve("claude.exe");
        }
        return Files.isRegularFile(program) ? Optional.of(new Program(List.of(program.toString()), Map.of())) : Optional.empty();
    }

    private Optional<Program> codeIn(Path folder) {
        if (!windows) {
            return executable(folder.resolve("code"));
        }
        Path starter = folder.resolve("code.cmd");
        Path install = folder.getParent();
        if (install == null || !Files.isRegularFile(starter) || !Files.isRegularFile(install.resolve("Code.exe"))) {
            return Optional.empty();
        }
        try {
            Matcher script = CODE_CLI.matcher(new String(Files.readAllBytes(starter), StandardCharsets.UTF_8));
            if (!script.find()) {
                return Optional.empty();
            }
            Path cli = install;
            for (String part : script.group(1).split("\\\\")) {
                cli = cli.resolve(part);
            }
            // what code.cmd does: the editor's own program, run as Node
            return Optional.of(new Program(List.of(install.resolve("Code.exe").toString(), cli.toString()),
                    Map.of("ELECTRON_RUN_AS_NODE", "1")));
        } catch (IOException e) {
            return Optional.empty();
        }
    }

    private static Optional<Program> executable(Path file) {
        return Files.isRegularFile(file) && Files.isExecutable(file)
                ? Optional.of(new Program(List.of(file.toString()), Map.of()))
                : Optional.empty();
    }

    private Program require(Client client) {
        return find(client).orElseThrow(() -> new IllegalStateException(client.label + " was not found on this computer."));
    }

    // ------------------------------------------------------------------------------------ running them

    private void run(Client client, Program program, List<String> arguments) {
        List<String> line = new ArrayList<>(program.prefix());
        line.addAll(arguments);
        if (windows) {
            for (int i = 1; i < line.size(); i++) {
                line.set(i, windowsArgument(line.get(i)));
            }
        }
        Path output = null;
        try {
            output = Files.createTempFile("queryexe-agent-", ".txt");
            ProcessBuilder builder = new ProcessBuilder(line)
                    .directory(home.toFile())
                    .redirectErrorStream(true)
                    .redirectOutput(output.toFile());
            builder.environment().putAll(program.environment());
            Process process = builder.start();
            process.getOutputStream().close();
            if (!process.waitFor(TIMEOUT_SECONDS, TimeUnit.SECONDS)) {
                process.descendants().forEach(ProcessHandle::destroyForcibly);
                process.destroyForcibly();
                throw new IllegalStateException(client.label + " did not answer.");
            }
            if (process.exitValue() != 0) {
                String said = new String(Files.readAllBytes(output), StandardCharsets.UTF_8).strip();
                throw new IllegalStateException(client.label + " refused: " + (said.length() > 300 ? said.substring(0, 300) : said));
            }
        } catch (IOException e) {
            throw new UncheckedIOException("Could not start " + client.label + ": " + e.getMessage(), e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Interrupted while waiting for " + client.label + ".");
        } finally {
            if (output != null) {
                output.toFile().delete();
            }
        }
    }

    /**
     * Quotes one argument the way Windows programs take them apart. Java puts an argument with spaces in quotes but leaves the quotes
     * inside it alone, which would cut up the JSON handed to VS Code.
     */
    static String windowsArgument(String argument) {
        if (!argument.isEmpty() && argument.chars().noneMatch(c -> c == ' ' || c == '\t' || c == '"')) {
            return argument;
        }
        StringBuilder out = new StringBuilder("\"");
        int slashes = 0;
        for (int i = 0; i < argument.length(); i++) {
            char c = argument.charAt(i);
            if (c == '\\') {
                slashes++;
                continue;
            }
            // backslashes count as escapes only in front of a quote
            out.append("\\".repeat(c == '"' ? slashes * 2 + 1 : slashes)).append(c);
            slashes = 0;
        }
        return out.append("\\".repeat(slashes * 2)).append('"').toString();
    }
}
