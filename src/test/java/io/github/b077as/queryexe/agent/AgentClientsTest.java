package io.github.b077as.queryexe.agent;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static io.github.b077as.queryexe.agent.AgentClients.Client.CLAUDE;
import static io.github.b077as.queryexe.agent.AgentClients.Client.VSCODE;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class AgentClientsTest {

    private static final List<String> COMMAND = List.of("C:\\Program Files\\QueryExe\\QueryExe.exe", "mcp");

    @TempDir
    Path folder;

    private AgentClients clients(Map<String, String> environment) {
        return new AgentClients(environment, folder, true);
    }

    @Test
    void findsTheRealProgramsBehindTheirCommandStarters() throws IOException {
        Path npm = Files.createDirectories(folder.resolve("npm"));
        Files.createFile(npm.resolve("claude.cmd"));
        Path claude = Files.createDirectories(npm.resolve("node_modules/@anthropic-ai/claude-code/bin")).resolve("claude.exe");
        Files.createFile(claude);
        Path code = Files.createDirectories(folder.resolve("VS Code/bin"));
        Files.writeString(code.resolve("code.cmd"), "set ELECTRON_RUN_AS_NODE=1\r\n\"%~dp0..\\Code.exe\" \"%~dp0..\\5333c1dd67\\resources\\app\\out\\cli.js\" %*\r\n");
        Files.createFile(folder.resolve("VS Code/Code.exe"));

        AgentClients found = clients(Map.of("PATH", npm + ";" + code + ";relative"));

        assertEquals(List.of(claude.toString()), found.find(CLAUDE).orElseThrow().prefix());
        AgentClients.Program editor = found.find(VSCODE).orElseThrow();
        assertEquals(List.of(folder.resolve("VS Code/Code.exe").toString(),
                folder.resolve("VS Code/5333c1dd67/resources/app/out/cli.js").toString()), editor.prefix());
        assertEquals(Map.of("ELECTRON_RUN_AS_NODE", "1"), editor.environment());
    }

    @Test
    void showsNothingThatIsNotInstalled() {
        assertEquals(List.of(), clients(Map.of("PATH", folder.toString())).list(COMMAND));
    }

    @Test
    void readsWhetherQueryExeIsAlreadyThere() throws IOException {
        AgentClients clients = clients(Map.of("APPDATA", folder.toString()));
        assertEquals(AgentClients.State.MISSING, clients.state(CLAUDE, COMMAND));

        Files.writeString(folder.resolve(".claude.json"),
                "{\"mcpServers\":{\"queryexe\":{\"command\":\"C:\\\\Program Files\\\\QueryExe\\\\QueryExe.exe\",\"args\":[\"mcp\"]}}}");
        assertEquals(AgentClients.State.ADDED, clients.state(CLAUDE, COMMAND));
        assertEquals(AgentClients.State.OUTDATED, clients.state(CLAUDE, List.of("D:\\elsewhere\\QueryExe.exe", "mcp")));

        Path vscode = Files.createDirectories(folder.resolve("Code/User")).resolve("mcp.json");
        Files.writeString(vscode, "{\n  // a comment\n  \"servers\": {\"other\": {\"command\": \"x\"}}\n}");
        assertEquals(AgentClients.State.MISSING, clients.state(VSCODE, COMMAND));
        Files.writeString(vscode, "not json at all {");
        assertEquals(AgentClients.State.MISSING, clients.state(VSCODE, COMMAND));
    }

    @Test
    void readsTheSettingsFolderTheToolWasPointedAt() throws IOException {
        Path other = Files.createDirectories(folder.resolve("elsewhere"));
        Files.writeString(other.resolve(".claude.json"), "{\"mcpServers\":{\"queryexe\":{\"command\":\"x\"}}}");
        assertEquals(AgentClients.State.ADDED, clients(Map.of("CLAUDE_CONFIG_DIR", other.toString())).state(CLAUDE, List.of("x")));
    }

    @Test
    void namesOnlyTheToolsItKnows() {
        assertThrows(IllegalArgumentException.class, () -> AgentClients.Client.of("cmd.exe"));
        assertThrows(IllegalStateException.class, () -> clients(Map.of()).remove(VSCODE));
    }

    @Test
    @EnabledOnOs(OS.WINDOWS)
    void argumentsArriveAsTheyWereSent() throws Exception {
        List<String> sent = List.of("plain", "with space", "{\"command\":\"C:\\\\a b\\\\x.exe\",\"args\":[\"mcp\"]}",
                "ends with a slash\\", "a\\\"b", "R&D|x^y%z");
        List<String> line = new ArrayList<>(List.of(Path.of(System.getProperty("java.home"), "bin", "java.exe").toString(),
                "-cp", AgentClients.windowsArgument(Path.of(ArgumentEcho.class.getProtectionDomain().getCodeSource().getLocation().toURI()).toString()),
                ArgumentEcho.class.getName()));
        sent.forEach(argument -> line.add(AgentClients.windowsArgument(argument)));

        Process process = new ProcessBuilder(line).redirectErrorStream(true).start();
        String said = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);

        assertEquals(0, process.waitFor(), said);
        assertTrue(said.lines().toList().equals(sent), said);
    }

    @Test
    void theArgumentFileCarriesWhatTheCommandLineWould() throws Exception {
        Path classes = Path.of(ArgumentEcho.class.getProtectionDomain().getCodeSource().getLocation().toURI());
        List<String> sent = List.of("with space", "C:\\a b\\new\\table.jar", "say \"hi\"", "ends with a slash\\");
        List<String> arguments = new ArrayList<>(List.of("-cp", classes.toString(), ArgumentEcho.class.getName()));
        arguments.addAll(sent);

        List<String> command = AgentClients.throughArgumentFile(Path.of(System.getProperty("java.home")),
                folder.resolve("data folder/mcp.args"), arguments);

        assertEquals(2, command.size());
        Process process = new ProcessBuilder(command).redirectErrorStream(true).start();
        String said = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        assertEquals(0, process.waitFor(), said);
        assertEquals(sent, said.lines().toList(), said);
    }

    static final class ArgumentEcho {
        public static void main(String[] args) {
            for (String argument : args) {
                System.out.println(argument);
            }
        }
    }
}
