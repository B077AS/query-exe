package io.github.b077as.queryexe.store;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class TabStoreTest {

    @TempDir
    private Path folder;

    private TabStore store() {
        return new TabStore(folder.resolve("data").resolve("tabs.json"));
    }

    private TabStore.Tab reloaded(TabStore.Tab tab) throws IOException {
        store().save(new TabStore.Tabs(List.of(tab), 0));
        return store().load().tabs().get(0);
    }

    @Test
    void nothingSavedYetGivesNoTabs() throws IOException {
        assertTrue(store().load().tabs().isEmpty());
    }

    @Test
    void keepsTheOrderTheDraftsAndTheTabInFront() throws IOException {
        TabStore.Tab draft = new TabStore.Tab("a", "Query 1", "select 'è'\n", "", null);
        TabStore.Tab generated = new TabStore.Tab("b", "orders", "select * from orders", null, null);
        store().save(new TabStore.Tabs(List.of(draft, generated), 1));

        TabStore.Tabs loaded = store().load();

        assertEquals(1, loaded.active());
        assertEquals(draft, loaded.tabs().get(0));
        assertEquals("select * from orders", loaded.tabs().get(1).savedText());
    }

    @Test
    void anUnchangedFileTabShowsWhatTheFileHoldsNow() throws IOException {
        Path file = Files.writeString(folder.resolve("q.sql"), "select 2");

        TabStore.Tab tab = reloaded(new TabStore.Tab("a", "q", "select 1", null, file.toString()));

        assertEquals("select 2", tab.text());
        assertEquals("select 2", tab.savedText());
    }

    @Test
    void unsavedChangesOfAFileTabAreKept() throws IOException {
        Path file = Files.writeString(folder.resolve("q.sql"), "select 2");

        TabStore.Tab tab = reloaded(new TabStore.Tab("a", "q", "select 3", "select 1", file.toString()));

        assertEquals("select 3", tab.text());
        assertEquals("select 2", tab.savedText());
    }

    @Test
    void aTabWhoseFileIsGoneKeepsItsTextAsUnsaved() throws IOException {
        TabStore.Tab tab = reloaded(new TabStore.Tab("a", "q", "select 1", null, folder.resolve("gone.sql").toString()));

        assertEquals("select 1", tab.text());
        assertEquals("", tab.savedText());
    }

    @Test
    void aDamagedFileIsKeptAside() throws IOException {
        Path file = folder.resolve("data").resolve("tabs.json");
        Files.createDirectories(file.getParent());
        Files.writeString(file, "{\"tabs\": [");

        assertTrue(store().load().tabs().isEmpty());
        assertEquals("{\"tabs\": [", Files.readString(file.resolveSibling("tabs.json.broken")));
    }
}
