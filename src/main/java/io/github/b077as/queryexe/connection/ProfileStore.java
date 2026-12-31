package io.github.b077as.queryexe.connection;

import com.google.gson.*;
import lombok.extern.slf4j.Slf4j;
import io.github.b077as.queryexe.connection.ConnectionProfile;
import io.github.b077as.queryexe.connection.ConnectionProfileDeserializer;
import io.github.b077as.queryexe.Launcher;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.Consumer;

@Slf4j
public class ProfileStore {

    private static volatile ProfileStore instance;
    private Path connectionsPath;
    private Gson gson;
    @lombok.Getter
    private PasswordVault vault;

    private ProfileStore() {
        this(Launcher.getDataDirectory().resolve("connections.json"), new PasswordVault());
    }

    /** For tests: another file and keystore. */
    ProfileStore(Path connectionsPath, PasswordVault vault) {
        this.connectionsPath = connectionsPath;
        this.gson = new GsonBuilder().setPrettyPrinting().create();
        this.vault = vault;

        migratePasswordsIfNeeded();
    }

    public static ProfileStore getInstance() {
        if (instance == null) {
            synchronized (ProfileStore.class) {
                if (instance == null) {
                    instance = new ProfileStore();
                }
            }
        }
        return instance;
    }

    private void migratePasswordsIfNeeded() {
        if (!vault.isAvailable() || !Files.exists(connectionsPath)) {
            return;
        }

        try {
            JsonObject connections = readConnections();
            boolean needsMigration = false;

            for (Map.Entry<String, JsonElement> entry : connections.entrySet()) {
                JsonObject conn = entry.getValue().getAsJsonObject();
                if (conn.has("password") && !conn.get("password").isJsonNull()) {
                    needsMigration = true;
                    break;
                }
            }

            if (needsMigration) {
                log.info("Migrating passwords to secure storage...");
                migratePasswordsToSecureStorage();
            }
        } catch (Exception e) {
            log.error("Error checking for password migration", e);
        }
    }

    private void migratePasswordsToSecureStorage() {
        if (!vault.isAvailable()) {
            log.error("Cannot migrate passwords: credential store not available");
            return;
        }

        JsonObject connections = readConnections();
        boolean modified = false;

        for (Map.Entry<String, JsonElement> entry : connections.entrySet()) {
            String connectionId = entry.getKey();
            JsonObject conn = entry.getValue().getAsJsonObject();

            String password = plainPassword(conn);
            if (password != null && !password.isEmpty()) {
                // the file keeps its only copy until the keystore has one
                if (vault.store(connectionId, password)) {
                    conn.remove("password");
                    modified = true;
                    log.info("Migrated password for connection: {}", connectionId);
                } else {
                    log.warn("The password of connection {} stays in connections.json until the keystore takes it", connectionId);
                }
            }
        }

        if (modified) {
            try {
                writeConnections(connections);
                log.info("Password migration completed successfully");
            } catch (IOException e) {
                log.error("Error saving connections after migration", e);
            }
        }
    }

    /** A password still written in the file (from before the keystore, or one it has not taken yet), or null. */
    private static String plainPassword(JsonObject connection) {
        JsonElement password = connection.get("password");
        return password == null || password.isJsonNull() ? null : password.getAsString();
    }

    private static String sshKey(String connectionId) {
        return connectionId + ".ssh";
    }

    /** Puts the SSH secret from the credential store into a connection's JSON, when it has an ssh section. */
    private void addSshSecret(String connectionId, JsonObject json) {
        if (json.has("ssh")) {
            String secret = vault.retrieve(sshKey(connectionId));
            if (secret != null) {
                json.addProperty("sshPassword", secret);
            }
        }
    }

    /**
     * The saved connections. A file that cannot be read is an error, never "no connections": writing after such a read would
     * replace every saved connection. A damaged one is copied aside first, for the same reason.
     */
    private synchronized JsonObject readConnections() {
        if (!Files.exists(connectionsPath)) {
            return new JsonObject();
        }

        try {
            String text = Files.readString(connectionsPath, StandardCharsets.UTF_8);
            if (text.isBlank()) {
                return new JsonObject();
            }
            try {
                JsonElement element = JsonParser.parseString(text);
                if (element.isJsonObject()) {
                    return element.getAsJsonObject();
                }
            } catch (JsonParseException e) {
                log.error("The connections file is not valid JSON", e);
            }
            Path aside = connectionsPath.resolveSibling(connectionsPath.getFileName() + ".broken");
            Files.copy(connectionsPath, aside, StandardCopyOption.REPLACE_EXISTING);
            log.error("The connections file is damaged; a copy was kept as {}", aside);
            return new JsonObject();
        } catch (IOException e) {
            throw new UncheckedIOException("Could not read the saved connections: " + e.getMessage(), e);
        }
    }

    /** Written to a temporary file and moved over the real one, so a crash never leaves half of it. */
    private synchronized void writeConnections(JsonObject connections) throws IOException {
        Path folder = connectionsPath.toAbsolutePath().getParent();
        Files.createDirectories(folder);
        Path temp = Files.createTempFile(folder, "connections", ".tmp");
        try {
            try (FileChannel channel = FileChannel.open(temp, StandardOpenOption.WRITE)) {
                ByteBuffer bytes = StandardCharsets.UTF_8.encode(gson.toJson(connections));
                while (bytes.hasRemaining()) {
                    channel.write(bytes);
                }
                channel.force(true);
            }
            try {
                Files.move(temp, connectionsPath, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            } catch (AtomicMoveNotSupportedException e) {
                Files.move(temp, connectionsPath, StandardCopyOption.REPLACE_EXISTING);
            }
        } finally {
            Files.deleteIfExists(temp);
        }
    }

    /** Read, change and write as one step: handlers run on several threads. */
    private synchronized void modifyConnections(Consumer<JsonObject> modifier) {
        try {
            JsonObject connections = readConnections();
            modifier.accept(connections);
            writeConnections(connections);
        } catch (IOException e) {
            log.error("Error saving connections", e);
            throw new RuntimeException("Failed to save connections", e);
        }
    }

    public List<ConnectionProfile> loadConnections() {
        List<ConnectionProfile> connections = new ArrayList<>();

        if (!Files.exists(connectionsPath)) {
            log.debug("No connections file found at: {}", connectionsPath);
            return connections;
        }

        try {
            Gson gsonWithDeserializer = new GsonBuilder()
                    .registerTypeAdapter(ConnectionProfile.class, new ConnectionProfileDeserializer())
                    .create();

            JsonObject connectionsJson = readConnections();

            for (Map.Entry<String, JsonElement> entry : connectionsJson.entrySet()) {
                String connectionId = entry.getKey();
                if (!entry.getValue().isJsonObject()) {
                    continue;
                }
                JsonObject element = entry.getValue().getAsJsonObject();
                element.addProperty("id", connectionId);

                String password = vault.retrieve(connectionId);

                if (password != null) {
                    element.addProperty("password", password);
                }
                addSshSecret(connectionId, element);

                ConnectionProfile connection = gsonWithDeserializer.fromJson(element, ConnectionProfile.class);
                if (connection != null) { // a malformed entry is logged by the deserializer and left out
                    connections.add(connection);
                }
            }
        } catch (Exception e) {
            log.error("Error loading connections", e);
        }

        return connections;
    }

    public ConnectionProfile loadConnection(String connectionId) {
        JsonObject element = getConnection(connectionId);
        if (element == null) {
            return null;
        }

        element.addProperty("id", connectionId);
        addSshSecret(connectionId, element);

        try {
            Gson gsonWithDeserializer = new GsonBuilder()
                    .registerTypeAdapter(ConnectionProfile.class, new ConnectionProfileDeserializer())
                    .create();
            return gsonWithDeserializer.fromJson(element, ConnectionProfile.class);
        } catch (Exception e) {
            log.error("Error loading connection {}", connectionId, e);
            return null;
        }
    }

    /**
     * Saves a definition; its {@code password} and {@code sshPassword} go to the keystore, not into the file.
     *
     * @return false when the connection was saved but the keystore did not take one of those secrets
     */
    public boolean saveConnection(String connectionId, JsonObject connectionData) {
        String password = null;
        if (connectionData.has("password") && !connectionData.get("password").isJsonNull()) {
            password = connectionData.get("password").getAsString();
            connectionData.remove("password");
        }

        String sshSecret = connectionData.has("sshPassword") && !connectionData.get("sshPassword").isJsonNull()
                ? connectionData.get("sshPassword").getAsString() : null;
        connectionData.remove("sshPassword");
        boolean usesSsh = connectionData.has("ssh");

        boolean passwordStored = vault.store(connectionId, password);
        boolean sshStored = !usesSsh || vault.store(sshKey(connectionId), sshSecret);

        String kept = password;
        modifyConnections(connections -> {
            // The edit dialog knows nothing about home page organisation; keep it across edits.
            JsonObject previous = connections.has(connectionId) ? connections.getAsJsonObject(connectionId) : null;
            if (previous != null) {
                for (String key : new String[]{"folder", "pinned"}) {
                    if (!connectionData.has(key) && previous.has(key)) {
                        connectionData.add(key, previous.get(key));
                    }
                }
                // still the file's only copy of this password: it stays until the keystore takes it
                if (!passwordStored && kept.equals(plainPassword(previous))) {
                    connectionData.addProperty("password", kept);
                }
            }
            connections.add(connectionId, connectionData);
        });

        if (!usesSsh) {
            vault.forget(sshKey(connectionId));
        }
        return passwordStored && sshStored;
    }

    public JsonObject getConnection(String connectionId) {
        JsonObject connections = readConnections();
        if (connections.has(connectionId)) {
            JsonObject connection = connections.getAsJsonObject(connectionId).deepCopy();

            String password = vault.retrieve(connectionId);

            if (password != null) {
                connection.addProperty("password", password);
            }
            addSshSecret(connectionId, connection);

            return connection;
        }
        return null;
    }

    /** Every saved connection as stored, with its passwords from the credential store added when {@code withSecrets}. */
    public JsonObject exportConnections(boolean withSecrets) {
        JsonObject out = new JsonObject();
        for (Map.Entry<String, JsonElement> entry : readConnections().entrySet()) {
            if (!entry.getValue().isJsonObject()) {
                continue;
            }
            JsonObject connection = entry.getValue().getAsJsonObject().deepCopy();
            String inFile = plainPassword(connection);
            connection.remove("password");
            connection.remove("sshPassword");
            if (withSecrets) {
                String password = vault.retrieve(entry.getKey());
                if (password == null) {
                    password = inFile;
                }
                if (password != null) {
                    connection.addProperty("password", password);
                }
                addSshSecret(entry.getKey(), connection);
            }
            out.add(entry.getKey(), connection);
        }
        return out;
    }

    /** What an import did: the ids it added, and how many of those the keystore did not take the password of. */
    public record Imported(List<String> ids, int secretsNotStored) {
    }

    /**
     * Adds connections from an export. One whose id is already saved is kept as a second connection under a new id,
     * never overwritten. Entries that are not valid connections are skipped.
     */
    public Imported importConnections(JsonObject incoming) {
        Gson reader = new GsonBuilder().registerTypeAdapter(ConnectionProfile.class, new ConnectionProfileDeserializer()).create();
        JsonObject existing = readConnections();
        List<String> added = new ArrayList<>();
        int secretsNotStored = 0;
        for (Map.Entry<String, JsonElement> entry : incoming.entrySet()) {
            try {
                JsonObject connection = entry.getValue().getAsJsonObject().deepCopy();
                connection.addProperty("id", entry.getKey());
                if (reader.fromJson(connection, ConnectionProfile.class) == null) {
                    continue;
                }
                connection.remove("id");
                String id = entry.getKey();
                if (existing.has(id) || id.isBlank()) {
                    id = UUID.randomUUID().toString();
                    String name = connection.has("connectionName") ? connection.get("connectionName").getAsString() : "Connection";
                    connection.addProperty("connectionName", name + " (imported)");
                }
                if (!saveConnection(id, connection)) {
                    secretsNotStored++;
                }
                added.add(id);
            } catch (Exception e) {
                log.warn("Skipped a connection that could not be imported: {}", entry.getKey(), e);
            }
        }
        return new Imported(added, secretsNotStored);
    }

    /** Files a connection under a folder (null = ungrouped). */
    public void setConnectionFolder(String connectionId, String folder) {
        modifyConnections(connections -> {
            JsonObject connection = connections.has(connectionId) ? connections.getAsJsonObject(connectionId) : null;
            if (connection == null) {
                return;
            }
            if (folder == null || folder.isBlank()) {
                connection.remove("folder");
            } else {
                connection.addProperty("folder", folder);
            }
        });
    }

    public void setConnectionPinned(String connectionId, boolean pinned) {
        modifyConnections(connections -> {
            JsonObject connection = connections.has(connectionId) ? connections.getAsJsonObject(connectionId) : null;
            if (connection == null) {
                return;
            }
            if (pinned) {
                connection.addProperty("pinned", true);
            } else {
                connection.remove("pinned");
            }
        });
    }

    /** Renames a folder on every connection in it, or ungroups them when {@code newName} is null. */
    public void renameFolder(String oldName, String newName) {
        modifyConnections(connections -> {
            for (Map.Entry<String, JsonElement> entry : connections.entrySet()) {
                JsonObject connection = entry.getValue().getAsJsonObject();
                if (connection.has("folder") && oldName.equals(connection.get("folder").getAsString())) {
                    if (newName == null) {
                        connection.remove("folder");
                    } else {
                        connection.addProperty("folder", newName);
                    }
                }
            }
        });
    }

    public String cloneConnection(String connectionId, String newName) {
        String newId = UUID.randomUUID().toString();

        JsonObject originalConnection = getConnection(connectionId);

        if (originalConnection != null) {
            String password = null;
            if (originalConnection.has("password") && !originalConnection.get("password").isJsonNull()) {
                password = originalConnection.get("password").getAsString();
                originalConnection.remove("password");
            }

            String sshSecret = originalConnection.has("sshPassword") ? originalConnection.get("sshPassword").getAsString() : null;
            originalConnection.remove("sshPassword");

            modifyConnections(connections -> {
                JsonObject newConnection = originalConnection.deepCopy();
                newConnection.addProperty("connectionName", newName);
                connections.add(newId, newConnection);
            });

            if (password != null && !password.isEmpty()) {
                vault.store(newId, password);
            }
            if (sshSecret != null && !sshSecret.isEmpty()) {
                vault.store(sshKey(newId), sshSecret);
            }
        }

        return newId;
    }

    public synchronized boolean deleteConnection(String connectionId) {
        try {
            JsonObject connections = readConnections();
            boolean saved = connections.has(connectionId);
            if (saved) {
                connections.remove(connectionId);
                writeConnections(connections);
            }
            // after the file: a delete that fails must not leave a connection without its password
            vault.forget(connectionId);
            vault.forget(sshKey(connectionId));
            if (saved) {
                return true;
            }

            log.warn("Connection ID not found: {}", connectionId);
            return false;
        } catch (IOException e) {
            log.error("Error deleting connection", e);
            return false;
        }
    }
}
