package io.github.b077as.queryexe.store;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonParseException;
import lombok.extern.slf4j.Slf4j;

/**
 * The query tabs that are open, with the SQL in them (saved to a file or not), kept in one JSON file so the next start,
 * or a page that was reloaded, finds them again. Results and sessions are not kept.
 */
@Slf4j
public class TabStore {

    /**
     * One tab. {@code savedText} is what the tab counts as saved (the file's content, or the SQL that was generated for it);
     * null means it equals {@code text}, so nothing is unsaved. {@code path} is null for a tab that has no file.
     */
    public record Tab(String connectionId, String title, String text, String savedText, String path) {
    }

    /** The tabs in their order, and the position of the one in front (-1 when there is none). */
    public record Tabs(List<Tab> tabs, int active) {
    }

    private static final Tabs NONE = new Tabs(List.of(), -1);

    private final Path file;
    private final Gson gson = new GsonBuilder().setPrettyPrinting().create();

    public TabStore(Path file) {
        this.file = file;
    }

    /**
     * What was open last. A tab with a file is brought up to date with it: one without unsaved changes shows what the file
     * holds now, one with changes keeps them, and one whose file cannot be read keeps its text as unsaved.
     *
     * @throws IOException when the file exists but cannot be read; the caller must then not save over it
     */
    public synchronized Tabs load() throws IOException {
        if (!Files.exists(file)) {
            return NONE;
        }
        String json = new String(Files.readAllBytes(file), StandardCharsets.UTF_8);
        Tabs stored;
        try {
            stored = gson.fromJson(json, Tabs.class);
        } catch (JsonParseException e) {
            // kept aside: the next save would otherwise overwrite SQL that could still be recovered by hand
            log.error("Error reading the saved tabs", e);
            Files.copy(file, file.resolveSibling(file.getFileName() + ".broken"), StandardCopyOption.REPLACE_EXISTING);
            return NONE;
        }
        if (stored == null || stored.tabs() == null) {
            return NONE;
        }
        List<Tab> tabs = new ArrayList<>(stored.tabs().stream()
                .filter(t -> t != null && t.connectionId() != null)
                .map(TabStore::refreshed)
                .toList());
        return new Tabs(tabs, stored.active());
    }

    /** Written to a temporary file and moved over the real one, so a crash never leaves half of it. */
    public synchronized void save(Tabs tabs) throws IOException {
        Files.createDirectories(file.getParent());
        Path temp = file.resolveSibling(file.getFileName() + ".tmp");
        Files.writeString(temp, gson.toJson(tabs), StandardCharsets.UTF_8);
        try {
            Files.move(temp, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (AtomicMoveNotSupportedException e) {
            Files.move(temp, file, StandardCopyOption.REPLACE_EXISTING);
        }
    }

    private static Tab refreshed(Tab tab) {
        String title = Objects.requireNonNullElse(tab.title(), "Query");
        String text = Objects.requireNonNullElse(tab.text(), "");
        String savedText = Objects.requireNonNullElse(tab.savedText(), text);
        if (tab.path() == null) {
            return new Tab(tab.connectionId(), title, text, savedText, null);
        }
        boolean unchanged = text.equals(savedText);
        try {
            String onDisk = Files.readString(Path.of(tab.path()), StandardCharsets.UTF_8);
            return new Tab(tab.connectionId(), title, unchanged ? onDisk : text, onDisk, tab.path());
        } catch (IOException | IllegalArgumentException e) {
            log.warn("Could not read {} again, its tab keeps the last text: {}", tab.path(), e.toString());
            return new Tab(tab.connectionId(), title, text, "", tab.path());
        }
    }
}
