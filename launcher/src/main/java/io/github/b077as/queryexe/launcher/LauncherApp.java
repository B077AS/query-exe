package io.github.b077as.queryexe.launcher;

import com.google.gson.Gson;
import com.google.gson.JsonObject;
import io.github.b077as.jolt.AppOptions;
import io.github.b077as.jolt.Application;
import io.github.b077as.jolt.ColorScheme;
import io.github.b077as.jolt.TaskbarProgress;
import io.github.b077as.jolt.WebWindow;
import io.github.b077as.jolt.WindowOptions;
import lombok.extern.slf4j.Slf4j;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * The launcher window: a small frameless Jolt window whose page ({@code launcher.html}, a compact card) shows the logo, what
 * is happening, the version change and a progress bar. Java owns the update ({@link UpdateManager}); the page
 * only draws what it is told. The download also shows on the taskbar button (Windows; best effort on Linux).
 *
 * <p>The update check starts the moment the launcher runs, and the window (with its web view) is only created when there is something
 * to show: an update to download, an error, or an update check that takes longer than {@link #SLOW_CHECK_AFTER} (so a slow network
 * never leaves the user looking at nothing). With nothing to download, the launcher is a JVM and one request to GitHub: QueryExe
 * opens as if there were no launcher. A window that is created stays hidden until its page says {@code ready}; the page is then sent
 * the latest state of everything (see {@link #replay()}) and shown. An update waits for that before it downloads, so the user sees it
 * from 0% (see {@link #onUpdate}).
 *
 * <p>Messages are JSON strings. Java to page: {@code {type:"phase", phase}}, {@code installed}, {@code update}, {@code progress},
 * {@code note}, {@code error}. Page to Java: {@code ready} (the page is in place), {@code retry}, {@code quit}.
 */
@Slf4j
final class LauncherApp implements UpdateManager.Listener {

    /** The client's own id: on Wayland the same app id (the compositor groups the two windows). */
    private static final String APP_ID = "com.queryexe.app";
    private static final int WIDTH = 400;
    private static final int HEIGHT = 140;
    /** Show "Checking for updates" if the check has not finished by then. */
    private static final Duration SLOW_CHECK_AFTER = Duration.ofMillis(2500);
    /** The longest an update waits for the window's page before downloading anyway (a page that never loads must not stop it). */
    private static final Duration PAGE_WAIT = Duration.ofSeconds(5);
    private static final Gson GSON = new Gson();

    private final Application app;
    private final boolean demo;
    private final Appearance look;
    /** Null until there is something to show (see {@link #reveal()}). */
    private volatile WebWindow window;
    /** What the taskbar button should show; kept while there is no window and applied when it is created. */
    private volatile TaskbarProgress taskbar = TaskbarProgress.none();
    /** The window is on screen, or being created (it is only shown for an update, an error or a slow check). */
    private final AtomicBoolean visible = new AtomicBoolean();
    /** Counted down when the window's page first says it is ready. */
    private final CountDownLatch pageReady = new CountDownLatch(1);
    /** The check is over and QueryExe is being started: a slow start is the app's to show, not the launcher's. */
    private volatile boolean launching;
    /** The latest message of each type, oldest first: enough to draw the same state again on a page that was reloaded. */
    private final Map<String, String> latest = new LinkedHashMap<>();
    /** The last whole percent shown on the taskbar, so a fast download does not call the shell for every chunk. */
    private int taskbarPercent = -1;
    private double lastFraction;

    private LauncherApp(Application app, boolean demo, Appearance look) {
        this.app = app;
        this.demo = demo;
        this.look = look;
    }

    static void run(boolean demo) {
        // The folder the client uses too (APPDATA/QueryExe, or -Dqueryexe.data=<folder>): the saved theme is read from it.
        Appearance look = Appearance.read(Boot.appDataDirectory().resolve("config"));
        // The launcher's own web view data sits in a folder of its own, so it never shares a WebView2 profile with a running client.
        // Keeps DLLs other programs inject (audio effects, overlays) out of the process (Windows; no-op elsewhere).
        AppOptions options = AppOptions.of(APP_ID).withQuietNativeLogs(true)
                .withRefuseInjectedCode(true)
                .withDataDirectory(Boot.appDataDirectory().resolve("launcher-webview"));
        Application app = Application.create(options);
        LauncherApp launcher = new LauncherApp(app, demo, look);
        try {
            app.run(launcher::start);
        } finally {
            app.close();
        }
        // The stub waits for this process to end before it swaps files in: leave at once, whatever threads are still around.
        System.exit(0);
    }

    /** UI thread. Starts the update at once; the window waits until there is something to show. */
    private void start() {
        startFlow();
        Thread.ofVirtual().start(() -> {
            try {
                Thread.sleep(SLOW_CHECK_AFTER);
            } catch (InterruptedException e) {
                return;
            }
            if (!launching) {
                reveal();
            }
        });
    }

    /** UI thread. Creates the window, hidden: it is shown when its page says {@code ready} (see {@link #fromPage}). */
    private void createWindow() {
        WindowOptions options = WindowOptions.defaults()
                .withTitle("QueryExe")
                .withSize(WIDTH, HEIGHT)
                .withResizable(false) // a fixed-size window: no invisible resize edges (Jolt 0.4.2)
                .withFrameless(true)
                .withCentered(true)
                .withVisible(false)
                .withIcon(readResource("/icon.ico"))
                .withTitleBarScheme("dark".equals(look.getScheme()) ? ColorScheme.DARK : ColorScheme.LIGHT)
                .withBackgroundColor(look.getBackground());
        WebWindow created = app.createWindow(options);

        String[] accent = look.accentColours();
        Map<String, Object> boot = new LinkedHashMap<>();
        boot.put("scheme", look.getScheme());
        boot.put("accent", accent[0]);
        boot.put("accentDark", accent[1]);
        boot.put("onAccent", accent[2]);
        boot.put("onAccentDark", accent[3]);
        created.addInitScript("window.__LAUNCHER__ = " + GSON.toJson(boot) + ";");
        created.onMessage(this::fromPage);
        // A page that crashes is loaded again and told where things stand (see ready); the update itself never stops.
        created.setReloadOnCrash(true);
        created.onCrash(event -> log.warn("The page crashed: {} (reloading: {})", event.reason(), event.reloading()));
        // The update goes on without a page (it waits at most PAGE_WAIT); the window then stays hidden.
        created.onLoadFailed(failure -> log.error("The page failed to load: {}", failure));
        // Set before the page loads: its "ready" can arrive while loadHtml is still running (fromPage needs the window to show it).
        window = created;
        created.setTaskbarProgress(taskbar); // what the flow reported while there was no window
        created.loadHtml(new String(readResource("/launcher.html"), StandardCharsets.UTF_8));
    }

    // ------------------------------------------------------------------------------------ page to Java

    private void fromPage(String message) {
        switch (message) {
            case "ready" -> {
                log.debug("Page ready {} ms after the JVM started", System.currentTimeMillis() - Boot.STARTED);
                // The page (new, or loaded again after a crash) is told where things stand, then shown.
                replay();
                WebWindow w = window;
                if (w != null) {
                    w.show();
                }
                pageReady.countDown();
            }
            case "retry" -> startFlow();
            case "quit" -> app.dispatch(app::quit);
            default -> log.debug("Ignored a message from the page: {}", message);
        }
    }

    private void startFlow() {
        taskbarPercent = -1;
        setTaskbar(TaskbarProgress.none());
        UpdateManager manager = new UpdateManager(this);
        Thread.ofVirtual().name("update-flow").start(demo ? manager::runDemo : manager::run);
    }

    // ------------------------------------------------------------------------------------ Java to page (UpdateManager.Listener)

    @Override
    public void onInstalled(String version) {
        send("installed", Map.of("version", version));
    }

    @Override
    public void onPhase(Phase phase) {
        if (phase == Phase.STARTING) {
            launching = true;
        } else if (phase == Phase.CHECKING) {
            launching = false;
        }
        switch (phase) {
            case DOWNLOADING -> setTaskbar(TaskbarProgress.normal(0));
            case INSTALLING -> setTaskbar(TaskbarProgress.indeterminate());
            default -> setTaskbar(TaskbarProgress.none());
        }
        send("phase", Map.of("phase", phase.name().toLowerCase(java.util.Locale.ROOT)));
    }

    @Override
    public void onUpdate(String current, String latest, long bytes) {
        send("update", Map.of("current", current, "latest", latest, "bytes", bytes));
        reveal();
        // Called on the update thread just before the download: hold it until the window is on screen, so the user sees it from 0%.
        try {
            if (!pageReady.await(PAGE_WAIT.toMillis(), TimeUnit.MILLISECONDS)) {
                log.warn("The launcher page was not ready after {} ms; downloading anyway", PAGE_WAIT.toMillis());
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    @Override
    public void onProgress(long received, long total) {
        lastFraction = total > 0 ? Math.min(1, (double) received / total) : 0;
        int percent = (int) (lastFraction * 100);
        if (percent != taskbarPercent) {
            taskbarPercent = percent;
            setTaskbar(TaskbarProgress.normal(lastFraction));
        }
        send("progress", Map.of("received", received, "total", total));
    }

    @Override
    public void onNote(String message) {
        send("note", Map.of("message", message));
    }

    @Override
    public void onError(String message) {
        reveal();
        setTaskbar(TaskbarProgress.error(Math.max(lastFraction, 0.05)));
        send("error", Map.of("message", message));
    }

    @Override
    public boolean isVisible() {
        return visible.get();
    }

    /** Puts the window on screen, creating it first; any thread. */
    private void reveal() {
        if (visible.compareAndSet(false, true)) {
            app.dispatch(this::createWindow);
        }
    }

    private void setTaskbar(TaskbarProgress progress) {
        taskbar = progress;
        WebWindow w = window;
        if (w != null) {
            w.setTaskbarProgress(progress);
        }
    }

    @Override
    public void onLaunched() {
        app.dispatch(app::quit);
    }

    private synchronized void send(String type, Map<String, ?> fields) {
        JsonObject o = GSON.toJsonTree(fields).getAsJsonObject();
        o.addProperty("type", type);
        String message = o.toString();
        latest.remove(type);
        latest.put(type, message);
        WebWindow w = window;
        if (w != null) {
            w.postMessage(message);
        }
        // with no window yet, the page gets it from replay() once it is ready
    }

    private synchronized void replay() {
        WebWindow w = window;
        if (w != null) {
            latest.values().forEach(w::postMessage);
        }
    }

    private static byte[] readResource(String name) {
        try (InputStream in = LauncherApp.class.getResourceAsStream(name)) {
            if (in == null) {
                throw new IllegalStateException(name + " is missing from the launcher jar");
            }
            return in.readAllBytes();
        } catch (IOException e) {
            throw new IllegalStateException("Could not read " + name, e);
        }
    }
}
