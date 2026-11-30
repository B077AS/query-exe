package io.github.b077as.queryexe.api;

import java.util.Map;

import com.google.gson.JsonObject;
import io.github.b077as.jolt.Rpc;
import io.github.b077as.queryexe.Launcher;
import io.github.b077as.queryexe.store.TabStore;

/** Remembering the open query tabs. The page decides when to save; see {@code frontend/src/drafts.ts}. */
class TabsApi {

    /** One for every window, so a window made again cannot write while the earlier one still does. */
    private static final TabStore STORE = new TabStore(Launcher.getDataDirectory().resolve("tabs.json"));

    void register(Rpc rpc) {
        rpc.on("tabs.load", JsonObject.class, p -> STORE.load());
        rpc.on("tabs.save", TabStore.Tabs.class, tabs -> {
            STORE.save(tabs);
            return Map.of("ok", true);
        });
    }
}
