package io.github.papilion.musedive.app;

import android.content.ComponentCallbacks;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.res.Configuration;
import android.graphics.PixelFormat;
import android.net.Uri;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.view.Gravity;
import android.view.HapticFeedbackConstants;
import android.view.MotionEvent;
import android.view.WindowManager;

/**
 * The floating bubble: the pixel avatar in a 56 dp circle over other apps, so
 * a voice turn is one tap away while MuseDive is waiting and the state is
 * visible without opening the app.
 *
 * <p>Deliberately small and out of the way, because an overlay that covers the
 * thing the user (or Muse) is about to tap is worse than none:
 *
 * <ul>
 *   <li>56 dp, no text, no panel. Tap and long press are the whole interface;
 *       everything else lives in the app and the persistent notification.
 *   <li>Dragged anywhere, and it stays where it was put. It used to snap to
 *       the nearer side edge on release; in real use that fought the user,
 *       who had just chosen a place - often the one corner of a particular
 *       app with nothing under it - and watched it jump away. The only limit
 *       left is the screen itself: the whole bubble stays on it, on release,
 *       on the next show, and when the screen changes under it (rotation, a
 *       fold, another display). The place is remembered across runs.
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
    private static final int MARGIN_DP = 6;
    private static final int SLOP_DP = 8;
    private static final long LONG_PRESS_MS = 450;

    private final Context ctx;
    private final Actions actions;
    private final WindowManager windows;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final PixelAvatar avatar;
    private final WindowManager.LayoutParams params;
    private boolean showing;
    private boolean touchThrough;

    public OverlayBubble(Context ctx, Actions actions) {
        this.ctx = ctx.getApplicationContext();
        this.actions = actions;
        this.windows = (WindowManager) this.ctx.getSystemService(Context.WINDOW_SERVICE);
        avatar = new PixelAvatar(this.ctx);
        int pad = Ui.dp(this.ctx, 3);
        avatar.setPadding(pad, pad, pad, pad);
        avatar.setBackground(Ui.rounded(this.ctx, 0xE6111111, SIZE_DP / 2, 0xFF4A4A47));
        avatar.setElevation(Ui.dp(this.ctx, 6));
        int size = Ui.dp(this.ctx, SIZE_DP);
        params = new WindowManager.LayoutParams(size, size,
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                        | WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                PixelFormat.TRANSLUCENT);
        params.gravity = Gravity.TOP | Gravity.START;
        avatar.setOnTouchListener(new Drag());
        // Rotation and friends, while showing. Never unregistered: there is
        // one bubble, it belongs to PilotService, and it lives as long as the
        // process does.
        this.ctx.registerComponentCallbacks(new ComponentCallbacks() {
            @Override public void onConfigurationChanged(Configuration c) {
                // Posted, not run here: the window metrics are the new
                // screen's by the time the main thread gets to it.
                main.post(OverlayBubble.this::reclamp);
            }
            @Override public void onLowMemory() { }
        });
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
        if (showing) return true;
        if (!canDraw(ctx)) return false;
        place();
        try {
            windows.addView(avatar, params);
        } catch (RuntimeException e) {
            // BadTokenException / SecurityException: permission revoked between
            // the check and the add, or a window limit. Not fatal - the
            // notification still carries the state and the stop action.
            return false;
        }
        showing = true;
        return true;
    }

    public void hide() {
        if (!showing) return;
        showing = false;
        try {
            windows.removeView(avatar);
        } catch (RuntimeException ignored) {
            // Already gone (system tore the window down). Nothing to undo.
        }
    }

    public boolean showing() {
        return showing;
    }

    public void setMood(PixelAvatar.Mood m) {
        main.post(() -> avatar.setMood(m));
    }

    /** The character picked in the app; takes effect on the floating bubble too. */
    public void setCharacter(PixelAvatar.Character c) {
        main.post(() -> avatar.setCharacter(c));
    }

    /** Display-only and dimmed; see the class note. Safe while hidden. */
    public void setTouchThrough(boolean v) {
        main.post(() -> {
            if (touchThrough == v) return;
            touchThrough = v;
            if (v) params.flags |= WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE;
            else params.flags &= ~WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE;
            avatar.setAlpha(v ? 0.55f : 1f);
            if (showing) {
                try {
                    windows.updateViewLayout(avatar, params);
                } catch (RuntimeException ignored) {
                    // Window went away; the flag is kept for the next show().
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
        // The screen may have changed since (rotation, fold, another display),
        // so the saved place is clamped onto this one rather than trusted -
        // and only clamped: a place that still fits is kept to the pixel. The
        // clamp is not saved back, so rotating away and back finds the bubble
        // where it was left, not where the other screen squeezed it.
        params.x = clamp(x, size, s[0], 0);
        params.y = clamp(y, params.height, s[1], 0);
    }

    /** The screen changed under a showing bubble: back on it, place otherwise kept. */
    private void reclamp() {
        if (!showing) return;
        int[] s = screen();
        int x = clamp(params.x, params.width, s[0], 0);
        int y = clamp(params.y, params.height, s[1], 0);
        if (x == params.x && y == params.y) return;
        params.x = x;
        params.y = y;
        try {
            windows.updateViewLayout(avatar, params);
        } catch (RuntimeException ignored) {
            // Window went away; the next show() clamps from the saved place.
        }
    }

    private void save() {
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
                .putInt("x", params.x).putInt("y", params.y).apply();
    }

    /**
     * Keep the whole bubble on screen, inside the margin where there is room,
     * and otherwise leave the number alone. Pure, so it is unit-tested. Every
     * caller passes margin 0 now that the bubble stays where it is put - the
     * edge itself is a place a user may choose - but the parameter stays for
     * the arithmetic the tests pin.
     */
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
            avatar.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS);
            actions.onLongPress();
        };

        /** Where it was dropped, whole bubble on screen, remembered. No snap. */
        private void finishDrag() {
            int[] s = screen();
            params.x = clamp(params.x, params.width, s[0], 0);
            params.y = clamp(params.y, params.height, s[1], 0);
            try {
                windows.updateViewLayout(avatar, params);
            } catch (RuntimeException ignored) {
                // Torn down mid-drag; the saved place still stands.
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
                            windows.updateViewLayout(avatar, params);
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
                        finishDrag();
                    } else {
                        v.performClick();
                        actions.onTap();
                    }
                    return true;
                case MotionEvent.ACTION_CANCEL:
                    main.removeCallbacks(longPress);
                    // The system took the gesture away mid-drag; the bubble is
                    // visibly where the drag left it, so that is the place kept.
                    if (dragging && !longFired) finishDrag();
                    return true;
                default:
                    return false;
            }
        }
    }
}
