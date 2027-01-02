package io.github.papilion.musedive.phone;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.PixelFormat;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.provider.Settings;
import android.view.Gravity;
import android.view.View;
import android.view.WindowManager;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Shows where the hands just landed: a short-lived ring at a tap, a line with
 * its two ends for a swipe. Remote operation was invisible on the phone - the
 * screen changed and nothing said what had been pressed - and a person
 * watching their own phone being driven should be able to follow it.
 *
 * <p>Display only, and it must stay that way:
 *
 * <ul>
 *   <li>{@code FLAG_NOT_TOUCHABLE | FLAG_NOT_FOCUSABLE}, so no tap - the
 *       user's or an injected accessibility gesture - can land on it, and it
 *       takes no keys. The window alpha is also kept at 0.79: since Android
 *       12 a touch passing through another app's window more opaque than 0.8
 *       is dropped as untrusted, and the user's own finger must not be eaten
 *       for the few hundred milliseconds a ring is up.
 *   <li>One window at a time; a new gesture replaces the old ring rather than
 *       stacking windows. It removes itself when its life runs out
 *       ({@link #lifeMs}: the gesture plus a tail, at least 400 ms), and
 *       {@link #clearNow()} takes it down synchronously before a screenshot,
 *       so a ring is never in the picture Muse reads back. A show still
 *       queued on the main thread is cancelled by the same clear, by
 *       generation, so it cannot pop up mid-capture either.
 *   <li>Nothing here waits on the command thread. Showing is one post to the
 *       main thread - the setting and permission checks happen there too -
 *       so a settle or a plan step is never slower for being watched. The
 *       only synchronous path is the pre-screenshot clear, and only when a
 *       ring is actually up.
 *   <li>No "display over other apps" permission, or the setting off, and it
 *       is silently skipped: the gesture itself has already been decided and
 *       goes ahead either way. This is a courtesy light, not a gate.
 * </ul>
 *
 * <p>Coordinates are display pixels, as everywhere in this package.
 * {@code FLAG_LAYOUT_IN_SCREEN | FLAG_LAYOUT_NO_LIMITS} keeps the window's
 * origin at the display's corner and lets a ring centred on an edge tap hang
 * off the edge instead of being clamped inwards off its point.
 */
public final class TouchIndicator {

    private static final String PREFS = "settings";       // PilotService's file
    private static final String PREF = "touch_indicator_enabled";

    static final long MIN_LIFE_MS = 400;
    static final long TAIL_MS = 300;
    static final long MAX_LIFE_MS = 2600;   // a 2 s long press plus its tail, rounded
    private static final long EXPAND_MS = 350;
    private static final int PAD_DP = 44;   // room for the grown ring and its stroke
    private static final int ORANGE = 0xFFFF5B14;   // Ui.ORANGE, the app's one accent

    // Lazy, not a static initializer: the arithmetic below is unit-tested on
    // a plain JVM, where Looper is a stub that throws.
    private static Handler main;

    private static synchronized Handler main() {
        if (main == null) main = new Handler(Looper.getMainLooper());
        return main;
    }

    /** Bumped by {@link #clearNow()} so a queued show cannot outlive it. */
    private static final AtomicInteger GENERATION = new AtomicInteger();
    /** Main thread only, except the null check in clearNow. */
    private static volatile View current;
    private static WindowManager windows;
    private static Runnable expiry;

    private TouchIndicator() { }

    // ---------------------------------------------------------------- setting

    /** On unless the user turned it off in the app (checklist 06). */
    public static boolean enabled(Context ctx) {
        return ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .getBoolean(PREF, true);
    }

    public static void setEnabled(Context ctx, boolean on) {
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
                .putBoolean(PREF, on).apply();
        if (!on) clearNow();
    }

    // ------------------------------------------------------------------ show

    /** A tap, double tap or long press at one point. Never blocks the caller. */
    static void point(Context ctx, int x, int y, long gestureMs, boolean doubleTap) {
        show(ctx, x, y, x, y, gestureMs, doubleTap, false);
    }

    /** A swipe or scroll: the path, its start and its end. Never blocks. */
    static void path(Context ctx, int fromX, int fromY, int toX, int toY, long gestureMs) {
        show(ctx, fromX, fromY, toX, toY, gestureMs, false, true);
    }

    private static void show(Context ctx, int x1, int y1, int x2, int y2,
                             long gestureMs, boolean doubleTap, boolean isPath) {
        Context app = ctx.getApplicationContext();
        int generation = GENERATION.get();
        main().post(() -> {
            if (generation != GENERATION.get()) return;   // cleared before it ran
            if (!enabled(app) || !Settings.canDrawOverlays(app)) return;
            remove();
            float density = app.getResources().getDisplayMetrics().density;
            int pad = Math.round(PAD_DP * density);
            int[] w = windowBounds(x1, y1, x2, y2, pad);
            Ring view = new Ring(app, x1 - w[0], y1 - w[1], x2 - w[0], y2 - w[1],
                    gestureMs, lifeMs(gestureMs), doubleTap, isPath, density);
            WindowManager.LayoutParams params = new WindowManager.LayoutParams(w[2], w[3],
                    WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                    WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                            | WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
                            | WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN
                            | WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
                    PixelFormat.TRANSLUCENT);
            params.gravity = Gravity.TOP | Gravity.START;
            params.x = w[0];
            params.y = w[1];
            params.alpha = 0.79f;   // under Android 12's untrusted-touch ceiling
            params.setTitle("MuseDive touch");
            windows = (WindowManager) app.getSystemService(Context.WINDOW_SERVICE);
            if (windows == null) return;
            try {
                windows.addView(view, params);
            } catch (RuntimeException e) {
                // Permission revoked between the check and the add, or a window
                // limit. The gesture is not this class's to fail.
                return;
            }
            current = view;
            if (generation != GENERATION.get()) { remove(); return; }   // cleared mid-add
            expiry = () -> { if (current == view) remove(); };
            main().postDelayed(expiry, lifeMs(gestureMs));
        });
    }

    /** Main thread only. */
    private static void remove() {
        if (expiry != null) main().removeCallbacks(expiry);
        expiry = null;
        View view = current;
        current = null;
        if (view == null || windows == null) return;
        try {
            windows.removeViewImmediate(view);
        } catch (RuntimeException ignored) {
            // Already gone (system tore the window down). Nothing to undo.
        }
    }

    /**
     * Down now, before a screenshot: queued shows are cancelled and a ring
     * that is up is removed on the main thread and waited for, plus two
     * frames for the compositor to drop the surface. That wait happens only
     * when a ring was actually showing - the usual screenshot, a model round
     * trip after the tap, pays nothing.
     */
    static void clearNow() {
        GENERATION.incrementAndGet();
        if (current == null) return;
        if (Looper.myLooper() == Looper.getMainLooper()) {
            remove();
            return;
        }
        CountDownLatch done = new CountDownLatch(1);
        main().post(() -> { remove(); done.countDown(); });
        try {
            if (done.await(500, TimeUnit.MILLISECONDS)) Thread.sleep(34);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    // ------------------------------------------------------------ arithmetic

    /** The gesture, a tail to be seen by, never a blink and never furniture. */
    static long lifeMs(long gestureMs) {
        return Math.max(MIN_LIFE_MS, Math.min(MAX_LIFE_MS, gestureMs + TAIL_MS));
    }

    /** Window {x, y, width, height} holding both points and the ring around them. */
    static int[] windowBounds(int x1, int y1, int x2, int y2, int pad) {
        int left = Math.min(x1, x2) - pad;
        int top = Math.min(y1, y2) - pad;
        return new int[] { left, top,
                Math.abs(x2 - x1) + 2 * pad, Math.abs(y2 - y1) + 2 * pad };
    }

    /** Ring growth, 0..1, eased out and then held - a long press keeps its ring. */
    static float expansion(long elapsedMs) {
        float t = Math.max(0f, Math.min(1f, elapsedMs / (float) EXPAND_MS));
        return 1f - (1f - t) * (1f - t);
    }

    /** Full for most of the life, gone by the end of it, so removal is not a pop. */
    static int alphaAt(long elapsedMs, long lifeMs) {
        if (lifeMs <= 0 || elapsedMs >= lifeMs) return 0;
        long fadeFrom = lifeMs * 3 / 5;
        if (elapsedMs <= fadeFrom) return 255;
        return (int) (255 * (lifeMs - elapsedMs) / (lifeMs - fadeFrom));
    }

    /**
     * Where an accessibility scroll is drawn. ACTION_SCROLL_FORWARD has no
     * finger, so the path is the one the swipe fallback would have taken,
     * inside the scrollable control's on-screen bounds instead of the whole
     * display. Null when there is nothing sensible to draw. The control's
     * axis is not exposed, so a horizontal pager scrolled this way still gets
     * a vertical line; the largest scrollable on a phone screen is the list,
     * and the line is a hint, not a claim.
     */
    static int[] scrollPath(int left, int top, int right, int bottom,
                            boolean down, int screenWidth, int screenHeight) {
        left = Math.max(0, left);
        top = Math.max(0, top);
        right = Math.min(screenWidth, right);
        bottom = Math.min(screenHeight, bottom);
        if (right - left < 40 || bottom - top < 80) return null;
        int x = (left + right) / 2;
        int low = top + (bottom - top) * 68 / 100;
        int high = top + (bottom - top) * 32 / 100;
        return down ? new int[] { x, low, x, high } : new int[] { x, high, x, low };
    }

    // ---------------------------------------------------------------- drawing

    private static final class Ring extends View {
        private final int x1, y1, x2, y2;
        private final long gestureMs, lifeMs, startedAt;
        private final boolean doubleTap, isPath;
        private final float density;
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);

        Ring(Context ctx, int x1, int y1, int x2, int y2, long gestureMs, long lifeMs,
             boolean doubleTap, boolean isPath, float density) {
            super(ctx);
            this.x1 = x1; this.y1 = y1; this.x2 = x2; this.y2 = y2;
            this.gestureMs = gestureMs; this.lifeMs = lifeMs;
            this.doubleTap = doubleTap; this.isPath = isPath;
            this.density = density;
            this.startedAt = SystemClock.uptimeMillis();
            paint.setStrokeCap(Paint.Cap.ROUND);
            // Not in the tree Muse reads: the ring must not change a snapshot
            // fingerprint and hold a settle open, let alone be read as content.
            setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_NO);
        }

        private float dp(float v) { return v * density; }

        /** Orange on a white underlay, so it reads on light and dark alike. */
        private void stroke(Canvas c, int alpha, float widthDp, Runnable shape) {
            paint.setStyle(Paint.Style.STROKE);
            paint.setColor(0xFFFFFFFF);
            paint.setAlpha(alpha);
            paint.setStrokeWidth(dp(widthDp + 2.5f));
            shape.run();
            paint.setColor(ORANGE);
            paint.setAlpha(alpha);
            paint.setStrokeWidth(dp(widthDp));
            shape.run();
        }

        private void dot(Canvas c, float x, float y, float radiusDp, int alpha) {
            paint.setStyle(Paint.Style.FILL);
            paint.setColor(0xFFFFFFFF);
            paint.setAlpha(alpha);
            c.drawCircle(x, y, dp(radiusDp + 1.5f), paint);
            paint.setColor(ORANGE);
            paint.setAlpha(alpha);
            c.drawCircle(x, y, dp(radiusDp), paint);
        }

        private void ring(Canvas c, float x, float y, long elapsed, int alpha) {
            if (elapsed < 0 || alpha <= 0) return;
            float radius = dp(10 + 24 * expansion(elapsed));
            stroke(c, alpha, 3f, () -> c.drawCircle(x, y, radius, paint));
        }

        @Override protected void onDraw(Canvas c) {
            long elapsed = SystemClock.uptimeMillis() - startedAt;
            int alpha = alphaAt(elapsed, lifeMs);
            if (alpha > 0) {
                if (isPath) {
                    stroke(c, alpha, 3f, () -> c.drawLine(x1, y1, x2, y2, paint));
                    // Hollow start, ringed end, and the finger itself while it
                    // is still travelling.
                    stroke(c, alpha, 2.5f, () -> c.drawCircle(x1, y1, dp(7), paint));
                    ring(c, x2, y2, elapsed, alpha);
                    float t = gestureMs <= 0 ? 1f
                            : Math.max(0f, Math.min(1f, elapsed / (float) gestureMs));
                    dot(c, x1 + (x2 - x1) * t, y1 + (y2 - y1) * t, 7, alpha);
                } else {
                    ring(c, x1, y1, elapsed, alpha);
                    // The second tap of a double lands about 160 ms in
                    // (60 ms tap, 100 ms gap); its ring says so.
                    if (doubleTap) ring(c, x1, y1, elapsed - 160, alpha);
                    dot(c, x1, y1, 7, alpha);
                }
            }
            if (elapsed < lifeMs) postInvalidateOnAnimation();
        }
    }
}
