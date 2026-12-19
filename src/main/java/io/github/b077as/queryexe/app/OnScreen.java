package io.github.b077as.queryexe.app;

import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import io.github.b077as.jolt.Application;
import io.github.b077as.jolt.WebWindow;
import io.github.b077as.jpack.Jpack;
import lombok.extern.slf4j.Slf4j;

/**
 * Shows the main window and tells the jpack stub that it is on screen. Nothing waits for this since the launcher was removed;
 * it is kept because older installs still start the client through their launcher ({@code Jpack.startNow}), which stays open
 * until it hears this, so there is no moment with nothing on screen between the two.
 *
 * <p>Said once per run. Without a stub (IDE, {@code java -jar}) only the window is shown. With a stub older than the jpack
 * library, saying it does nothing.
 */
@Slf4j
public final class OnScreen {

    private static final AtomicBoolean SAID = new AtomicBoolean();

    private OnScreen() {
    }

    public static void show(Application app, WebWindow window) {
        // Showing brings the window to the front, which is wanted when it first appears and never again: the fallback timer
        // and a reloaded page must not pull it over whatever the user switched to since. While the window shows its placeholder
        // it counts as not visible, so this is also what puts the page in the placeholder's place.
        if (!window.isVisible()) {
            window.show();
        }
        announce(app);
    }

    /**
     * Tells the stub that the window is on screen without showing it: for a window that already shows its placeholder (Jolt draws it
     * the moment the window is created), so an old launcher hands over to the skeleton instead of waiting for the page. UI thread.
     */
    public static void announce(Application app) {
        if (!Jpack.isAvailable() || !SAID.compareAndSet(false, true)) {
            return;
        }
        // Queued on the UI thread after show() (or the window's creation), so it is painted before an old launcher hears of it and closes.
        app.dispatch(() -> Thread.ofVirtual().name("jpack-shown").start(OnScreen::tellTheStub));
    }

    private static void tellTheStub() {
        try (Jpack jpack = Jpack.connect()) {
            jpack.notifyShown().get(5, TimeUnit.SECONDS);
        } catch (Exception e) {
            // An old launcher closes on its own after a while; nothing the user needs to see.
            log.warn("Could not tell the jpack stub that the window is on screen: {}", e.toString());
        }
    }
}
