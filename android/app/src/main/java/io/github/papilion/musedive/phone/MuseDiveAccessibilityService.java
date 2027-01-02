package io.github.papilion.musedive.phone;

import android.accessibilityservice.AccessibilityService;
import android.accessibilityservice.AccessibilityServiceInfo;
import android.accessibilityservice.GestureDescription;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.graphics.Bitmap;
import android.graphics.Path;
import android.graphics.Rect;
import android.hardware.HardwareBuffer;
import android.hardware.display.DisplayManager;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.util.DisplayMetrics;
import android.view.Display;
import android.view.View;
import android.view.accessibility.AccessibilityEvent;
import android.view.accessibility.AccessibilityNodeInfo;

import io.github.papilion.musedive.core.AppPolicy;
import io.github.papilion.musedive.core.AppPolicyStore;
import io.github.papilion.musedive.core.AppState;

import java.io.ByteArrayOutputStream;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

/**
 * The eyes and hands. On the iPhone this is screen capture plus OCR plus an ESP32 board
 * pretending to be a Bluetooth mouse and keyboard; on Android the accessibility tree
 * gives the real text, the real controls and a way to act on them, so there is no board,
 * no calibration and no pointer to track.
 *
 * <p>What it will not do: read a password field's text, log anything it saw, hide itself,
 * or act while the user has not armed the app. Coordinates are display pixels throughout.
 *
 * <p>The service must be declared with canRetrieveWindowContent, canPerformGestures and
 * canTakeScreenshot (see the accessibility XML); without the last one screenshots fail
 * and everything else still works.
 */
public class MuseDiveAccessibilityService extends AccessibilityService {

    private static volatile MuseDiveAccessibilityService current;

    /** The connected service, or null when the user has not enabled it in Settings. */
    public static MuseDiveAccessibilityService instance() { return current; }

    private volatile long lastEventAt = 0;

    @Override
    protected void onServiceConnected() {
        current = this;
        AccessibilityServiceInfo info = getServiceInfo();
        if (info != null) {
            info.flags |= AccessibilityServiceInfo.FLAG_REPORT_VIEW_IDS
                    | AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS;
            setServiceInfo(info);
        }
    }

    @Override
    public void onAccessibilityEvent(AccessibilityEvent event) {
        // Only that something happened, never what it said.
        lastEventAt = System.currentTimeMillis();
    }

    @Override
    public void onInterrupt() { }

    @Override
    public boolean onUnbind(Intent intent) {
        if (current == this) current = null;
        return super.onUnbind(intent);
    }

    @Override
    public void onDestroy() {
        if (current == this) current = null;
        super.onDestroy();
    }

    public long lastEventAt() { return lastEventAt; }

    // --------------------------------------------------------------- geometry

    /** Physical display pixels, status and navigation bars included, as node bounds are. */
    public int[] displaySize() {
        DisplayManager manager = (DisplayManager) getSystemService(Context.DISPLAY_SERVICE);
        if (manager != null) {
            Display display = manager.getDisplay(Display.DEFAULT_DISPLAY);
            if (display != null) {
                DisplayMetrics metrics = new DisplayMetrics();
                display.getRealMetrics(metrics);
                if (metrics.widthPixels > 0 && metrics.heightPixels > 0) {
                    return new int[]{metrics.widthPixels, metrics.heightPixels};
                }
            }
        }
        DisplayMetrics metrics = getResources().getDisplayMetrics();
        return new int[]{metrics.widthPixels, metrics.heightPixels};
    }

    // ---------------------------------------------------------------- reading

    static final class Entry {
        final ScreenLogic.Item item;
        final AccessibilityNodeInfo node;
        Entry(ScreenLogic.Item item, AccessibilityNodeInfo node) { this.item = item; this.node = node; }
    }

    private static final int MAX_NODES = 3000;
    private static final int MAX_DEPTH = 40;
    private static final int MAX_TEXT = 500;

    private AccessibilityNodeInfo root() {
        AccessibilityNodeInfo root = getRootInActiveWindow();
        if (root != null) return root;
        // A window transition can leave no active window for a moment; the topmost
        // application window is the same screen.
        try {
            List<android.view.accessibility.AccessibilityWindowInfo> windows = getWindows();
            android.view.accessibility.AccessibilityWindowInfo best = null;
            for (android.view.accessibility.AccessibilityWindowInfo w : windows) {
                if (w.getType() != android.view.accessibility.AccessibilityWindowInfo.TYPE_APPLICATION) continue;
                if (best == null || w.getLayer() > best.getLayer()) best = w;
            }
            return best == null ? null : best.getRoot();
        } catch (RuntimeException e) {
            return null;
        }
    }

    /**
     * The active window only. The keyboard is a window of its own and is left out on
     * purpose: its keys are not the app's text, and typing does not go through them.
     */
    List<Entry> entries() {
        List<Entry> out = new ArrayList<>();
        AccessibilityNodeInfo root = root();
        if (root == null) return out;
        int[] size = displaySize();
        Deque<Object[]> stack = new ArrayDeque<>();
        stack.push(new Object[]{root, 0});
        int seen = 0;
        while (!stack.isEmpty() && seen < MAX_NODES) {
            Object[] frame = stack.pop();
            AccessibilityNodeInfo node = (AccessibilityNodeInfo) frame[0];
            int depth = (Integer) frame[1];
            seen++;
            if (node.isVisibleToUser()) {
                ScreenLogic.Item item = itemOf(node, size);
                if (item != null) out.add(new Entry(item, node));
            }
            if (depth >= MAX_DEPTH) continue;
            for (int i = node.getChildCount() - 1; i >= 0; i--) {
                AccessibilityNodeInfo child = node.getChild(i);
                if (child != null) stack.push(new Object[]{child, depth + 1});
            }
        }
        return out;
    }

    private ScreenLogic.Item itemOf(AccessibilityNodeInfo node, int[] size) {
        Rect bounds = new Rect();
        node.getBoundsInScreen(bounds);
        if (bounds.width() <= 0 || bounds.height() <= 0) return null;
        if (bounds.right <= 0 || bounds.bottom <= 0
                || bounds.left >= size[0] || bounds.top >= size[1]) return null;

        boolean editable = node.isEditable();
        String text = "";
        boolean description = false;
        // A password field's content is never collected, not even its length in dots.
        if (!node.isPassword() && node.getText() != null && !node.isShowingHintText()) {
            text = node.getText().toString();
        }
        if (text.trim().isEmpty() && node.getContentDescription() != null) {
            text = node.getContentDescription().toString();
            description = true;
        }
        if (text.trim().isEmpty() && node.getHintText() != null) {
            text = node.getHintText().toString();
            description = true;
        }
        text = text.trim();
        if (text.length() > MAX_TEXT) text = text.substring(0, MAX_TEXT);
        // An empty field is still something an agent may need to tap; an empty label is not.
        if (text.isEmpty() && !editable) return null;

        String viewId = node.getViewIdResourceName();
        if (viewId != null) {
            int slash = viewId.lastIndexOf('/');
            if (slash >= 0) viewId = viewId.substring(slash + 1);
        }
        return new ScreenLogic.Item(text, bounds.centerX(), bounds.centerY(),
                bounds.width(), bounds.height(),
                node.isClickable() || node.isLongClickable(), editable, node.isFocused(),
                node.isEnabled(), node.isCheckable(), node.isChecked(), node.isSelected(),
                node.isScrollable(), description, viewId);
    }

    /** What is on screen now, or null when there is no window to read. */
    public ScreenLogic.Snapshot snapshot() {
        AccessibilityNodeInfo root = root();
        if (root == null) return null;
        CharSequence pkg = root.getPackageName();
        int[] size = displaySize();
        List<ScreenLogic.Item> items = new ArrayList<>();
        for (Entry entry : entries()) items.add(entry.item);
        items = ScreenLogic.distinctSightings(items, size[0], size[1]);
        ScreenLogic.sortReadingOrder(items, size[1]);
        return new ScreenLogic.Snapshot(items, size[0], size[1],
                pkg == null ? null : pkg.toString(), System.currentTimeMillis());
    }

    /** Whether the keyboard is up. Its keys are not read, but closing it is a real effect. */
    public boolean imeVisible() {
        try {
            for (android.view.accessibility.AccessibilityWindowInfo w : getWindows()) {
                if (w.getType() == android.view.accessibility.AccessibilityWindowInfo.TYPE_INPUT_METHOD) {
                    return true;
                }
            }
        } catch (RuntimeException ignored) {
            // Windows are unavailable during a transition; the tree still answers.
        }
        return false;
    }

    public String foregroundPackage() {
        AccessibilityNodeInfo root = root();
        if (root == null || root.getPackageName() == null) return null;
        return root.getPackageName().toString();
    }

    // --------------------------------------------------------------- settling

    public static final class Settled {
        public final ScreenLogic.Snapshot screen;
        public final boolean settled;
        Settled(ScreenLogic.Snapshot screen, boolean settled) { this.screen = screen; this.settled = settled; }
    }

    /**
     * Timings, tuned down from the upstream ones (0.6 s first-change grace, 0.3 s
     * of quiet, an 80 ms poll) after real-device use showed the wait, repeated on
     * every step, costing more than the actions: the tree is read directly, with
     * no OCR pass to hide, so 0.18 s of an unchanged tree is quiet enough. The
     * first-change grace only shrinks a little - an app that has not answered yet
     * looks exactly like one that will not move, and returning the old screen
     * early costs a model round trip to notice. 2.5 s still bounds an ordinary
     * settle; a screen that says it is loading gets up to 2 s more, once, and
     * never more than that.
     */
    public static final long FIRST_CHANGE_MS = 500;
    public static final long QUIET_MS = 180;
    public static final long POLL_MS = 50;
    public static final long SETTLE_CAP_MS = 2500;
    public static final long LOADING_EXTRA_MS = 2000;

    /**
     * Waits for the tree to stop changing. {@code before} is the screen an action was taken
     * on: until something differs from it, a quiet screen may only mean the app has not
     * answered yet, so the first-change grace applies. {@code alreadyWaited} is for a plan
     * that has already seen its effect. A loading overlay ("잠시만 기다려주세요",
     * "Please wait", ...) is quiet without being done, so it never settles early:
     * the wait runs until the words go or the bound is reached, with one bounded
     * extension ({@link #LOADING_EXTRA_MS}) on waits long enough to be a real
     * settle. Returns the latest screen either way, {@code settled} false when
     * the bound, not quiet, ended it.
     */
    public Settled settle(ScreenLogic.Snapshot before, long capMs, boolean alreadyWaited) {
        long start = System.currentTimeMillis();
        String beforePrint = before == null ? null : before.fingerprint();
        ScreenLogic.Snapshot latest = snapshot();
        String print = latest == null ? null : latest.fingerprint();
        long quietSince = start;
        long bound = start + capMs;
        while (true) {
            long now = System.currentTimeMillis();
            boolean loading = ScreenLogic.showsLoading(latest);
            if (loading && capMs >= 1000) bound = Math.max(bound, start + capMs + LOADING_EXTRA_MS);
            boolean changed = alreadyWaited || beforePrint == null
                    || (print != null && !print.equals(beforePrint));
            long ready = changed ? quietSince + QUIET_MS : start + FIRST_CHANGE_MS;
            if (!loading && latest != null && now >= ready && ready < bound) {
                return new Settled(latest, true);
            }
            if (now >= bound) return new Settled(latest, false);
            if (!Waits.sleep(POLL_MS)) return new Settled(latest, false);
            ScreenLogic.Snapshot next = snapshot();
            if (next == null) continue;
            String nextPrint = next.fingerprint();
            if (!nextPrint.equals(print)) {
                print = nextPrint;
                quietSince = System.currentTimeMillis();
            }
            latest = next;
        }
    }

    public Settled settle(ScreenLogic.Snapshot before) { return settle(before, SETTLE_CAP_MS, false); }

    // ---------------------------------------------------------------- tapping

    public static final class TapResult {
        public final boolean ok;
        public final int x, y;
        public final String how;              // click | long_click | gesture
        public final String error;
        TapResult(boolean ok, int x, int y, String how, String error) {
            this.ok = ok; this.x = x; this.y = y; this.how = how; this.error = error;
        }
        static TapResult failed(String error) { return new TapResult(false, 0, 0, null, error); }
    }

    /** One gesture, waited for. False when the system refused or cancelled it. */
    public boolean gesture(Path path, long durationMs) {
        if (!AppState.isArmed()) return false;
        GestureDescription description = new GestureDescription.Builder()
                .addStroke(new GestureDescription.StrokeDescription(path, 0, Math.max(1, durationMs)))
                .build();
        CountDownLatch done = new CountDownLatch(1);
        AtomicBoolean ok = new AtomicBoolean(false);
        boolean sent = dispatchGesture(description, new GestureResultCallback() {
            @Override public void onCompleted(GestureDescription d) { ok.set(true); done.countDown(); }
            @Override public void onCancelled(GestureDescription d) { done.countDown(); }
        }, null);
        if (!sent) return false;
        try {
            return done.await(durationMs + 3000, TimeUnit.MILLISECONDS) && ok.get();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        }
    }

    private static Path point(float x, float y) {
        Path path = new Path();
        path.moveTo(x, y);
        return path;
    }

    private int clampX(double x) { return (int) Math.max(2, Math.min(displaySize()[0] - 2, Math.round(x))); }
    private int clampY(double y) { return (int) Math.max(2, Math.min(displaySize()[1] - 2, Math.round(y))); }

    public TapResult tapPoint(double rawX, double rawY, boolean doubleTap, long longPressMs) {
        if (!AppState.isArmed()) return TapResult.failed(Waits.STOPPED);
        int x = clampX(rawX);
        int y = clampY(rawY);
        // Shown as the finger lands, not after: a long press is two seconds of
        // nothing visible otherwise. One post to the main thread; the gesture
        // below does not wait for it, and the ring takes no touches.
        TouchIndicator.point(this, x, y,
                longPressMs >= 100 ? Math.min(2000, longPressMs) : doubleTap ? 220 : 60,
                doubleTap && longPressMs < 100);
        boolean ok;
        if (longPressMs >= 100) {
            ok = gesture(point(x, y), Math.min(2000, longPressMs));
        } else {
            ok = gesture(point(x, y), 60);
            if (ok && doubleTap) {
                Waits.sleep(100);
                ok = gesture(point(x, y), 60);
            }
        }
        return ok ? new TapResult(true, x, y, "gesture", null)
                : TapResult.failed(AppState.isArmed() ? "the system refused the tap gesture" : Waits.STOPPED);
    }

    /**
     * Clicks the control that shows this item: the node itself, or the nearest clickable
     * ancestor (a row's text is rarely the thing that takes the click), and only then a
     * gesture on its centre. A double tap or a long press is a gesture unless the node
     * offers a long click of its own.
     */
    public TapResult tapEntry(Entry entry, boolean doubleTap, long longPressMs) {
        if (!AppState.isArmed()) return TapResult.failed(Waits.STOPPED);
        int x = entry.item.x;
        int y = entry.item.y;
        if (doubleTap) return tapPoint(x, y, true, 0);
        if (longPressMs >= 100) {
            AccessibilityNodeInfo node = entry.node;
            for (int up = 0; node != null && up < 7; up++, node = node.getParent()) {
                if (node.isLongClickable() && node.performAction(AccessibilityNodeInfo.ACTION_LONG_CLICK)) {
                    TouchIndicator.point(this, x, y, Math.min(2000, longPressMs), false);
                    return new TapResult(true, x, y, "long_click", null);
                }
            }
            return tapPoint(x, y, false, longPressMs);
        }
        AccessibilityNodeInfo node = entry.node;
        for (int up = 0; node != null && up < 7; up++, node = node.getParent()) {
            if (!node.isEnabled()) continue;
            if (node.isClickable() && node.performAction(AccessibilityNodeInfo.ACTION_CLICK)) {
                // After the fact, unlike a gesture: an accessibility click is
                // instant, and only a click that took gets a ring. The point
                // is the item's centre - the ancestor that took it may be the
                // whole row, but the label is what was aimed at.
                TouchIndicator.point(this, x, y, 0, false);
                return new TapResult(true, x, y, "click", null);
            }
        }
        // Nothing in the tree takes a click (a canvas, a web view): touch it.
        return tapPoint(x, y, false, 0);
    }

    /** Entries matching a label the way phone.tap searches, in reading order. */
    public List<Entry> findLabel(String label) {
        List<Entry> all = entries();
        ScreenLogic.Snapshot screen = snapshotOf(all);
        return entriesFor(all, ScreenLogic.labelMatches(screen, label));
    }

    /** The entry still showing an item a snapshot found, for a plan's TAP. */
    public Entry entryFor(ScreenLogic.Item wanted) {
        Entry best = null;
        long bestDistance = Long.MAX_VALUE;
        for (Entry entry : entries()) {
            if (!ScreenLogic.fold(entry.item.text).equals(ScreenLogic.fold(wanted.text))) continue;
            long dx = entry.item.x - wanted.x;
            long dy = entry.item.y - wanted.y;
            long distance = dx * dx + dy * dy;
            if (distance < bestDistance) { bestDistance = distance; best = entry; }
        }
        return best;
    }

    private ScreenLogic.Snapshot snapshotOf(List<Entry> all) {
        int[] size = displaySize();
        List<ScreenLogic.Item> items = new ArrayList<>();
        for (Entry entry : all) items.add(entry.item);
        ScreenLogic.sortReadingOrder(items, size[1]);
        return new ScreenLogic.Snapshot(items, size[0], size[1], foregroundPackage(),
                System.currentTimeMillis());
    }

    private List<Entry> entriesFor(List<Entry> all, List<ScreenLogic.Item> items) {
        IdentityHashMap<ScreenLogic.Item, Entry> byItem = new IdentityHashMap<>();
        for (Entry entry : all) byItem.put(entry.item, entry);
        List<Entry> out = new ArrayList<>();
        for (ScreenLogic.Item item : items) {
            Entry entry = byItem.get(item);
            if (entry != null) out.add(entry);
        }
        return out;
    }

    // -------------------------------------------------------------- scrolling

    public boolean swipe(double fromX, double fromY, double toX, double toY, long durationMs) {
        if (!AppState.isArmed()) return false;
        int x1 = clampX(fromX), y1 = clampY(fromY), x2 = clampX(toX), y2 = clampY(toY);
        long duration = Math.max(60, Math.min(1500, durationMs));
        TouchIndicator.path(this, x1, y1, x2, y2, duration);
        Path path = new Path();
        path.moveTo(x1, y1);
        path.lineTo(x2, y2);
        return gesture(path, duration);
    }

    /**
     * Half a screen of a list. The largest scrollable control is asked to scroll first —
     * it knows its own page size and cannot land on a row's swipe action — and a drag is
     * the fallback for screens that expose no scrollable node.
     */
    public boolean scroll(boolean down) {
        if (!AppState.isArmed()) return false;
        AccessibilityNodeInfo best = null;
        Rect bestBounds = null;
        long bestArea = 0;
        AccessibilityNodeInfo root = root();
        if (root != null) {
            Deque<AccessibilityNodeInfo> stack = new ArrayDeque<>();
            stack.push(root);
            int seen = 0;
            while (!stack.isEmpty() && seen++ < MAX_NODES) {
                AccessibilityNodeInfo node = stack.pop();
                if (node.isScrollable() && node.isVisibleToUser()) {
                    Rect b = new Rect();
                    node.getBoundsInScreen(b);
                    long area = (long) b.width() * b.height();
                    if (area > bestArea) { bestArea = area; best = node; bestBounds = b; }
                }
                for (int i = 0; i < node.getChildCount(); i++) {
                    AccessibilityNodeInfo child = node.getChild(i);
                    if (child != null) stack.push(child);
                }
            }
        }
        int action = down ? AccessibilityNodeInfo.ACTION_SCROLL_FORWARD
                : AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD;
        int[] size = displaySize();
        if (best != null && best.performAction(action)) {
            // No finger took this scroll, but a plan's SCROLL and SCROLL UNTIL
            // mostly come through here, and an unexplained moving page is the
            // thing the indicator exists for. The drag fallback below shows
            // its own real path through swipe().
            int[] line = bestBounds == null ? null : TouchIndicator.scrollPath(
                    bestBounds.left, bestBounds.top, bestBounds.right, bestBounds.bottom,
                    down, size[0], size[1]);
            if (line != null) TouchIndicator.path(this, line[0], line[1], line[2], line[3], 300);
            return true;
        }
        double x = size[0] * 0.5;
        return down ? swipe(x, size[1] * 0.68, x, size[1] * 0.32, 300)
                : swipe(x, size[1] * 0.32, x, size[1] * 0.68, 300);
    }

    // ---------------------------------------------------------- global actions

    public boolean global(int action) {
        return AppState.isArmed() && performGlobalAction(action);
    }

    public boolean home() { return global(GLOBAL_ACTION_HOME); }
    public boolean back() { return global(GLOBAL_ACTION_BACK); }
    public boolean recents() { return global(GLOBAL_ACTION_RECENTS); }

    /** The package the Home button leads to, so HOME can be checked rather than assumed. */
    public String homePackage() {
        Intent intent = new Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME);
        ResolveInfo info = getPackageManager().resolveActivity(intent, PackageManager.MATCH_DEFAULT_ONLY);
        return info == null || info.activityInfo == null ? null : info.activityInfo.packageName;
    }

    // ------------------------------------------------------------------- apps

    public static final class AppEntry {
        public final String label;
        public final String packageName;
        AppEntry(String label, String packageName) { this.label = label; this.packageName = packageName; }
    }

    /**
     * Launcher apps by the name under the icon. Needs a {@code <queries>} element for
     * MAIN/LAUNCHER in the manifest, or Android 11 and later hide most of them.
     */
    public List<AppEntry> launcherApps() {
        PackageManager pm = getPackageManager();
        Intent intent = new Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER);
        List<AppEntry> out = new ArrayList<>();
        List<String> seen = new ArrayList<>();
        for (ResolveInfo info : pm.queryIntentActivities(intent, 0)) {
            if (info.activityInfo == null) continue;
            String pkg = info.activityInfo.packageName;
            if (seen.contains(pkg)) continue;
            seen.add(pkg);
            CharSequence label = info.loadLabel(pm);
            out.add(new AppEntry(label == null ? pkg : label.toString(), pkg));
        }
        return out;
    }

    public static final class OpenResult {
        public final boolean ok;
        public final boolean notFound;
        public final String label;
        public final String packageName;
        public final String error;
        OpenResult(boolean ok, boolean notFound, String label, String packageName, String error) {
            this.ok = ok; this.notFound = notFound; this.label = label;
            this.packageName = packageName; this.error = error;
        }
    }

    /**
     * Opens an app by name: an exact label first (any of the alternatives), then a label
     * that starts with the name, then the shortest label containing it. A tie at the last
     * step is refused with the candidates rather than guessed.
     */
    public OpenResult openApp(List<String> names) {
        if (!AppState.isArmed()) return new OpenResult(false, false, null, null, Waits.STOPPED);
        List<AppEntry> apps = launcherApps();
        AppEntry chosen = null;
        for (int pass = 0; pass < 3 && chosen == null; pass++) {
            List<AppEntry> tied = new ArrayList<>();
            int shortest = Integer.MAX_VALUE;
            for (String name : names) {
                String wanted = ScreenLogic.fold(name);
                if (wanted.isEmpty()) continue;
                for (AppEntry app : apps) {
                    String label = ScreenLogic.fold(app.label);
                    boolean match = pass == 0 ? label.equals(wanted)
                            : pass == 1 ? label.startsWith(wanted) : label.contains(wanted);
                    if (!match) continue;
                    if (pass == 0) { chosen = app; break; }
                    if (label.length() < shortest) { shortest = label.length(); tied.clear(); tied.add(app); }
                    else if (label.length() == shortest && !tied.contains(app)) tied.add(app);
                }
                if (chosen != null) break;
                if (!tied.isEmpty()) break;   // the first alternative that matches anything decides
            }
            if (chosen == null && tied.size() == 1) chosen = tied.get(0);
            if (chosen == null && tied.size() > 1) {
                StringBuilder names2 = new StringBuilder();
                for (int i = 0; i < Math.min(5, tied.size()); i++) {
                    if (i > 0) names2.append(", ");
                    names2.append(tied.get(i).label);
                }
                return new OpenResult(false, false, null, null,
                        "more than one app matches that name: " + names2 + ". Use the full name under the icon.");
            }
        }
        if (chosen == null) {
            return new OpenResult(false, true, null, null, "no launcher app is called that");
        }
        // The one place an app name becomes a package, so the one place an open is
        // judged: phone.open and a plan's OPEN both come through here, and a blocked
        // target is refused before anything is launched.
        String refused = AppPolicyStore.refusalCode(this, "phone.open", chosen.packageName);
        if (refused != null) {
            return new OpenResult(false, false, chosen.label, chosen.packageName,
                    AppPolicy.refusalMessage(refused));
        }
        Intent launch = getPackageManager().getLaunchIntentForPackage(chosen.packageName);
        if (launch == null) {
            return new OpenResult(false, true, chosen.label, chosen.packageName,
                    "that app has no launcher screen");
        }
        launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED);
        try {
            startActivity(launch);
        } catch (RuntimeException e) {
            return new OpenResult(false, false, chosen.label, chosen.packageName,
                    "Android refused to start that app");
        }
        return new OpenResult(true, false, chosen.label, chosen.packageName, null);
    }

    // ----------------------------------------------------------------- typing

    public static final class TypeResult {
        public boolean ok;
        public String method;                 // set_text | paste
        public boolean committed;             // the field was read back and holds the text
        public boolean cleared;
        public boolean pasteboardChanged;
        public String stage;                  // focus | insert | verify
        public String error;
        public String verify;                 // why committed is what it is, when it is not plain
    }

    /** The field typing goes to: the focused editable, else the only editable on screen. */
    AccessibilityNodeInfo editableField() {
        AccessibilityNodeInfo focused = findFocus(AccessibilityNodeInfo.FOCUS_INPUT);
        if (focused != null && focused.isEditable()) return focused;
        List<AccessibilityNodeInfo> editables = new ArrayList<>();
        for (Entry entry : entries()) {
            if (!entry.item.editable) continue;
            if (entry.node.isFocused()) return entry.node;
            editables.add(entry.node);
        }
        if (editables.size() == 1) {
            AccessibilityNodeInfo only = editables.get(0);
            only.performAction(AccessibilityNodeInfo.ACTION_FOCUS);
            return only;
        }
        return null;
    }

    private static String fieldText(AccessibilityNodeInfo node) {
        if (node == null || node.isPassword() || node.isShowingHintText() || node.getText() == null) return "";
        return node.getText().toString();
    }

    private static boolean setText(AccessibilityNodeInfo node, String value) {
        Bundle args = new Bundle();
        args.putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, value);
        return node.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args);
    }

    private static void setSelection(AccessibilityNodeInfo node, int start, int end) {
        Bundle args = new Bundle();
        args.putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_START_INT, start);
        args.putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_END_INT, end);
        node.performAction(AccessibilityNodeInfo.ACTION_SET_SELECTION, args);
    }

    /**
     * Puts text in the focused field — Korean, emoji and newlines included, which is the
     * whole reason the iPhone version needs a keyboard extension and a clipboard hop.
     * The text is spliced in at the cursor, replacing any selection, unless {@code clear}
     * asks for the field to hold exactly this. Then the field is read back: committed
     * means seen, not sent.
     */
    public TypeResult typeText(String text, boolean clear) {
        TypeResult result = new TypeResult();
        if (!AppState.isArmed()) { result.stage = "focus"; result.error = Waits.STOPPED; return result; }
        AccessibilityNodeInfo node = editableField();
        if (node == null) {
            result.stage = "focus";
            result.error = "no text field has the focus. Tap the field first, or pass x,y or a label.";
            return result;
        }
        boolean password = node.isPassword();
        // A password field cannot be read, so its old content cannot be kept: it is replaced.
        boolean replace = clear || password;
        result.cleared = replace;
        String before = fieldText(node);
        int start = node.getTextSelectionStart();
        int end = node.getTextSelectionEnd();
        if (start < 0 || end < start || end > before.length()) { start = before.length(); end = before.length(); }
        String wanted = replace ? text : before.substring(0, start) + text + before.substring(end);
        int cursor = replace ? text.length() : start + text.length();

        result.method = "set_text";
        boolean acted = setText(node, wanted);
        if (acted) setSelection(node, cursor, cursor);
        Waits.sleep(150);
        String after = readBack(node);

        if (!password && !holds(after, wanted, text, replace) && after.equals(before)) {
            // The node took the action and did nothing, or refused it (some web views and
            // custom editors do). Nothing was inserted, so a paste cannot duplicate it.
            if (pasteInto(node, text, replace)) {
                result.method = "paste";
                result.pasteboardChanged = true;
                Waits.sleep(200);
                after = readBack(node);
                acted = true;
            }
        }
        if (password) {
            result.ok = acted;
            result.committed = false;
            result.verify = "password_field_unreadable";
            if (!acted) { result.stage = "insert"; result.error = "the password field refused the text"; }
            return result;
        }
        result.committed = holds(after, wanted, text, replace);
        result.ok = acted;
        if (!acted) {
            result.stage = "insert";
            result.error = "the field refused both setting and pasting the text";
        } else if (!result.committed) {
            result.stage = "verify";
            result.verify = "field_does_not_hold_the_text";
        }
        return result;
    }

    private static boolean holds(String after, String wanted, String text, boolean replace) {
        if (after == null) return false;
        // An input filter may reformat what it was given (a phone number, a date), so the
        // exact string is the proof and containing the typed text is the weaker one.
        return after.equals(wanted) || after.contains(text);
    }

    private String readBack(AccessibilityNodeInfo node) {
        if (node.refresh()) return fieldText(node);
        AccessibilityNodeInfo again = editableField();
        return again == null ? "" : fieldText(again);
    }

    private boolean pasteInto(AccessibilityNodeInfo node, String text, boolean replace) {
        if (!AppState.isArmed()) return false;
        CountDownLatch done = new CountDownLatch(1);
        AtomicBoolean ok = new AtomicBoolean(false);
        new Handler(Looper.getMainLooper()).post(() -> {
            try {
                ClipboardManager clipboard = (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
                if (clipboard != null) {
                    clipboard.setPrimaryClip(ClipData.newPlainText("MuseDive", text));
                    ok.set(true);
                }
            } catch (RuntimeException ignored) {
                // Android may refuse clipboard writes from the background on some builds.
            }
            done.countDown();
        });
        try {
            if (!done.await(2, TimeUnit.SECONDS) || !ok.get()) return false;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        }
        if (replace) setSelection(node, 0, fieldText(node).length());
        return node.performAction(AccessibilityNodeInfo.ACTION_PASTE);
    }

    // ------------------------------------------------------------------- keys

    /**
     * One key or shortcut. Android gives an accessibility service no way to inject a key
     * event, so each name is carried out as the tree action that means the same thing, and
     * a name with no such action is refused by name rather than silently dropped.
     *
     * @return null when it was done, else why not
     */
    public String pressKey(String rawKey) {
        if (!AppState.isArmed()) return Waits.STOPPED;
        String key = rawKey.trim().toLowerCase(Locale.ROOT);
        AccessibilityNodeInfo field = editableField();
        switch (key) {
            case "enter": case "return":
                if (field == null) return "enter needs a focused text field on Android";
                if (field.performAction(
                        AccessibilityNodeInfo.AccessibilityAction.ACTION_IME_ENTER.getId())) return null;
                if (field.isMultiLine()) return insert(field, "\n");
                return "this field does not take an IME enter action; tap its own button instead";
            case "backspace": case "bksp":
                return field == null ? "backspace needs a focused text field" : erase(field, true);
            case "delete": case "del":
                return field == null ? "delete needs a focused text field" : erase(field, false);
            case "space":
                return field == null ? "space needs a focused text field" : insert(field, " ");
            case "tab":
                return moveFocus(field, View.FOCUS_DOWN);
            case "shift+tab":
                return moveFocus(field, View.FOCUS_UP);
            case "esc": case "escape":
                return back() ? null : "the system refused the back action";
            case "home":
                return home() ? null : "the system refused the home action";
            case "back":
                return back() ? null : "the system refused the back action";
            case "recents": case "app_switch": case "appswitch":
                return recents() ? null : "the system refused the recents action";
            case "notifications":
                return global(GLOBAL_ACTION_NOTIFICATIONS) ? null : "the system refused the notifications action";
            case "quick_settings": case "quicksettings":
                return global(GLOBAL_ACTION_QUICK_SETTINGS) ? null : "the system refused the quick settings action";
            case "cmd+a": case "ctrl+a": case "select_all":
                if (field == null) return "select all needs a focused text field";
                setSelection(field, 0, fieldText(field).length());
                return null;
            case "cmd+c": case "ctrl+c": case "copy":
                return field != null && field.performAction(AccessibilityNodeInfo.ACTION_COPY)
                        ? null : "nothing was copied (no selection, or the field refuses it)";
            case "cmd+x": case "ctrl+x": case "cut":
                return field != null && field.performAction(AccessibilityNodeInfo.ACTION_CUT)
                        ? null : "nothing was cut (no selection, or the field refuses it)";
            case "cmd+v": case "ctrl+v": case "paste":
                return field != null && field.performAction(AccessibilityNodeInfo.ACTION_PASTE)
                        ? null : "the field refused the paste";
            case "left": case "arrow_left":
                return cursor(field, -1, View.FOCUS_LEFT);
            case "right": case "arrow_right":
                return cursor(field, 1, View.FOCUS_RIGHT);
            case "up": case "arrow_up":
                return field == null ? (scroll(false) ? null : "nothing scrolled") : moveFocus(field, View.FOCUS_UP);
            case "down": case "arrow_down":
                return field == null ? (scroll(true) ? null : "nothing scrolled") : moveFocus(field, View.FOCUS_DOWN);
            case "page_up": case "pageup":
                return scroll(false) ? null : "nothing scrolled";
            case "page_down": case "pagedown":
                return scroll(true) ? null : "nothing scrolled";
            case "ctrl+space": case "cmd+space": case "globe":
                return "Android has no keyboard-language or search shortcut to send; "
                        + "text is inserted directly, so no language switch is needed";
            default:
                if (key.codePointCount(0, key.length()) == 1 && field != null) {
                    return insert(field, rawKey.trim());
                }
                return "unknown key on Android: " + rawKey + ". Supported: enter, backspace, delete, "
                        + "space, tab, shift+tab, esc, home, back, recents, notifications, quick_settings, "
                        + "ctrl+a/c/x/v (cmd+ too), left, right, up, down, page_up, page_down, or one character.";
        }
    }

    private String insert(AccessibilityNodeInfo field, String text) {
        TypeResult result = typeText(text, false);
        return result.ok ? null : result.error;
    }

    private String erase(AccessibilityNodeInfo field, boolean backwards) {
        if (field.isPassword()) return "a password field cannot be edited a character at a time here; "
                + "type the whole value again with clear=true";
        String value = fieldText(field);
        int start = field.getTextSelectionStart();
        int end = field.getTextSelectionEnd();
        if (start < 0 || end < start || end > value.length()) { start = value.length(); end = value.length(); }
        if (start == end) {
            if (backwards && start > 0) start = value.offsetByCodePoints(start, -1);
            else if (!backwards && end < value.length()) end = value.offsetByCodePoints(end, 1);
            else return null;   // at the end it would erase from: nothing to do, and that is not a failure
        }
        String wanted = value.substring(0, start) + value.substring(end);
        if (!setText(field, wanted)) return "the field refused the edit";
        setSelection(field, start, start);
        return null;
    }

    private String cursor(AccessibilityNodeInfo field, int by, int focusDirection) {
        if (field == null) return moveFocus(null, focusDirection);
        String value = fieldText(field);
        int at = field.getTextSelectionEnd();
        if (at < 0) at = value.length();
        int next = Math.max(0, Math.min(value.length(),
                by < 0 && at > 0 ? value.offsetByCodePoints(at, -1)
                        : by > 0 && at < value.length() ? value.offsetByCodePoints(at, 1) : at));
        setSelection(field, next, next);
        return null;
    }

    private String moveFocus(AccessibilityNodeInfo from, int direction) {
        AccessibilityNodeInfo start = from != null ? from : findFocus(AccessibilityNodeInfo.FOCUS_INPUT);
        if (start == null) {
            AccessibilityNodeInfo root = root();
            start = root;
        }
        if (start == null) return "there is no window to move the focus in";
        AccessibilityNodeInfo next = start.focusSearch(direction);
        if (next == null) return "nothing else takes the focus that way";
        if (next.performAction(AccessibilityNodeInfo.ACTION_FOCUS)) return null;
        return next.performAction(AccessibilityNodeInfo.ACTION_ACCESSIBILITY_FOCUS)
                ? null : "the next control refused the focus";
    }

    // ------------------------------------------------------------- screenshot

    public static final class Shot {
        public final byte[] jpeg;
        public final int imageWidth, imageHeight, displayWidth, displayHeight;
        public final double scale;            // image pixels per display pixel
        public final String error;
        Shot(byte[] jpeg, int iw, int ih, int dw, int dh, String error) {
            this.jpeg = jpeg; this.imageWidth = iw; this.imageHeight = ih;
            this.displayWidth = dw; this.displayHeight = dh;
            this.scale = dw <= 0 ? 1 : (double) iw / dw;
            this.error = error;
        }
        static Shot failed(String error, int[] size) { return new Shot(null, 0, 0, size[0], size[1], error); }
    }

    /**
     * A JPEG of the display, longest side {@code maxDimension}. Coordinates stay in display
     * pixels; the payload carries the scale so a point read off the image can be converted.
     * Android allows one accessibility screenshot a second, so a too-soon refusal is
     * waited out once.
     */
    public Shot screenshot(int maxDimension, double quality) {
        // The ring is for the person watching, never for the picture.
        TouchIndicator.clearNow();
        int[] size = displaySize();
        for (int attempt = 0; attempt < 2; attempt++) {
            CountDownLatch done = new CountDownLatch(1);
            AtomicReference<ScreenshotResult> got = new AtomicReference<>();
            AtomicReference<Integer> failure = new AtomicReference<>();
            try {
                takeScreenshot(Display.DEFAULT_DISPLAY, getMainExecutor(), new TakeScreenshotCallback() {
                    @Override public void onSuccess(ScreenshotResult result) { got.set(result); done.countDown(); }
                    @Override public void onFailure(int errorCode) { failure.set(errorCode); done.countDown(); }
                });
            } catch (RuntimeException e) {
                return Shot.failed("Android refused the screenshot: " + e.getClass().getSimpleName(), size);
            }
            try {
                if (!done.await(6, TimeUnit.SECONDS)) return Shot.failed("the screenshot did not arrive", size);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return Shot.failed("the screenshot was interrupted", size);
            }
            ScreenshotResult result = got.get();
            if (result == null) {
                int code = failure.get() == null ? -1 : failure.get();
                if (code == ERROR_TAKE_SCREENSHOT_INTERVAL_TIME_SHORT && attempt == 0) {
                    if (!Waits.sleep(1100)) return Shot.failed(Waits.STOPPED, size);
                    continue;
                }
                return Shot.failed(screenshotError(code), size);
            }
            return encode(result, maxDimension, quality, size);
        }
        return Shot.failed("the screenshot did not arrive", size);
    }

    private static String screenshotError(int code) {
        switch (code) {
            case ERROR_TAKE_SCREENSHOT_NO_ACCESSIBILITY_ACCESS:
                return "the accessibility service may not take screenshots (canTakeScreenshot is not declared, "
                        + "or the screen is secure)";
            case ERROR_TAKE_SCREENSHOT_INTERVAL_TIME_SHORT:
                return "Android allows one accessibility screenshot a second; try again";
            case ERROR_TAKE_SCREENSHOT_INVALID_DISPLAY:
                return "the display is not available for a screenshot";
            default:
                return "the screenshot failed (Android error " + code + "); a secure screen "
                        + "(banking, DRM, the lock screen) cannot be captured";
        }
    }

    private Shot encode(ScreenshotResult result, int maxDimension, double quality, int[] size) {
        HardwareBuffer buffer = result.getHardwareBuffer();
        Bitmap hardware = null;
        Bitmap bitmap = null;
        try {
            hardware = Bitmap.wrapHardwareBuffer(buffer, result.getColorSpace());
            if (hardware == null) return Shot.failed("the screenshot could not be read", size);
            bitmap = hardware.copy(Bitmap.Config.ARGB_8888, false);
            if (bitmap == null) return Shot.failed("the screenshot could not be copied", size);
            int longest = Math.max(bitmap.getWidth(), bitmap.getHeight());
            if (maxDimension > 0 && longest > maxDimension) {
                double factor = (double) maxDimension / longest;
                Bitmap scaled = Bitmap.createScaledBitmap(bitmap,
                        Math.max(1, (int) Math.round(bitmap.getWidth() * factor)),
                        Math.max(1, (int) Math.round(bitmap.getHeight() * factor)), true);
                if (scaled != bitmap) bitmap.recycle();
                bitmap = scaled;
            }
            int percent = (int) Math.round(Math.max(0.3, Math.min(0.85, quality)) * 100);
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            if (!bitmap.compress(Bitmap.CompressFormat.JPEG, percent, out)) {
                return Shot.failed("the screenshot could not be encoded", size);
            }
            return new Shot(out.toByteArray(), bitmap.getWidth(), bitmap.getHeight(), size[0], size[1], null);
        } catch (RuntimeException e) {
            return Shot.failed("the screenshot could not be read: " + e.getClass().getSimpleName(), size);
        } finally {
            if (bitmap != null && !bitmap.isRecycled()) bitmap.recycle();
            if (hardware != null && !hardware.isRecycled()) hardware.recycle();
            if (buffer != null) buffer.close();
        }
    }

    /** Our own package, so a caller can tell MuseDive itself is in front. */
    public String ownPackage() {
        return getPackageName();
    }
}

/** Waiting that notices the user's stop. Every long wait in this package goes through it. */
final class Waits {
    static final String STOPPED = "the user stopped MuseDive";

    private Waits() {}

    /** @return false when the app was disarmed (or the thread interrupted) during the wait */
    static boolean sleep(long millis) {
        long until = System.currentTimeMillis() + millis;
        while (true) {
            if (!AppState.isArmed()) return false;
            long left = until - System.currentTimeMillis();
            if (left <= 0) return true;
            try {
                Thread.sleep(Math.min(left, 50));
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return false;
            }
        }
    }
}
