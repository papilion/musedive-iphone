package io.github.papilion.musedive.app;

import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.graphics.PixelFormat;
import android.net.Uri;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.graphics.Typeface;
import android.view.Gravity;
import android.view.HapticFeedbackConstants;
import android.view.MotionEvent;
import android.view.View;
import android.view.WindowManager;
import android.widget.FrameLayout;
import android.widget.TextView;

import io.github.papilion.musedive.core.Json;

import java.util.Map;

/**
 * The floating bubble: the pixel avatar in a 56 dp circle over other apps, so
 * a voice turn is one tap away while MuseDive is waiting and the state is
 * visible without opening the app.
 *
 * <p>Deliberately small and out of the way, because an overlay that covers the
 * thing the user (or Muse) is about to tap is worse than none:
 *
 * <ul>
 *   <li>A 56 dp avatar with a short stage badge under it (듣는 중 / 연결 중 /
 *       오류 …) and a microphone level bar while listening, so the voice
 *       state is readable without opening the app; no panel. Tap and long
 *       press are the whole interface; everything else lives in the app and
 *       the persistent notification.
 *   <li>Dragged anywhere, and on release it stays exactly where it was
 *       dropped (only clamped so the whole window remains on screen) —
 *       no edge snapping. The place is remembered across runs.
 *   <li>{@link #setTouchThrough(boolean)} makes it display-only and dims it,
 *       for while Muse is operating the phone: the avatar still shows the
 *       state, but no tap - the user's or an injected one - can land on it,
 *       and it cannot swallow a tap meant for what is underneath. Whoever
 *       turns that on owns turning it off again; a touch-through bubble
 *       cannot be tapped back.
 *   <li>Not focusable, so it never takes keys or the keyboard from the app in
 *       front.
 * </ul>
 *
 * <p>Needs "display over other apps" ({@link #canDraw}, {@link
 * #permissionIntent}); {@link #show()} returns false rather than throwing when
 * that is missing or revoked mid-flight. The bubble is not a way to hide the
 * app: waiting still means the foreground service and its persistent
 * notification, and the bubble only exists while its owner shows it.
 *
 * <p>Show and hide on the main thread (a service's lifecycle is). Mood and
 * touch-through may be called from anywhere and are posted to the main thread.
 */
public final class OverlayBubble {

    public interface Actions {
        void onTap();
        void onLongPress();
    }

    private static final String PREFS = "overlay_bubble";
    private static final int SIZE_DP = 56;
    /** Window is wider/taller than the avatar: room for the badge label. */
    private static final int WIDTH_DP = 72;
    private static final int HEIGHT_DP = 84;
    private static final int MARGIN_DP = 6;
    private static final int SLOP_DP = 8;
    private static final long LONG_PRESS_MS = 450;

    private final Context ctx;
    private final Actions actions;
    private final WindowManager windows;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final FrameLayout root;
    private final PixelAvatar avatar;
    private final TextView badge;
    private final View levelBar;
    private WindowManager.LayoutParams params;
    private boolean showing;
    private boolean touchThrough;

    // Diagnostics: what the last show/hide actually did, so device.health
    // can separate "bubble enabled" from "bubble window really added".
    private volatile String lastShowResult = "never shown";
    private volatile long lastShowAtMs;
    private volatile boolean attached;
    private volatile String windowDiag = "";

    // Tap-indicator hosting: the indicator disc drawn inside this very
    // window (see showTapIndicator). Saved state to restore afterwards.
    private View indicatorDisc;
    private int indicatorGeneration;
    private boolean indicatorActive;
    private int savedWidth, savedHeight, savedX, savedY, savedFlags;
    private int savedAvatarVis, savedBadgeVis, savedLevelVis;
    private Runnable indicatorOnRemoved;
    // Actual on-screen locations around an indicator move, for health:
    // params saying win=x,y proved nothing on the S23+ (v0.3.8: hold
    // 1,601 ms and restore recorded, bubble never seen to move), so the
    // view's own getLocationOnScreen before / after / restored is kept.
    private volatile String indicatorDiag = "never shown";
    private volatile String indicatorLocBefore = "";
    private volatile String indicatorLocAfter = "";
    private volatile String indicatorLocRestored = "";

    // Scroll-status hosting: painted in place on this same window (badge
    // arrow + ring + level bar), never by moving/resizing it. Moving the
    // window along the drag path was rejected: updateViewLayout per frame
    // costs main-thread time during the gesture, obscures the list being
    // scrolled, and risks the restore path the tap indicator depends on.
    // In-place paint is two view updates posted to the main thread, so
    // the scroll step pays ~0 ms for it. Refcounted because PlanExecutor
    // (whole step incl. settle) and a direct phone.swipe can overlap in
    // nesting, never in parallel. Voice badge/level arriving mid-scroll
    // are remembered and repainted on clear, not lost.
    private int scrollRefs;
    private boolean scrollDown;
    private VoiceBadge lastVoiceBadge;
    private double lastLevel;
    private volatile String scrollDiag = "never shown";
    private volatile long scrollShownAtMs;
    private final Runnable scrollSafetyClear = () -> {
        scrollRefs = 0;
        paintScrollClear();
        scrollDiag = "safety-cleared after 30 s (caller never hid it)";
    };

    private String locNow() {
        int[] loc = new int[2];
        try { root.getLocationOnScreen(loc); } catch (Throwable e) { return "loc?"; }
        return loc[0] + "," + loc[1] + " " + root.getWidth() + "x" + root.getHeight();
    }

    public OverlayBubble(Context ctx, Actions actions) {
        this.ctx = ctx.getApplicationContext();
        this.actions = actions;
        this.windows = (WindowManager) this.ctx.getSystemService(Context.WINDOW_SERVICE);
        avatar = new PixelAvatar(this.ctx);
        int pad = Ui.dp(this.ctx, 3);
        avatar.setPadding(pad, pad, pad, pad);
        avatar.setBackground(Ui.rounded(this.ctx, 0xE6111111, SIZE_DP / 2, 0xFF4A4A47));
        avatar.setElevation(Ui.dp(this.ctx, 6));
        badge = new TextView(this.ctx);
        badge.setTextSize(11);
        badge.setTypeface(Typeface.DEFAULT_BOLD);
        badge.setTextColor(0xFFFFFFFF);
        badge.setGravity(Gravity.CENTER);
        badge.setPadding(Ui.dp(this.ctx, 8), Ui.dp(this.ctx, 2),
                Ui.dp(this.ctx, 8), Ui.dp(this.ctx, 2));
        badge.setVisibility(View.GONE);
        levelBar = new View(this.ctx);
        levelBar.setBackground(Ui.rounded(this.ctx, 0xFF31C66B, 2, 0));
        levelBar.setVisibility(View.GONE);
        root = new FrameLayout(this.ctx);
        int size = Ui.dp(this.ctx, SIZE_DP);
        FrameLayout.LayoutParams avatarLp = new FrameLayout.LayoutParams(size, size);
        avatarLp.gravity = Gravity.TOP | Gravity.CENTER_HORIZONTAL;
        root.addView(avatar, avatarLp);
        FrameLayout.LayoutParams levelLp = new FrameLayout.LayoutParams(
                Ui.dp(this.ctx, SIZE_DP - 12), Ui.dp(this.ctx, 4));
        levelLp.gravity = Gravity.TOP | Gravity.CENTER_HORIZONTAL;
        levelLp.topMargin = Ui.dp(this.ctx, SIZE_DP + 2);
        root.addView(levelBar, levelLp);
        FrameLayout.LayoutParams badgeLp = new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.WRAP_CONTENT);
        badgeLp.gravity = Gravity.BOTTOM | Gravity.CENTER_HORIZONTAL;
        root.addView(badge, badgeLp);
        root.addOnAttachStateChangeListener(new View.OnAttachStateChangeListener() {
            @Override public void onViewAttachedToWindow(View v) {
                attached = true;
                updateWindowDiag();
            }
            @Override public void onViewDetachedFromWindow(View v) {
                attached = false;
            }
        });
        params = new WindowManager.LayoutParams(
                Ui.dp(this.ctx, WIDTH_DP), Ui.dp(this.ctx, HEIGHT_DP),
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                        | WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                PixelFormat.TRANSLUCENT);
        params.gravity = Gravity.TOP | Gravity.START;
        root.setOnTouchListener(new Drag());
    }

    public static boolean canDraw(Context c) {
        return Settings.canDrawOverlays(c);
    }

    /** The system screen where the user grants "display over other apps". */
    public static Intent permissionIntent(Context c) {
        return new Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                Uri.parse("package:" + c.getPackageName()))
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
    }

    /** @return false when the permission is missing or the window is refused. */
    public boolean show() {
        lastShowAtMs = System.currentTimeMillis();
        if (showing) {
            lastShowResult = "already showing";
            return true;
        }
        if (!canDraw(ctx)) {
            lastShowResult = "refused: no overlay permission (canDrawOverlays=false)";
            return false;
        }
        restoreIndicatorNow();
        place();
        try {
            windows.addView(root, params);
        } catch (RuntimeException e) {
            // BadTokenException / SecurityException: permission revoked between
            // the check and the add, or a window limit. Not fatal - the
            // notification still carries the state and the stop action.
            lastShowResult = "refused: addView exception " + e;
            return false;
        }
        showing = true;
        lastShowResult = "shown: addView ok";
        updateWindowDiag();
        return true;
    }

    public void hide() {
        // Main thread only, like show(): drop any scroll paint with it.
        scrollRefs = 0;
        main.removeCallbacks(scrollSafetyClear);
        restoreIndicatorNow();
        if (!showing) return;
        showing = false;
        try {
            windows.removeView(root);
        } catch (RuntimeException ignored) {
            // Already gone (system tore the window down). Nothing to undo.
        }
    }

    public boolean showing() {
        return showing;
    }

    private void updateWindowDiag() {
        root.post(() -> {
            int[] loc = new int[2];
            root.getLocationOnScreen(loc);
            windowDiag = "type=" + params.type
                    + " flags=0x" + Integer.toHexString(params.flags)
                    + " format=" + params.format
                    + " gravity=" + params.gravity
                    + " xy=" + params.x + "," + params.y
                    + " wh=" + params.width + "x" + params.height
                    + " loc=" + loc[0] + "," + loc[1]
                    + " rootWh=" + root.getWidth() + "x" + root.getHeight()
                    + " vis=" + root.getVisibility()
                    + " winVis=" + root.getWindowVisibility()
                    + " shown=" + root.isShown()
                    + " alpha=" + root.getAlpha();
        });
    }

    /**
     * Structured bubble state for device.health: permission, enabled is
     * the caller's fact; here are the window facts — whether show() was
     * refused and why, whether the root is attached, and the exact
     * layout params of the one overlay known to composite on the S23+.
     */
    public Map<String, Object> diagnostics() {
        Map<String, Object> m = Json.obj(
                "can_draw_overlays", canDraw(ctx),
                "showing_flag", showing,
                "attached", attached,
                "touch_through", touchThrough,
                "indicator_active", indicatorActive,
                "indicator_diag", indicatorDiag,
                "indicator_loc_before", indicatorLocBefore,
                "indicator_loc_after", indicatorLocAfter,
                "indicator_loc_restored", indicatorLocRestored,
                "scroll_indicator", scrollDiag,
                "last_show_result", lastShowResult,
                "window", windowDiag);
        if (lastShowAtMs > 0) {
            m.put("last_show_age_ms", System.currentTimeMillis() - lastShowAtMs);
        }
        return m;
    }

    /**
     * Draw the tap indicator inside this bubble's own window: resize and
     * move the existing, known-visible window to the tap point, show a
     * disc there, then restore place/size/flags/alpha exactly.
     *
     * <p>Why: four separate indicator windows (v0.3.3-v0.3.7, including
     * a point-by-point clone of this bubble's params) all reported
     * addView ok / attached / draws&gt;0 / alpha=1.0 and none was ever
     * seen, while this bubble is seen. Whatever differs between a
     * long-lived window added by PilotService and a short-lived one
     * added per tap, reusing this window removes the difference
     * entirely. Main thread only (TapIndicator posts there).
     *
     * @return a record ending in "ok" when the disc is up, else why not
     */
    public String showTapIndicator(int x, int y, long holdMs, Runnable onRemoved) {
        if (!showing) return "bubble not showing";
        if (!canDraw(ctx)) return "no overlay permission (canDrawOverlays=false)";
        int gen = ++indicatorGeneration;
        if (!indicatorActive) {
            savedWidth = params.width;
            savedHeight = params.height;
            savedX = params.x;
            savedY = params.y;
            savedFlags = params.flags;
            savedAvatarVis = avatar.getVisibility();
            savedBadgeVis = badge.getVisibility();
            savedLevelVis = levelBar.getVisibility();
        }
        indicatorOnRemoved = onRemoved;
        if (indicatorDisc == null) {
            // Small ring, not a filled disc: 168 dp window / 144 dp
            // solid disc (504 px on the S23+) covered the row being
            // tapped. 76 dp window, 60 dp ring (translucent fill,
            // 4 dp green stroke) plus an 8 dp centre dot — about the
            // avatar's own size, still unmissable, and the target
            // stays visible inside the ring.
            FrameLayout disc = new FrameLayout(ctx);
            View ring = new View(ctx);
            android.graphics.drawable.GradientDrawable bg =
                    Ui.rounded(ctx, 0x2631C66B, 30, 0xFF31C66B);
            bg.setStroke(Ui.dp(ctx, 4), 0xFF31C66B);
            ring.setBackground(bg);
            ring.setElevation(Ui.dp(ctx, 6));
            int discPx = Ui.dp(ctx, 60);
            disc.addView(ring, new FrameLayout.LayoutParams(discPx, discPx));
            View dot = new View(ctx);
            dot.setBackground(Ui.rounded(ctx, 0xFF31C66B, 4, 0xFFFFFFFF));
            int dotPx = Ui.dp(ctx, 8);
            FrameLayout.LayoutParams dotLp = new FrameLayout.LayoutParams(dotPx, dotPx);
            dotLp.gravity = Gravity.CENTER;
            disc.addView(dot, dotLp);
            indicatorDisc = disc;
            FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(discPx, discPx);
            lp.gravity = Gravity.CENTER;
            root.addView(indicatorDisc, lp);
        }
        indicatorLocBefore = locNow();
        indicatorLocAfter = "";
        indicatorLocRestored = "";
        indicatorDisc.setVisibility(View.VISIBLE);
        avatar.setVisibility(View.INVISIBLE);
        badge.setVisibility(View.INVISIBLE);
        levelBar.setVisibility(View.INVISIBLE);
        int windowPx = Ui.dp(ctx, 76);
        int[] screen = screen();
        params.width = windowPx;
        params.height = windowPx;
        params.x = Math.max(0, Math.min(Math.max(0, screen[0] - windowPx), x - windowPx / 2));
        params.y = Math.max(0, Math.min(Math.max(0, screen[1] - windowPx), y - windowPx / 2));
        params.flags |= WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE;
        root.setAlpha(1f);
        boolean onMain = Looper.myLooper() == Looper.getMainLooper();
        try {
            windows.updateViewLayout(root, params);
        } catch (Throwable e) {
            indicatorDiag = "updateViewLayout refused: " + e
                    + " loc_before=" + indicatorLocBefore + " attached=" + attached;
            restoreIndicatorNow();
            return indicatorDiag;
        }
        indicatorActive = true;
        root.requestLayout();
        root.invalidate();
        final int targetX = params.x, targetY = params.y;
        indicatorDiag = "moved main_thread=" + onMain
                + " attached=" + attached
                + " gravity=" + params.gravity
                + " loc_before=" + indicatorLocBefore
                + " params_target=" + targetX + "," + targetY + " " + windowPx + "px";
        // Verify with the view's own location after layout, not params:
        // if the window did not actually move, retry once with a fresh
        // LayoutParams object (the same-object update is what drag uses,
        // but it is also the one thing left unproven here).
        root.post(() -> { if (gen == indicatorGeneration) indicatorLocAfter = locNow(); });
        main.postDelayed(() -> {
            if (gen != indicatorGeneration || !indicatorActive) return;
            indicatorLocAfter = locNow();
            int[] loc = new int[2];
            root.getLocationOnScreen(loc);
            if (Math.abs(loc[0] - targetX) > 8 || Math.abs(loc[1] - targetY) > 8) {
                try {
                    WindowManager.LayoutParams fresh = new WindowManager.LayoutParams(
                            params.width, params.height, params.type, params.flags, params.format);
                    fresh.gravity = params.gravity;
                    fresh.x = targetX;
                    fresh.y = targetY;
                    fresh.alpha = params.alpha;
                    params = fresh;
                    windows.updateViewLayout(root, params);
                    root.requestLayout();
                    root.invalidate();
                    indicatorDiag += " retry=fresh-params";
                    root.post(() -> {
                        if (gen == indicatorGeneration) {
                            indicatorLocAfter = locNow();
                            indicatorDiag += " loc_after_retry=" + indicatorLocAfter;
                        }
                    });
                } catch (Throwable e) {
                    indicatorDiag += " retry refused: " + e;
                }
            }
        }, 120);
        updateWindowDiag();
        main.postDelayed(() -> {
            if (gen == indicatorGeneration) restoreIndicatorNow();
        }, holdMs);
        return "bubble-window type=" + params.type
                + " flags=0x" + Integer.toHexString(params.flags)
                + " gravity=" + params.gravity
                + " main_thread=" + onMain
                + " attached=" + attached
                + " loc_before=" + indicatorLocBefore
                + " win=" + params.x + "," + params.y + " " + windowPx + "px ok";
    }

    /**
     * Show live scroll status in place: direction arrow badge, blue ring,
     * full level bar, full alpha (touch-through dimming would hide the
     * very status being shown; the window stays NOT_TOUCHABLE). Any
     * thread; posted to main, so the caller pays ~0 ms. Refcounted;
     * every show must pair with {@link #hideScrollIndicator()}.
     */
    public void showScrollIndicator(boolean down) {
        main.post(() -> {
            if (!showing || indicatorActive) {
                scrollDiag = "skipped: " + (!showing ? "bubble not showing"
                        : "tap indicator active");
                return;
            }
            if (scrollRefs == 0) {
                scrollShownAtMs = System.currentTimeMillis();
                main.removeCallbacks(scrollSafetyClear);
                main.postDelayed(scrollSafetyClear, 30_000);
            }
            scrollRefs++;
            scrollDown = down;
            paintScroll();
            scrollDiag = "shown dir=" + (down ? "down" : "up")
                    + " refs=" + scrollRefs + " in-place badge+ring";
        });
    }

    /** Pair with {@link #showScrollIndicator(boolean)}. Any thread. */
    public void hideScrollIndicator() {
        main.post(() -> {
            if (scrollRefs <= 0) return;
            if (--scrollRefs > 0) return;
            main.removeCallbacks(scrollSafetyClear);
            paintScrollClear();
            scrollDiag = "hidden after "
                    + (System.currentTimeMillis() - scrollShownAtMs) + " ms";
        });
    }

    private void paintScroll() {
        // Arrow only, no text and no level bar (v0.3.18): the v0.3.17
        // "▼ 스크롤" badge plus a static full level bar sat unchanged
        // for the whole step (gesture + settle + verify), which read
        // as a stuck progress bar and made a 0.460 s SCROLL feel slow.
        // A direction arrow and the blue ring say "scrolling" without
        // pretending to show progress that is not being measured.
        badge.setText(scrollDown ? "▼" : "▲");
        badge.setBackground(Ui.rounded(ctx, 0xFF2F6FED, 10, 0));
        badge.setVisibility(View.VISIBLE);
        avatar.setBackground(ring(0xFF2F6FED));
        levelBar.setVisibility(View.GONE);
        root.setAlpha(1f);
    }

    /** Restore voice badge/level/alpha exactly as they were pre-scroll. */
    private void paintScrollClear() {
        if (indicatorActive) return; // tap disc owns the window right now
        paintVoiceBadge(lastVoiceBadge);
        setLevelNow(lastLevel);
        root.setAlpha(touchThrough ? 0.55f : 1f);
    }

    /** Put the bubble back exactly as it was. Main thread only. */
    private void restoreIndicatorNow() {
        try {
            restoreIndicatorInner();
        } catch (Throwable e) {
            // On the main thread an escaping exception kills the process;
            // record it for health instead of swallowing or crashing.
            indicatorDiag = "restore exception: " + e;
        }
    }

    private void restoreIndicatorInner() {
        if (!indicatorActive && indicatorDisc == null) return;
        indicatorGeneration++;
        indicatorActive = false;
        if (indicatorDisc != null) {
            root.removeView(indicatorDisc);
            indicatorDisc = null;
        }
        avatar.setVisibility(savedAvatarVis);
        badge.setVisibility(savedBadgeVis);
        levelBar.setVisibility(savedLevelVis);
        params.width = savedWidth;
        params.height = savedHeight;
        params.x = savedX;
        params.y = savedY;
        params.flags = savedFlags;
        if (touchThrough) {
            params.flags |= WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE;
            root.setAlpha(scrollRefs > 0 ? 1f : 0.55f);
        } else {
            params.flags &= ~WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE;
            root.setAlpha(1f);
        }
        // A scroll that was live when the tap disc took the window gets
        // its badge/ring back instead of the saved (scroll) visibilities
        // with a stale voice ring.
        if (scrollRefs > 0) paintScroll();
        if (showing) {
            try {
                windows.updateViewLayout(root, params);
            } catch (Throwable e) {
                indicatorDiag += " restore update refused: " + e;
            }
        }
        root.post(() -> indicatorLocRestored = locNow());
        Runnable removed = indicatorOnRemoved;
        indicatorOnRemoved = null;
        if (removed != null) removed.run();
        updateWindowDiag();
    }

    public void setMood(PixelAvatar.Mood m) {
        main.post(() -> avatar.setMood(m));
    }

    /** The character picked in the app; takes effect on the floating bubble too. */
    public void setCharacter(PixelAvatar.Character c) {
        main.post(() -> avatar.setCharacter(c));
    }

    /**
     * The voice stage: a coloured ring around the avatar plus a short label
     * under it. NONE hides both, so an idle bubble is just the avatar again.
     * Safe from any thread, and while hidden (kept for the next show()).
     */
    public void setVoiceBadge(VoiceBadge b) {
        main.post(() -> {
            lastVoiceBadge = b;
            if (b == null || b == VoiceBadge.NONE || b != VoiceBadge.LISTENING) {
                lastLevel = 0;
            }
            // Scroll status owns the badge/ring while it is up; the voice
            // state is remembered and repainted when the scroll clears.
            if (scrollRefs == 0 && !indicatorActive) paintVoiceBadge(b);
        });
    }

    private void paintVoiceBadge(VoiceBadge b) {
        if (b == null || b == VoiceBadge.NONE) {
            badge.setVisibility(View.GONE);
            avatar.setBackground(ring(0xFF4A4A47));
            setLevelNow(0);
            return;
        }
        badge.setText(b.label);
        badge.setBackground(Ui.rounded(ctx, b.color, 10, 0));
        badge.setVisibility(View.VISIBLE);
        avatar.setBackground(ring(b.color));
        if (b != VoiceBadge.LISTENING) setLevelNow(0);
    }

    /** Live microphone level, 0..1; the bar under the avatar. Any thread. */
    public void setLevel(double level) {
        main.post(() -> {
            lastLevel = level;
            if (scrollRefs == 0 && !indicatorActive) setLevelNow(level);
        });
    }

    private void setLevelNow(double level) {
        double v = Math.max(0, Math.min(1, level));
        if (v <= 0.01) {
            levelBar.setVisibility(View.GONE);
            return;
        }
        levelBar.setVisibility(View.VISIBLE);
        levelBar.setPivotX(0);
        levelBar.setScaleX((float) v);
    }

    /** Avatar disc with a ring in the stage colour (3 dp, readable at a glance). */
    private android.graphics.drawable.GradientDrawable ring(int color) {
        android.graphics.drawable.GradientDrawable d =
                Ui.rounded(ctx, 0xE6111111, SIZE_DP / 2, color);
        d.setStroke(Ui.dp(ctx, 3), color);
        return d;
    }

    /** Display-only and dimmed; see the class note. Safe while hidden. */
    public void setTouchThrough(boolean v) {
        main.post(() -> {
            if (touchThrough == v) return;
            touchThrough = v;
            if (v) params.flags |= WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE;
            else params.flags &= ~WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE;
            // Scroll status stays full-alpha; paintScrollClear re-dims.
            if (scrollRefs == 0) root.setAlpha(v ? 0.55f : 1f);
            if (showing) {
                try {
                    windows.updateViewLayout(root, params);
                } catch (Throwable e) {
                    indicatorDiag = "touch-through update refused: " + e;
                }
            }
        });
    }

    // ------------------------------------------------------------------ place

    private int[] screen() {
        // Maximum, not current: this window is not an activity's, and it is
        // laid out in the whole screen.
        android.graphics.Rect b = windows.getMaximumWindowMetrics().getBounds();
        return new int[] { b.width(), b.height() };
    }

    /** Saved place if there is one, else the right edge a third of the way down. */
    private void place() {
        int[] s = screen();
        int size = params.width, margin = Ui.dp(ctx, MARGIN_DP);
        SharedPreferences prefs = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        int x = prefs.getInt("x", Integer.MIN_VALUE);
        int y = prefs.getInt("y", Integer.MIN_VALUE);
        if (x == Integer.MIN_VALUE || y == Integer.MIN_VALUE) {
            x = s[0] - size - margin;
            y = s[1] / 3;
        }
        // The screen may have changed since (rotation, fold, another display):
        // clamp the saved free position onto this screen, never re-snap it
        // to an edge.
        int[] pos = releasedPosition(x, y, params.width, params.height, s[0], s[1]);
        params.x = pos[0];
        params.y = pos[1];
    }

    private void save() {
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
                .putInt("x", params.x).putInt("y", params.y).apply();
    }

    /**
     * Where a released (or restored) bubble rests: exactly where it was
     * dropped, clamped only so the whole window stays on screen. No edge
     * snapping and no margin — the middle of the screen is a valid place
     * if that is where the user left it. Pure, so it is unit-tested.
     */
    static int[] releasedPosition(int x, int y, int width, int height,
                                  int screenWidth, int screenHeight) {
        return new int[] {
                clamp(x, width, screenWidth, 0),
                clamp(y, height, screenHeight, 0)
        };
    }

    /** Keep the whole bubble on screen, inside the margin where there is room. */
    static int clamp(int value, int size, int screen, int margin) {
        int high = screen - size - margin;
        if (high < margin) return Math.max(0, (screen - size) / 2);   // tiny screen
        return Math.max(margin, Math.min(high, value));
    }

    /** A move counts as a drag only past the slop, so a tap can wobble. */
    static boolean isDrag(float dx, float dy, int slop) {
        return dx * dx + dy * dy > (float) slop * slop;
    }

    // ------------------------------------------------------------------ touch

    private final class Drag implements android.view.View.OnTouchListener {
        private float downRawX, downRawY;
        private int startX, startY;
        private boolean dragging;
        private boolean longFired;
        private final Runnable longPress = () -> {
            longFired = true;
            root.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS);
            actions.onLongPress();
        };

        /** Stay where dropped (clamped on screen only) and remember it. */
        private void settleFree() {
            int[] s = screen();
            int[] pos = releasedPosition(params.x, params.y,
                    params.width, params.height, s[0], s[1]);
            params.x = pos[0];
            params.y = pos[1];
            try {
                windows.updateViewLayout(root, params);
            } catch (RuntimeException ignored) {
                // Torn down mid-drag; hide() state already says so.
            }
            save();
        }

        @Override public boolean onTouch(android.view.View v, MotionEvent e) {
            switch (e.getActionMasked()) {
                case MotionEvent.ACTION_DOWN:
                    downRawX = e.getRawX();
                    downRawY = e.getRawY();
                    startX = params.x;
                    startY = params.y;
                    dragging = false;
                    longFired = false;
                    main.postDelayed(longPress, LONG_PRESS_MS);
                    return true;
                case MotionEvent.ACTION_MOVE: {
                    float dx = e.getRawX() - downRawX;
                    float dy = e.getRawY() - downRawY;
                    if (!dragging && isDrag(dx, dy, Ui.dp(ctx, SLOP_DP))) {
                        dragging = true;
                        main.removeCallbacks(longPress);
                    }
                    if (dragging && !longFired) {
                        int[] s = screen();
                        params.x = clamp(startX + Math.round(dx), params.width, s[0], 0);
                        params.y = clamp(startY + Math.round(dy), params.height, s[1], 0);
                        try {
                            windows.updateViewLayout(root, params);
                        } catch (RuntimeException ignored) {
                            // Torn down mid-drag; hide() state already says so.
                        }
                    }
                    return true;
                }
                case MotionEvent.ACTION_UP:
                    main.removeCallbacks(longPress);
                    if (longFired) return true;
                    if (dragging) {
                        settleFree();
                    } else {
                        v.performClick();
                        actions.onTap();
                    }
                    return true;
                case MotionEvent.ACTION_CANCEL:
                    main.removeCallbacks(longPress);
                    // A cancelled drag still leaves the bubble where the
                    // finger last had it; keep and remember that place
                    // instead of jumping back or to an edge.
                    if (dragging && !longFired) settleFree();
                    return true;
                default:
                    return false;
            }
        }
    }
}
