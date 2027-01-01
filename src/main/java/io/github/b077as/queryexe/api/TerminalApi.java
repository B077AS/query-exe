package io.github.b077as.queryexe.api;

import com.google.gson.JsonObject;
import io.github.b077as.jolt.Rpc;
import io.github.b077as.queryexe.app.Params;
import io.github.b077as.queryexe.connection.DatabaseConnection;
import io.github.b077as.queryexe.query.SqlSplitter;
import io.github.b077as.queryexe.terminal.ProgramNotFoundException;
import io.github.b077as.queryexe.terminal.TerminalService;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/** What the terminal panel asks of Java. Opening a plain shell and typing into it is Jolt's own {@code jolt.terminal}. */
public class TerminalApi {

    /** The system dialogs. A path never comes from the page: the user picks it here. */
    public interface Picker {

        Optional<Path> program(String title);

        Optional<Path> folder(String title);
    }

    private TerminalService terminals;
    private Picker picker;

    public TerminalApi(TerminalService terminals, Picker picker) {
        this.terminals = terminals;
        this.picker = picker;
    }

    public void register(Rpc rpc) {
        rpc.on("terminal.info", JsonObject.class, p -> info());
        rpc.on("terminal.openClient", JsonObject.class, p -> {
            try {
                terminals.openClient(Params.string(p, "connectionId"));
            } catch (ProgramNotFoundException e) {
                return Map.of("missing", e.getProgram());
            }
            return Map.of();
        });
        rpc.on("terminal.openSsh", JsonObject.class, p -> {
            try {
                terminals.openSsh(Params.string(p, "connectionId"));
            } catch (ProgramNotFoundException e) {
                return Map.of("missing", e.getProgram());
            }
            return Map.of();
        });
        rpc.on("terminal.openAgent", JsonObject.class, p -> Map.of("disabled", !terminals.openAgent()));
        rpc.on("terminal.commandLine", JsonObject.class, p -> Map.of("line", terminals.commandLine(Params.string(p, "connectionId"))));
        rpc.on("terminal.busy", JsonObject.class, p -> Map.of("names", terminals.busy()));
        rpc.on("terminal.statement", JsonObject.class, this::statement);
        rpc.on("terminal.chooseProgram", JsonObject.class, p -> {
            String name = program(p);
            picker.program("Choose " + name).ifPresent(file -> terminals.settings().setProgram(name, file));
            return info();
        });
        rpc.on("terminal.resetProgram", JsonObject.class, p -> {
            terminals.settings().setProgram(program(p), null);
            return info();
        });
        rpc.on("terminal.chooseDirectory", JsonObject.class, p -> {
            picker.folder("Start terminals in").ifPresent(terminals::setDirectory);
            return info();
        });
        rpc.on("terminal.resetDirectory", JsonObject.class, p -> {
            terminals.setDirectory(null);
            return info();
        });
    }

    private Object info() {
        List<Map<String, Object>> programs = new ArrayList<>();
        for (String name : TerminalService.PROGRAMS) {
            Map<String, Object> program = new LinkedHashMap<>();
            program.put("name", name);
            program.put("path", terminals.program(name).map(Path::toString).orElse(null));
            program.put("chosen", terminals.settings().program(name).isPresent());
            programs.add(program);
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("programs", programs);
        out.put("directory", terminals.settings().directory().map(Path::toString).orElse(null));
        return out;
    }

    /** The statement the caret is in, cut out the way running it would. */
    private Object statement(JsonObject p) {
        var profile = DatabaseConnection.getInstance().getProfile(Params.string(p, "connectionId"));
        String text = Params.string(p, "text");
        if (profile == null || profile.dialect() == null) {
            return Map.of("text", text); // Redis: the caller sends the line it is on
        }
        return Map.of("text", SqlSplitter.statementAt(text, Params.integer(p, "caret"), profile.dialect().getSqlSyntax())
                .map(SqlSplitter.Statement::getText).orElse(""));
    }

    private static String program(JsonObject p) {
        String name = Params.string(p, "name");
        if (!TerminalService.PROGRAMS.contains(name)) {
            throw new IllegalArgumentException("Unknown program: " + name);
        }
        return name;
    }
}
