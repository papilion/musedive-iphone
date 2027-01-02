package io.github.papilion.musedive.app;

import android.accessibilityservice.AccessibilityService;
import android.content.Context;
import android.graphics.Canvas;
import android.graphics.PixelFormat;
import android.graphics.drawable.GradientDrawable;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.util.Log;
import android.view.Gravity;
import android.view.View;
import android.view.WindowManager;
import android.widget.FrameLayout;

import io.github.papilion.musedive.core.Json;

import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;
import java.util.Map;

/**
 * A brief disc at the point Muse is about to tap, so the user can see where
 * the phone is being operated. Shown just before the tap is dispatched,
 * held, then removed; a new tap replaces the old disc.
 *
 * <p>Why this is a clone of the floating bubble's window, measured against
 * four field failures on the S23+ (secure folder): v0.3.3 small
 * application-overlay window, v0.3.4 accessibility overlay, v0.3.5 both
 * layers full-screen, v0.3.6 both layers full-screen with a full-screen
 * flash wash + crosshair + 72 dp disc for 2 s. Every version reported
 * shown / addView ok / draws&gt;0 / alpha=1.0 in diagnostics and none was
 * ever seen by eye. Size and duration are therefore not the problem; the
 * window path is. The one overlay known to composite on that device is
 * {@link OverlayBubble}, so this window now matches it point by point:
 *
 * <ul>
 *   <li><b>Context:</b> the <em>application</em> context. The bubble's
 *       constructor converts to it ({@code ctx.getApplicationContext()})
 *       and PilotService creates it with the app context; the indicator
 *       was added from the accessibility <em>service</em> context, whose
 *       window token / user-profile handling in a secure folder is the
 *       prime suspect.
 *   <li><b>Type:</b> {@code TYPE_APPLICATION_OVERLAY} only (the bubble's
 *       type), not both layers at once. The accessibility overlay remains
 *       only as the no-permission fallback.
 *   <li><b>Geometry:</b> a small fixed-size window (168 dp square centred
 *       on the tap, clamped on screen) with gravity TOP|START and x/y
 *       offsets, like the bubble's 72x84 dp window — not MATCH_PARENT
 *       full-screen.
 *   <li><b>Flags/format:</b> {@code FLAG_NOT_FOCUSABLE |
 *       FLAG_LAYOUT_IN_SCREEN} exactly as the bubble, plus
 *       {@code FLAG_NOT_TOUCHABLE} (the bubble's own touch-through mode,
 *       which stays visible while Muse works) so the disc can never
 *       swallow its own tap; {@code PixelFormat.TRANSLUCENT}; no
 *       windowAnimations/title/alpha params (bubble defaults).
 *   <li><b>Content:</b> a FrameLayout root with child views carrying
 *       drawable backgrounds and elevation, like the bubble's avatar —
 *       no custom onDraw painting, no software layer, no bringToFront,
 *       no alpha animator. Removal is a plain delayed removeView.
 * </ul>
 *
 * <p>Diagnostics record the foreground package at show time and whether
 * it was MuseDive's own screen, so the field check separates the two
 * cases: tap on MuseDive's home vs tap over another app (Settings), with
 * the bubble visible in both as the control. Failure is never fatal —
 * the tap proceeds.
 *
 * <p>v0.3.8: the bubble-clone window was <em>also</em> never seen on
 * MuseDive's own screen, while the bubble itself is visible and the
 * overlay permission is granted. So the disc now draws inside the
 * bubble's own window first ({@link OverlayBubble#showTapIndicator}:
 * resize/move the known-visible window to the tap, disc, restore).
 * The clone window remains only as the fallback for when the bubble
 * is not showing. Diagnostics also record
 * {@code Settings.canDrawOverlays} at attempt time and now, the layer
 * actually used, and when the disc was actually removed — because
 * without the permission this class falls back to the accessibility
 * overlay, whose addView can succeed and record "shown" while no
 * application overlay exists at all.
 */
public final class TapIndicator {

    public static final String TAG = "MuseDiveTap";
    /** How long the disc stays up. No fade: removal is the bubble's hide(). */
    public static final long HOLD_MS = 1600;
    public static final long FADE_MS = 0;
    /** How long show() lets the main thread draw before the tap proceeds. */
    // 25 ms (~2 frames) is enough for the bubble move to post; the
    // 1,600 ms hold keeps it visible after the click. 80 ms was most
    // of TAP's measured 119 ms (v0.3.14).
    private static final long PRE_TAP_MS = 25;
    /** A repeat show at the same point inside this window is the same tap. */
    private static final long DEDUPE_MS = 350;
    /** Window size, bubble-style fixed dp; small ring, avatar-sized. */
    private static final int WINDOW_DP = 76;
    private static final int DISC_DP = 60;

    private static final Handler MAIN = new Handler(Looper.getMainLooper());
    private static View current;
    private static WindowManager currentWindows;
    private static int generation;
    private static int lastX = Integer.MIN_VALUE;
    private static int lastY = Integer.MIN_VALUE;
    private static long lastAtMs;

    // Diagnostics for the most recent attempt.
    private static volatile long diagAtMs;
    private static volatile int diagX;
    private static volatile int diagY;
    private static volatile String diagAttempts = "never shown";
    private static volatile String diagAttached = "";
    private static volatile int diagDraws;
    private static volatile String diagWindow = "";
    private static volatile String diagFront = "";
    private static volatile boolean diagOwnScreen;
    private static volatile String lastResult = "never shown";
    private static volatile boolean diagCanDrawOverlays;
    private static volatile String diagMechanism = "never shown";
    private static volatile String diagLayer = "";
    private static volatile long diagRemovedAtMs;
    private static volatile long diagShownAtMs;

    private TapIndicator() {}

    /** One-line outcome of the most recent show attempt, for the home status. */
    public static String lastResult() {
        return lastResult;
    }

    /**
     * Structured outcome of the most recent attempt, for device.health:
     * when, where, the window type/context tried and whether addView took
     * it (or the exception), attach/draw facts, the window's size and
     * on-screen location, and the foreground package — own_screen separates
     * "over MuseDive itself" from "over another app". No screen content.
     */
    public static Map<String, Object> diagnostics() {
        return diagnostics(null);
    }

    public static Map<String, Object> diagnostics(Context ctx) {
        Map<String, Object> m = Json.obj(
                "result", lastResult,
                "mechanism", diagMechanism,
                "layer", diagLayer,
                "can_draw_overlays_at_attempt", diagCanDrawOverlays,
                "attempts", diagAttempts,
                "attached", diagAttached,
                "draws", diagDraws,
                "window", diagWindow,
                "front_package", diagFront,
                "own_screen", diagOwnScreen,
                "x", diagX,
                "y", diagY,
                "hold_ms", HOLD_MS,
                "fade_ms", FADE_MS);
        if (ctx != null) {
            m.put("can_draw_overlays_now",
                    Settings.canDrawOverlays(ctx.getApplicationContext()));
        }
        if (diagAtMs > 0) {
            m.put("at_ms", diagAtMs);
            m.put("at", new SimpleDateFormat("HH:mm:ss.SSS", Locale.US)
                    .format(new Date(diagAtMs)));
            m.put("age_ms", System.currentTimeMillis() - diagAtMs);
        }
        if (diagRemovedAtMs > 0 && diagShownAtMs > 0) {
            // Actual on-screen span: proves the disc was not removed
            // immediately despite the 1,600 ms hold.
            m.put("removed_age_ms", System.currentTimeMillis() - diagRemovedAtMs);
            m.put("hold_actual_ms", diagRemovedAtMs - diagShownAtMs);
        } else if (diagShownAtMs > 0) {
            m.put("still_up_ms", System.currentTimeMillis() - diagShownAtMs);
        }
        return m;
    }

    public static void show(Context ctx, int x, int y) {
        show(ctx, x, y, null);
    }

    /**
     * Live scroll status (direction badge + ring on the bubble, in
     * place). Unlike the tap disc there is no pre-action wait: the
     * paint is posted to the main thread and the scroll proceeds
     * immediately, so showing it costs the step ~0 ms. Pair with
     * {@link #hideScroll()}.
     */
    public static void showScroll(boolean down) {
        PilotService.showScrollIndicator(down);
    }

    public static void hideScroll() {
        PilotService.hideScrollIndicator();
    }

    /**
     * Show the disc centred on (x, y) display pixels. {@code frontPackage}
     * is the foreground package at tap time, for own/other-app separation
     * in diagnostics. Safe from any thread; from a worker thread it waits
     * {@link #PRE_TAP_MS} after posting so the disc is drawn on the
     * current screen before the caller taps.
     */
    public static void show(Context ctx, int x, int y, String frontPackage) {
        if (ctx == null) return;
        long now = System.currentTimeMillis();
        synchronized (TapIndicator.class) {
            if (x == lastX && y == lastY && now - lastAtMs < DEDUPE_MS) return;
            lastX = x;
            lastY = y;
            lastAtMs = now;
        }
        diagAtMs = now;
        diagX = x;
        diagY = y;
        diagFront = frontPackage == null ? "" : frontPackage;
        diagOwnScreen = frontPackage != null && frontPackage.equals(ctx.getPackageName());
        MAIN.post(() -> showNow(ctx, x, y));
        if (Looper.myLooper() != Looper.getMainLooper()) {
            try {
                Thread.sleep(PRE_TAP_MS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
    }

    private static void showNow(Context ctx, int x, int y) {
        try {
            showNowInner(ctx, x, y);
        } catch (Throwable e) {
            // Main thread: an escaping exception here kills the process
            // (and the gadget connection with it). Record, never throw.
            diagAttempts = "exception: " + e;
            diagMechanism = "exception";
            lastResult = "not shown at " + x + "," + y + " exception=" + e;
            Log.w(TAG, lastResult);
        }
    }

    private static void showNowInner(Context ctx, int x, int y) {
        hideNow();
        int gen = ++generation;
        diagDraws = 0;
        diagAttached = "";
        diagWindow = "";
        diagRemovedAtMs = 0;
        diagShownAtMs = 0;
        Context app = ctx.getApplicationContext();
        diagCanDrawOverlays = Settings.canDrawOverlays(app);
        // First choice (v0.3.8): draw inside the bubble's own window —
        // the one overlay proven visible on this device. A separate
        // window, even a point-by-point clone of the bubble's params,
        // was never seen in four versions.
        String bubbleAttempt = PilotService.showTapIndicatorInBubble(x, y, HOLD_MS, () -> {
            if (gen == generation) diagRemovedAtMs = System.currentTimeMillis();
        });
        boolean shown;
        String attempt;
        if (bubbleAttempt.endsWith(" ok")) {
            shown = true;
            attempt = bubbleAttempt;
            diagMechanism = "bubble-window";
            diagLayer = "application (bubble window)";
            diagAttached = "bubble";
            diagDraws = 0; // disc is a child view; its draw is not counted
            diagWindow = bubbleAttempt;
        } else if (diagCanDrawOverlays) {
            // Bubble not showing: own window, bubble-clone params, app
            // context (the bubble's context, not the caller's).
            attempt = "bubble-window unavailable (" + bubbleAttempt + "); "
                    + tryShow(app, x, y,
                            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY, gen);
            shown = attempt.endsWith("addView ok");
            diagMechanism = "bubble-clone";
            diagLayer = "application";
        } else if (ctx instanceof AccessibilityService) {
            // No overlay permission: an application overlay cannot be
            // added at all. The accessibility overlay can still succeed
            // and must not be recorded as if the permission existed.
            attempt = "bubble-window unavailable (" + bubbleAttempt + "); "
                    + "application-overlay skipped (canDrawOverlays=false); "
                    + tryShow(ctx, x, y,
                            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY, gen);
            shown = attempt.endsWith("addView ok");
            diagMechanism = "accessibility-fallback";
            diagLayer = "accessibility";
        } else {
            attempt = "bubble-window unavailable (" + bubbleAttempt + "); "
                    + "no overlay permission and caller is not the service";
            shown = false;
            diagMechanism = "none";
            diagLayer = "";
        }
        diagAttempts = attempt;
        if (shown) diagShownAtMs = System.currentTimeMillis();
        lastResult = (shown ? "shown" : "not shown") + " at " + x + "," + y
                + " mechanism=" + diagMechanism
                + " canDrawOverlays=" + diagCanDrawOverlays
                + " front=" + (diagFront.isEmpty() ? "-" : diagFront)
                + " own=" + diagOwnScreen + " (" + attempt + ")";
        Log.i(TAG, lastResult);
        if (shown && !"bubble-window".equals(diagMechanism)) {
            MAIN.postDelayed(() -> {
                if (gen == generation) {
                    hideNow();
                    diagRemovedAtMs = System.currentTimeMillis();
                }
            }, HOLD_MS);
        }
    }

    /** @return the attempt record; ends with "addView ok" on success. */
    private static String tryShow(Context ctx, int x, int y, int type, int gen) {
        String layer = type == WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY
                ? "accessibility" : "application";
        String contextKind = ctx == ctx.getApplicationContext() ? "app" : "service";
        WindowManager wm = (WindowManager) ctx.getSystemService(Context.WINDOW_SERVICE);
        if (wm == null) return layer + " type " + type + " ctx=" + contextKind + ": no WindowManager";
        int windowPx = Ui.dp(ctx, WINDOW_DP);
        FrameLayout root = buildDisc(ctx, layer, gen);
        // Bubble-identical params apart from size/position and NOT_TOUCHABLE
        // (the bubble's touch-through flag): fixed dp size, TOP|START,
        // NOT_FOCUSABLE | LAYOUT_IN_SCREEN, TRANSLUCENT, defaults elsewhere.
        WindowManager.LayoutParams params = new WindowManager.LayoutParams(
                windowPx, windowPx,
                type,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                        | WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
                        | WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                PixelFormat.TRANSLUCENT);
        params.gravity = Gravity.TOP | Gravity.START;
        // Centred on the tap, clamped fully on screen like the bubble's
        // place(): maximum window metrics, not the current window's.
        android.graphics.Rect bounds = wm.getMaximumWindowMetrics().getBounds();
        params.x = clamp(x - windowPx / 2, windowPx, bounds.width());
        params.y = clamp(y - windowPx / 2, windowPx, bounds.height());
        try {
            wm.addView(root, params);
        } catch (RuntimeException e) {
            String refused = layer + " type " + type + " ctx=" + contextKind
                    + " addView refused: " + e;
            Log.w(TAG, refused + " at " + x + "," + y);
            return refused;
        }
        current = root;
        currentWindows = wm;
        return layer + " type " + type + " ctx=" + contextKind
                + " flags=0x" + Integer.toHexString(params.flags)
                + " format=" + params.format + " gravity=" + params.gravity
                + " alpha=" + params.alpha
                + " win=" + params.x + "," + params.y + " " + windowPx + "px addView ok";
    }

    private static int clamp(int value, int size, int screen) {
        return Math.max(0, Math.min(Math.max(0, screen - size), value));
    }

    /**
     * The disc as bubble-style content: a FrameLayout root whose children
     * carry drawable backgrounds (the avatar's mechanism), not custom
     * painting. onDraw is counted only so diagnostics can still separate
     * "attached" from "drawn".
     */
    private static FrameLayout buildDisc(Context ctx, String layer, int gen) {
        FrameLayout root = new FrameLayout(ctx) {
            @Override protected void onAttachedToWindow() {
                super.onAttachedToWindow();
                if (gen != generation) return;
                diagAttached = layer;
                post(() -> {
                    if (gen != generation) return;
                    int[] loc = new int[2];
                    getLocationOnScreen(loc);
                    diagWindow = layer + " " + getWidth() + "x" + getHeight()
                            + " at " + loc[0] + "," + loc[1]
                            + " vis=" + getVisibility()
                            + " winVis=" + getWindowVisibility()
                            + " shown=" + isShown()
                            + " alpha=" + getAlpha();
                    Log.i(TAG, "attached " + diagWindow);
                });
            }

            @Override protected void onDraw(Canvas canvas) {
                super.onDraw(canvas);
                if (gen == generation) diagDraws++;
            }
        };
        root.setWillNotDraw(false);
        View disc = new View(ctx);
        GradientDrawable discBg = Ui.rounded(ctx, 0x2631C66B, DISC_DP / 2, 0xFF31C66B);
        discBg.setStroke(Ui.dp(ctx, 4), 0xFF31C66B);
        disc.setBackground(discBg);
        disc.setElevation(Ui.dp(ctx, 6));
        int discPx = Ui.dp(ctx, DISC_DP);
        FrameLayout.LayoutParams discLp = new FrameLayout.LayoutParams(discPx, discPx);
        discLp.gravity = Gravity.CENTER;
        root.addView(disc, discLp);
        View dot = new View(ctx);
        dot.setBackground(Ui.rounded(ctx, 0xFF31C66B, 4, 0xFFFFFFFF));
        int dotPx = Ui.dp(ctx, 8);
        FrameLayout.LayoutParams dotLp = new FrameLayout.LayoutParams(dotPx, dotPx);
        dotLp.gravity = Gravity.CENTER;
        root.addView(dot, dotLp);
        return root;
    }

    private static void hideNow() {
        if (current != null && currentWindows != null) {
            try {
                currentWindows.removeView(current);
            } catch (RuntimeException ignored) {
                // Already gone (system tore the window down).
            }
        }
        current = null;
        currentWindows = null;
    }
}
