package io.github.b077as.queryexe.terminal;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import io.github.b077as.queryexe.store.AppSettings;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Optional;

/**
 * Where terminals start and which programs the user chose by hand. Kept apart from the page's own preferences because these are
 * paths on this computer: only a file dialog opened by Java sets them.
 */
public class TerminalSettings {

    private static final String KEY = "terminal";
    private static final String DIRECTORY = "directory";
    private static final String PROGRAMS = "programs";

    public Optional<Path> directory() {
        return path(read(), DIRECTORY).filter(Files::isDirectory);
    }

    /** @param folder where new shells start, or null for the home folder */
    public synchronized void setDirectory(Path folder) {
        JsonObject settings = read();
        if (folder == null) {
            settings.remove(DIRECTORY);
        } else {
            settings.addProperty(DIRECTORY, folder.toString());
        }
        AppSettings.get().setRaw(KEY, settings);
    }

    /** The file the user chose for a program, while it is still there. */
    public Optional<Path> program(String name) {
        return path(programs(read()), name).filter(Files::isRegularFile);
    }

    public synchronized void setProgram(String name, Path file) {
        JsonObject settings = read();
        JsonObject programs = programs(settings);
        if (file == null) {
            programs.remove(name);
        } else {
            programs.addProperty(name, file.toString());
        }
        settings.add(PROGRAMS, programs);
        AppSettings.get().setRaw(KEY, settings);
    }

    private static JsonObject read() {
        JsonElement raw = AppSettings.get().getRaw(KEY);
        return raw != null && raw.isJsonObject() ? raw.getAsJsonObject().deepCopy() : new JsonObject();
    }

    private static JsonObject programs(JsonObject settings) {
        JsonElement programs = settings.get(PROGRAMS);
        return programs != null && programs.isJsonObject() ? programs.getAsJsonObject() : new JsonObject();
    }

    private static Optional<Path> path(JsonObject object, String name) {
        JsonElement value = object.get(name);
        try {
            return value != null && value.isJsonPrimitive() ? Optional.of(Path.of(value.getAsString())) : Optional.empty();
        } catch (RuntimeException e) {
            return Optional.empty();
        }
    }
}
