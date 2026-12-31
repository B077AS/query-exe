package io.github.b077as.queryexe.connection;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import io.github.b077as.jolt.credentials.CredentialStore;

class ProfileStoreTest {

    @TempDir
    Path folder;

    /** A keystore in memory that can be told to refuse writes, as a locked or full one does. */
    private static final class FakeStore implements CredentialStore {
        final Map<String, String> secrets = new ConcurrentHashMap<>();
        boolean refuses;

        @Override
        public Optional<String> get(String account) {
            return Optional.ofNullable(secrets.get(account));
        }

        @Override
        public void put(String account, String secret) {
            if (refuses) {
                throw new IllegalStateException("The keystore is locked");
            }
            secrets.put(account, secret);
        }

        @Override
        public boolean delete(String account) {
            return secrets.remove(account) != null;
        }
    }

    private final FakeStore keystore = new FakeStore();

    private Path file() {
        return folder.resolve("connections.json");
    }

    private ProfileStore open() {
        return new ProfileStore(file(), new PasswordVault(keystore));
    }

    private JsonObject onDisk() throws IOException {
        return JsonParser.parseString(Files.readString(file(), StandardCharsets.UTF_8)).getAsJsonObject();
    }

    private static JsonObject connection(String name, String password) {
        JsonObject json = new JsonObject();
        json.addProperty("connectionName", name);
        json.addProperty("dbType", "PostgreSQL");
        json.addProperty("host", "localhost");
        json.addProperty("port", "5432");
        json.addProperty("databaseName", "app");
        json.addProperty("username", "me");
        if (password != null) {
            json.addProperty("password", password);
        }
        return json;
    }

    private void writeOldFile(String password) throws IOException {
        JsonObject all = new JsonObject();
        all.add("old", connection("from an older version", password));
        Files.writeString(file(), all.toString(), StandardCharsets.UTF_8);
    }

    // ---- passwords ----

    @Test
    void aPasswordTheKeystoreRefusesDuringMigrationStaysInTheFile() throws Exception {
        writeOldFile("s3cret-pw");
        keystore.refuses = true;

        open();

        assertEquals("s3cret-pw", onDisk().getAsJsonObject("old").get("password").getAsString());
    }

    @Test
    void migrationMovesThePasswordOnceTheKeystoreTakesIt() throws Exception {
        writeOldFile("s3cret-pw");
        keystore.refuses = true;
        open();
        keystore.refuses = false;

        ProfileStore store = open();

        assertFalse(onDisk().getAsJsonObject("old").has("password"));
        assertEquals("s3cret-pw", store.loadConnection("old").getPassword());
    }

    @Test
    void savingSaysWhenThePasswordWasNotStored() {
        ProfileStore store = open();
        assertTrue(store.saveConnection("a", connection("a", "pw")));
        assertTrue(store.saveConnection("b", connection("b", null)), "nothing to store is not a failure");

        keystore.refuses = true;

        assertFalse(store.saveConnection("c", connection("c", "pw")));
        assertEquals("c", store.loadConnection("c").getConnectionName(), "the connection itself is saved");
    }

    @Test
    void savingAnUnmigratedConnectionAgainDoesNotDropItsOnlyCopyOfThePassword() throws Exception {
        writeOldFile("s3cret-pw");
        keystore.refuses = true;
        ProfileStore store = open();

        // what the edit dialog does: the stored definition, with the same password, saved again
        assertFalse(store.saveConnection("old", store.getConnection("old")));

        assertEquals("s3cret-pw", onDisk().getAsJsonObject("old").get("password").getAsString());
    }

    @Test
    void anExportWithPasswordsIncludesOneStillInTheFile() throws Exception {
        writeOldFile("s3cret-pw");
        keystore.refuses = true;
        ProfileStore store = open();

        assertEquals("s3cret-pw", store.exportConnections(true).getAsJsonObject("old").get("password").getAsString());
        assertFalse(store.exportConnections(false).getAsJsonObject("old").has("password"));
    }

    // ---- the file ----

    @Test
    void savesFromManyThreadsAreAllKept() throws Exception {
        ProfileStore store = open();
        List<Thread> threads = new ArrayList<>();
        Map<String, Throwable> failures = new HashMap<>();
        for (int i = 0; i < 40; i++) {
            String id = "c" + i;
            threads.add(Thread.ofVirtual().unstarted(() -> {
                try {
                    store.saveConnection(id, connection(id, null));
                } catch (RuntimeException e) {
                    synchronized (failures) {
                        failures.put(id, e);
                    }
                }
            }));
        }
        threads.forEach(Thread::start);
        for (Thread thread : threads) {
            thread.join();
        }

        assertEquals(Map.of(), failures);
        assertEquals(40, store.loadConnections().size());
    }

    @Test
    void nothingIsLeftNextToTheFile() throws Exception {
        ProfileStore store = open();
        store.saveConnection("a", connection("a", null));
        store.saveConnection("b", connection("b", null));
        store.deleteConnection("a");

        try (var files = Files.list(folder)) {
            assertEquals(List.of("connections.json"), files.map(p -> p.getFileName().toString()).toList());
        }
    }

    @Test
    void aDamagedFileIsKeptAsideBeforeAnythingIsWrittenOverIt() throws Exception {
        Files.writeString(file(), "{\"a\":{\"connectionName\":\"half of a sa", StandardCharsets.UTF_8);
        ProfileStore store = open();

        store.saveConnection("b", connection("b", null));

        assertTrue(Files.readString(folder.resolve("connections.json.broken")).contains("half of a sa"));
        assertEquals(1, store.loadConnections().size());
    }

    @Test
    void oneMalformedConnectionDoesNotHideTheOthers() throws Exception {
        JsonObject all = new JsonObject();
        all.add("good", connection("good", null));
        JsonObject bad = connection("bad", null);
        bad.addProperty("dbType", "NoSuchEngine");
        all.add("bad", bad);
        Files.writeString(file(), all.toString(), StandardCharsets.UTF_8);

        List<ConnectionProfile> loaded = open().loadConnections();

        assertEquals(List.of("good"), loaded.stream().map(ConnectionProfile::getConnectionName).toList());
    }
}
