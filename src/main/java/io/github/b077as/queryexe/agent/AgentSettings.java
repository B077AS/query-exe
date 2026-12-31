package io.github.b077as.queryexe.agent;

import com.google.gson.JsonElement;
import com.google.gson.JsonPrimitive;
import io.github.b077as.queryexe.store.AppSettings;

import java.util.ArrayList;
import java.util.List;

/**
 * What the user allows agents: nothing until switched on, and then only the connections picked one by one. Kept in the
 * application's settings rather than in the connections file, so exporting, importing or editing a connection can never share it.
 */
final class AgentSettings {

    /**
     * What agents may do on a connection: nothing, read it, or also ask the user to let a change through. Nothing changes on a
     * connection, whatever its level, without the user pressing a button for it.
     */
    enum Access { OFF, READ, ASK }

    private static final String ENABLED = "agents.enabled";
    /** Every shared connection. The name is older than {@link Access#ASK}; a version without it reads these as read-only. */
    private static final String SHARED = "agents.readOnly";
    private static final String ASKING = "agents.askBeforeChanges";

    boolean enabled() {
        JsonElement value = AppSettings.get().getRaw(ENABLED);
        return value != null && value.isJsonPrimitive() && value.getAsJsonPrimitive().isBoolean() && value.getAsBoolean();
    }

    void setEnabled(boolean enabled) {
        AppSettings.get().setRaw(ENABLED, new JsonPrimitive(enabled));
    }

    List<String> shared() {
        return AppSettings.get().getStringList(SHARED);
    }

    Access access(String connectionId) {
        if (!shared().contains(connectionId)) {
            return Access.OFF;
        }
        return AppSettings.get().getStringList(ASKING).contains(connectionId) ? Access.ASK : Access.READ;
    }

    synchronized void setAccess(String connectionId, Access access) {
        // taken from the list of changes first and added to it last: never in between does it allow more than asked
        list(ASKING, connectionId, false);
        list(SHARED, connectionId, access != Access.OFF);
        list(ASKING, connectionId, access == Access.ASK);
    }

    private static void list(String key, String id, boolean wanted) {
        List<String> ids = new ArrayList<>(AppSettings.get().getStringList(key));
        boolean had = ids.remove(id);
        if (wanted) {
            ids.add(id);
        }
        if (had || wanted) {
            AppSettings.get().setStringList(key, ids);
        }
    }
}
