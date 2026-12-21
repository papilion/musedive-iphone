package io.github.papilion.musedive.core;

import java.util.function.Supplier;

/**
 * The user's arm switch. Nothing runs on the phone until the user arms it; stopping blocks at once.
 *
 * <p>The in-app plan/click tests are the one exception: the user pressed the button on this phone,
 * so {@link #runLocally} authorizes that single call on its own thread only. Commands arriving
 * over the Muse connection run on other threads and stay blocked while disarmed, and pressing
 * Stop (any {@code setArmed(false)}) cancels a local test in flight too.
 */
public final class AppState {
    public static volatile boolean armed = false;
    public static volatile String lastCommand = "";
    private static volatile long stopGeneration = 0;
    private static final ThreadLocal<Long> LOCAL = new ThreadLocal<>();

    private AppState() {}

    public static boolean isArmed() {
        if (armed) return true;
        Long local = LOCAL.get();
        return local != null && local == stopGeneration;
    }

    /** Whether this thread is a test the user pressed in the app, not a remote command. */
    public static boolean isLocalTest() {
        Long local = LOCAL.get();
        return local != null && local == stopGeneration;
    }

    public static void setArmed(boolean value) {
        armed = value;
        if (!value) stopGeneration++;
    }

    /** Runs one user-pressed in-app test with thread-local authorization. */
    public static <T> T runLocally(Supplier<T> body) {
        Long previous = LOCAL.get();
        LOCAL.set(stopGeneration);
        try {
            return body.get();
        } finally {
            if (previous == null) LOCAL.remove();
            else LOCAL.set(previous);
        }
    }
}
