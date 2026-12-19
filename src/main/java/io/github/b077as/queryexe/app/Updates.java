package io.github.b077as.queryexe.app;

import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.BiConsumer;

import com.google.gson.JsonObject;

import io.github.b077as.jpack.Jpack;
import io.github.b077as.jpack.UpdateCheck;
import io.github.b077as.queryexe.store.AppSettings;
import lombok.extern.slf4j.Slf4j;

/**
 * Updating the installed copy through the jpack stub that started it. Nothing here runs by itself: the page asks (a quiet check a
 * while after start-up, "Check for updates" in the settings), the user decides to download, and the files are swapped in by the
 * stub once the program has exited ({@link #restartAfterExit()}).
 *
 * <p>One connection to the stub is kept for the whole run. Progress and "a release is ready" reach the page as events
 * ({@code update.progress}, {@code update.ready}).
 */
@Slf4j
public final class Updates {

    private static final Updates INSTANCE = new Updates();
    private static final String SETTING = "update";
    /** A quiet check is skipped when the last one is younger than this. */
    private static final long AUTO_EVERY_MS = TimeUnit.HOURS.toMillis(12);

    private volatile BiConsumer<String, Object> events = (name, data) -> { };
    private Jpack jpack;
    private volatile String ready;

    private Updates() {
    }

    public static Updates get() {
        return INSTANCE;
    }

    /** Where progress and readiness are pushed to: the current page. */
    public void sendEventsTo(BiConsumer<String, Object> events) {
        this.events = events;
    }

    public Map<String, Object> status() {
        if (!Jpack.isAvailable()) {
            return Map.of("supported", false, "reason", "Updates are for the installed copy. This one was started from a build folder.");
        }
        try {
            Jpack j = connection();
            if (!j.canUpdate()) {
                return Map.of("supported", false, "version", j.appVersion(),
                        "reason", "This copy cannot update itself: its folder is read-only, or it has no update address.");
            }
            String downloaded = j.downloadedVersion().orElse(ready);
            return Map.of("supported", true, "version", j.appVersion(), "lastChecked", lastChecked(),
                    "downloaded", downloaded == null ? "" : downloaded);
        } catch (RuntimeException e) {
            log.warn("The jpack stub did not answer: {}", e.toString());
            return Map.of("supported", false, "reason", "The update service did not answer.");
        }
    }

    /**
     * Asks whether a newer release is published. A quiet check ({@code auto}) is skipped when one was made lately, so opening the
     * app several times a day asks the server once.
     */
    public Map<String, Object> check(boolean auto) {
        Jpack j = usable();
        if (auto && System.currentTimeMillis() - lastChecked() < AUTO_EVERY_MS) {
            return Map.of("skipped", true);
        }
        try {
            UpdateCheck result = j.check().get(30, TimeUnit.SECONDS);
            JsonObject stored = new JsonObject();
            stored.addProperty("lastChecked", System.currentTimeMillis());
            AppSettings.get().setRaw(SETTING, stored);
            log.info("Update check: installed {}, latest {} (available={})", j.appVersion(), result.version(), result.available());
            return Map.of("skipped", false, "available", result.available(), "version", String.valueOf(result.version()),
                    "size", result.downloadSize(), "downloaded", result.downloaded());
        } catch (Exception e) {
            throw failure("Could not check for updates", e);
        }
    }

    /** Downloads and verifies the newest release. Blocks until done; progress is pushed as {@code update.progress}. */
    public Map<String, Object> download() {
        Jpack j = usable();
        try {
            Optional<String> version = j.download((received, total) -> events.accept("update.progress", Map.of("received", received, "total", total)))
                    .get(60, TimeUnit.MINUTES);
            version.ifPresent(v -> ready = v);
            return Map.of("version", version.orElse(""));
        } catch (Exception e) {
            throw failure("The update could not be downloaded", e);
        }
    }

    /** Tells the stub to start this program again, with the downloaded release swapped in, once it has exited. */
    public void restartAfterExit() {
        usable().restartAfterExit();
    }

    private long lastChecked() {
        var stored = AppSettings.get().getRaw(SETTING);
        return stored != null && stored.isJsonObject() && stored.getAsJsonObject().has("lastChecked")
                ? stored.getAsJsonObject().get("lastChecked").getAsLong() : 0L;
    }

    private Jpack usable() {
        if (!Jpack.isAvailable()) {
            throw new IllegalStateException("Updates are for the installed copy. This one was started from a build folder.");
        }
        Jpack j = connection();
        if (!j.canUpdate()) {
            throw new IllegalStateException("This copy cannot update itself: its folder is read-only, or it has no update address.");
        }
        return j;
    }

    private synchronized Jpack connection() {
        if (jpack == null) {
            jpack = Jpack.connect();
            jpack.onReady(version -> {
                ready = version;
                events.accept("update.ready", Map.of("version", version));
            });
        }
        return jpack;
    }

    private IllegalStateException failure(String what, Exception e) {
        Throwable cause = e instanceof ExecutionException && e.getCause() != null ? e.getCause() : e;
        if (e instanceof InterruptedException) {
            Thread.currentThread().interrupt();
        }
        log.warn("{}: {}", what, cause.toString());
        String why = cause instanceof TimeoutException ? "the update server did not answer" : String.valueOf(cause.getMessage());
        return new IllegalStateException(what + ": " + why, e);
    }
}
