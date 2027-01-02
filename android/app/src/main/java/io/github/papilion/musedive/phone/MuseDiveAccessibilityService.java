package io.github.papilion.musedive.phone;

import android.accessibilityservice.AccessibilityService;
import android.accessibilityservice.AccessibilityServiceInfo;
import android.accessibilityservice.GestureDescription;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.app.KeyguardManager;
import android.content.Intent;
import android.os.PowerManager;
import android.content.SharedPreferences;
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

import io.github.papilion.musedive.app.TapIndicator;
import io.github.papilion.musedive.core.AppState;

import java.io.ByteArrayOutputStream;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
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
    private volatile String lastWindowPackage;
    private volatile long lastWindowPackageAt = 0;
    private final Object eventSignal = new Object();

    @Override
    protected void onServiceConnected() {
        current = this;
        AccessibilityServiceInfo info = getServiceInfo();
        if (info != null) {
            info.notificationTimeout = 0;
            info.flags |= AccessibilityServiceInfo.FLAG_REPORT_VIEW_IDS
                    | AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS
                    // Samsung Settings switch rows mark their title/
                    // summary not important for accessibility; without
                    // this they never reach the tree (2027-01-01).
                    | AccessibilityServiceInfo.FLAG_INCLUDE_NOT_IMPORTANT_VIEWS;
            setServiceInfo(info);
        }
        // Warm the launcher-app cache off the critical path. The scan
        // measured 11,008 ms of an OPEN on the S23+ (v0.3.5 diagnostic:
        // resolveMs=11008, scanCached=false) because the first OPEN after
        // an update install paid for querying every launcher activity and
        // loading every label. The service reconnects after an update, so
        // prewarming here means that cost is paid in the background before
        // anyone asks to open an app.
        prewarmAppsAsync();
    }

    @Override
    public void onAccessibilityEvent(AccessibilityEvent event) {
        // Only that something happened, never what it said. The package
        // of a window-state change is kept: it is the cheapest possible
        // OPEN arrival signal (a volatile read, no tree IPC per poll),
        // and pollMs measured 1,182 ms of a 1,355 ms OPEN (v0.3.10).
        lastEventAt = System.currentTimeMillis();
        if (event != null
                && event.getEventType() == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED
                && event.getPackageName() != null) {
            lastWindowPackage = event.getPackageName().toString();
            lastWindowPackageAt = lastEventAt;
        }
        synchronized (eventSignal) { eventSignal.notifyAll(); }
    }

    /**
     * Waits until any accessibility event arrives after {@code sinceMs}
     * or the timeout passes. SEE/HOME polling used to sleep a fixed
     * 15 ms and re-walk the whole tree each time; waking on the event
     * that actually changes the screen removes both the sleep latency
     * and the wasted snapshots during a transition.
     */
    public boolean waitForEventSince(long sinceMs, long timeoutMs) {
        long until = System.currentTimeMillis() + timeoutMs;
        synchronized (eventSignal) {
            while (lastEventAt <= sinceMs) {
                long left = until - System.currentTimeMillis();
                if (left <= 0) return false;
                try { eventSignal.wait(left); }
                catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return false;
                }
            }
            return true;
        }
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

    private volatile int[] cachedSize;
    private volatile long cachedSizeAtMs;

    /** Physical display pixels, status and navigation bars included, as node bounds are.
     *  Cached for 1 s: clampX/clampY call this per path point (48 calls
     *  per scroll drag) and every snapshot/entry walk calls it too; the
     *  display only changes on rotation, which a 1 s cache still tracks. */
    public int[] displaySize() {
        int[] cached = cachedSize;
        long now = System.currentTimeMillis();
        if (cached != null && now - cachedSizeAtMs < 1000) return cached;
        int[] size = displaySizeUncached();
        cachedSize = size;
        cachedSizeAtMs = now;
        return size;
    }

    private int[] displaySizeUncached() {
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
        return entries(root());
    }

    /** Cheap: is there a readable tree right now, without walking it? */
    public boolean hasReadableRoot() {
        return root() != null;
    }

    /** off / locked / no_window / on — never collapse these into one error. */
    public String screenState() {
        boolean interactive = true;
        boolean locked = false;
        try {
            PowerManager pm = (PowerManager) getSystemService(Context.POWER_SERVICE);
            if (pm != null) interactive = pm.isInteractive();
            KeyguardManager km = (KeyguardManager) getSystemService(Context.KEYGUARD_SERVICE);
            if (km != null) locked = km.isKeyguardLocked();
        } catch (RuntimeException ignored) {
            // State unknown: fall through to the window check.
        }
        return ScreenLogic.classifyScreenState(interactive, locked, root() != null);
    }

    private List<Entry> entries(AccessibilityNodeInfo root) {
        List<Entry> out = new ArrayList<>();
        List<Entry> rowCandidates = new ArrayList<>();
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
                if (item != null) {
                    out.add(new Entry(item, node));
                } else if (node.isEnabled()
                        && (node.isClickable() || node.isCheckable())) {
                    // Empty-text row (a switch preference): keep it as
                    // a candidate for title synthesis below instead
                    // of dropping the row from the screen entirely.
                    Rect b = new Rect();
                    node.getBoundsInScreen(b);
                    if (b.width() > 0 && b.height() > 0
                            && b.right > 0 && b.bottom > 0
                            && b.left < size[0] && b.top < size[1]
                            && ScreenLogic.plausibleRowSynthesis(
                                    b.width(), b.height(), size[0], size[1],
                                    node.isClickable(), node.isCheckable())) {
                        rowCandidates.add(new Entry(new ScreenLogic.Item(
                                "", b.centerX(), b.centerY(), b.width(), b.height(),
                                node.isClickable() || node.isLongClickable(), false,
                                node.isFocused(), true, node.isCheckable(),
                                node.isChecked(), node.isSelected(), node.isScrollable(),
                                false, null), node));
                    }
                }
            }
            if (depth >= MAX_DEPTH) continue;
            for (int i = node.getChildCount() - 1; i >= 0; i--) {
                AccessibilityNodeInfo child = node.getChild(i);
                if (child != null) stack.push(new Object[]{child, depth + 1});
            }
        }
        // Synthesize a labelled item for each empty-text row from
        // its title child, smallest row first so a nested row wins
        // over its container in distinctSightings. The entry node
        // is the row itself, so a label tap ACTION_CLICKs the row
        // (detail entry for 무선 디버깅, toggle for a plain switch)
        // instead of gesturing at the title text.
        if (!rowCandidates.isEmpty()) {
            List<ScreenLogic.Item> texts = new ArrayList<>();
            for (Entry e : out) texts.add(e.item);
            rowCandidates.sort((a, b) -> Long.compare(
                    (long) a.item.w * a.item.h, (long) b.item.w * b.item.h));
            List<Entry> synthesized = new ArrayList<>();
            for (Entry row : rowCandidates) {
                ScreenLogic.Item title = ScreenLogic.rowTitleCandidate(row.item, texts);
                if (title == null) continue;
                ScreenLogic.Item item = new ScreenLogic.Item(
                        title.text, row.item.x, row.item.y, row.item.w, row.item.h,
                        row.item.clickable, false, row.item.focused, true,
                        row.item.checkable, row.item.checked, row.item.selected,
                        row.item.scrollable, false,
                        row.item.viewId != null ? row.item.viewId : title.viewId);
                synthesized.add(new Entry(item, row.node));
            }
            out.addAll(0, synthesized);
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

    // Short-lived snapshot cache: consecutive steps re-snapshot the same
    // resting screen (OPEN baseline -> SCROLL before, settle result ->
    // TAP find), each a full tree walk. A cached snapshot is served
    // only when no accessibility event has arrived since the walk
    // started and it is under 60 ms old, so any action effect (which
    // fires window/content events) invalidates it. Verification reads
    // that must not be served from cache use snapshotFresh().
    private volatile ScreenLogic.Snapshot cachedSnapshot;
    private volatile long cachedEventMark;
    private volatile long cachedAtMs;
    /** Entries of the walk that produced cachedSnapshot, for entryFor. */
    private volatile List<Entry> cachedEntries;
    private static volatile long snapshotCacheHits;
    private static volatile long snapshotCacheMisses;
    private static volatile long lastSnapshotWalkMs = -1;
    private static volatile long snapshotWalks;
    public static String snapshotCacheDiag() {
        return "hits=" + snapshotCacheHits + " misses=" + snapshotCacheMisses
                + " walks=" + snapshotWalks + " lastWalkMs=" + lastSnapshotWalkMs;
    }

    /** What is on screen now, or null when there is no window to read. */
    public ScreenLogic.Snapshot snapshot() {
        long now = System.currentTimeMillis();
        ScreenLogic.Snapshot cached = cachedSnapshot;
        if (cached != null && lastEventAt <= cachedEventMark
                && now - cachedAtMs < 60) {
            snapshotCacheHits++;
            return cached;
        }
        snapshotCacheMisses++;
        return snapshotFresh();
    }

    /** A snapshot that always walks the tree, cache or not. */
    public ScreenLogic.Snapshot snapshotFresh() {
        long walkStart = System.currentTimeMillis();
        long mark = lastEventAt;
        AccessibilityNodeInfo root = root();
        if (root == null) return null;
        CharSequence pkg = root.getPackageName();
        int[] size = displaySize();
        List<ScreenLogic.Item> items = new ArrayList<>();
        // Reuse the root already fetched: snapshot() runs in settle polls,
        // and a second root()/getWindows() round-trip per poll is pure cost.
        List<Entry> walked = entries(root);
        for (Entry entry : walked) items.add(entry.item);
        items = ScreenLogic.distinctSightings(items, size[0], size[1]);
        ScreenLogic.sortReadingOrder(items, size[1]);
        ScreenLogic.Snapshot result = new ScreenLogic.Snapshot(items, size[0], size[1],
                pkg == null ? null : pkg.toString(), System.currentTimeMillis());
        cachedSnapshot = result;
        cachedEntries = walked;
        cachedEventMark = mark;
        cachedAtMs = System.currentTimeMillis();
        lastSnapshotWalkMs = cachedAtMs - walkStart;
        snapshotWalks++;
        return result;
    }

    /**
     * Exact-match items for labels, found by the system's own text
     * search instead of a full tree walk. Positive-only shortcut for
     * SEE: a miss here proves nothing (hint-text labels, decoration),
     * so callers keep the full snapshot as the deciding read.
     */
    public List<ScreenLogic.Item> findExactItems(List<String> labels) {
        List<ScreenLogic.Item> hits = new ArrayList<>();
        AccessibilityNodeInfo root = root();
        if (root == null) return hits;
        int[] size = displaySize();
        java.util.Set<String> wanted = ScreenLogic.folded(labels);
        for (String label : labels) {
            if (label == null || label.trim().isEmpty()) continue;
            List<AccessibilityNodeInfo> found;
            try {
                found = root.findAccessibilityNodeInfosByText(label.trim());
            } catch (RuntimeException e) {
                continue;
            }
            if (found == null) continue;
            for (AccessibilityNodeInfo node : found) {
                if (!node.isVisibleToUser()) continue;
                ScreenLogic.Item item = itemOf(node, size);
                if (item != null && ScreenLogic.spellsOut(item.text, wanted)) hits.add(item);
            }
        }
        return ScreenLogic.distinctSightings(hits, size[0], size[1]);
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

    /**
     * Whether {@code pkg} is the app in front. The active window alone can
     * lag or name SystemUI during a launch transition, which used to read
     * as appNotOpened for an app that had in fact arrived; the topmost
     * application window is the same fact from the other side.
     */
    /**
     * Package families that are one app to the user but several packages to
     * Android. Measured on the S23+ (v0.3.5): OPEN 설정 resolved to
     * com.android.settings, but Settings had been left on its battery
     * sub-screen, whose foreground package is com.samsung.android.lool
     * (Device care). Exact-package polling therefore ran the full 6 s and
     * reported appNotOpened for an app that was already in front, twice in
     * a row (pollMs=6018, polls=95). Any member of the target's family in
     * front counts as arrival.
     */
    private static final List<Set<String>> PACKAGE_FAMILIES = Arrays.asList(
            new HashSet<>(Arrays.asList(
                    "com.android.settings",
                    "com.samsung.android.lool",
                    "com.samsung.android.settings",
                    "com.android.settings.intelligence")),
            new HashSet<>(Arrays.asList(
                    "com.android.vending",
                    "com.google.android.packageinstaller",
                    "com.android.packageinstaller")));

    /** The family {@code pkg} belongs to, or just itself. */
    static Set<String> packageFamily(String pkg) {
        if (pkg != null) {
            for (Set<String> family : PACKAGE_FAMILIES) {
                if (family.contains(pkg)) return family;
            }
        }
        return Collections.singleton(pkg);
    }

    public boolean isPackageInFront(String pkg) {
        if (pkg == null) return false;
        Set<String> family = packageFamily(pkg);
        AccessibilityNodeInfo active = getRootInActiveWindow();
        String activePkg = active == null || active.getPackageName() == null
                ? null : active.getPackageName().toString();
        if (activePkg != null && family.contains(activePkg)) return true;
        // Only consult the window list when the active window could be
        // lagging the launch (SystemUI, the launcher, our own app, or no
        // window at all). If another real app is active, the target is
        // not in front and a getWindows() pass per poll is pure cost —
        // OPEN polls this every 15 ms and pollMs measured 617-1,439 ms.
        if (activePkg != null
                && !activePkg.equals("com.android.systemui")
                && !activePkg.equals(getPackageName())
                && !activePkg.equals(homePackage())) {
            return false;
        }
        return family.contains(topApplicationPackage());
    }

    /**
     * True when a window-state event for {@code pkg} (or its family)
     * arrived at/after {@code sinceMs}: the app came to the front,
     * proven by the event stream instead of polling the tree.
     */
    public boolean windowEventArrived(String pkg, long sinceMs) {
        String seen = lastWindowPackage;
        return seen != null && lastWindowPackageAt >= sinceMs
                && packageFamily(pkg).contains(seen);
    }

    /** Whether {@code seen} is {@code pkg} or a member of its family. */
    public boolean packageInFamily(String seen, String pkg) {
        return seen != null && pkg != null && packageFamily(pkg).contains(seen);
    }

    /** Whether this entry (or a clickable ancestor) takes ACTION_CLICK. */
    public boolean entryClickable(Entry entry) {
        return entry != null
                && clickAncestor(entry.node, entry.item.x, entry.item.y) != null;
    }

    /**
     * Whether a node takes ACTION_CLICK. isClickable alone misses
     * Compose/React-Native semantics nodes that advertise the click
     * action without the clickable flag (v0.3.22: the Muse app's
     * browser-preview row reported clickable=false and a gesture on
     * its text did nothing, while a real click worked).
     */
    private static boolean supportsClick(AccessibilityNodeInfo node) {
        if (node == null || !node.isEnabled() || !node.isVisibleToUser()) return false;
        if (node.isClickable()) return true;
        try {
            for (AccessibilityNodeInfo.AccessibilityAction action : node.getActionList()) {
                if (action != null
                        && action.getId() == AccessibilityNodeInfo.ACTION_CLICK) return true;
            }
        } catch (RuntimeException ignored) {
            // A stale node: not clickable, the gesture fallback decides.
        }
        return false;
    }

    private static boolean supportsLongClick(AccessibilityNodeInfo node) {
        if (node == null || !node.isEnabled() || !node.isVisibleToUser()) return false;
        if (node.isLongClickable()) return true;
        try {
            for (AccessibilityNodeInfo.AccessibilityAction action : node.getActionList()) {
                if (action != null
                        && action.getId() == AccessibilityNodeInfo.ACTION_LONG_CLICK) return true;
            }
        } catch (RuntimeException ignored) {
            // Stale node, as above.
        }
        return false;
    }

    /**
     * The nearest ancestor (or the node itself) that takes
     * ACTION_CLICK for a tap at (x, y), or null. Walks the full tree
     * depth: the old 7-level cap stopped short of the clickable card
     * in deep Compose/RN hierarchies, leaving only the gesture, which
     * such rows may ignore. Bounds must contain the point and must
     * not be the whole window (see ScreenLogic.plausibleClickAncestor).
     */
    static final class ClickTarget {
        final AccessibilityNodeInfo node;
        final int depth;   // 0 = the node itself
        ClickTarget(AccessibilityNodeInfo node, int depth) {
            this.node = node; this.depth = depth;
        }
    }

    private ClickTarget clickAncestor(AccessibilityNodeInfo node, int x, int y) {
        return clickAncestor(node, x, y, null);
    }

    private ClickTarget clickAncestor(AccessibilityNodeInfo node, int x, int y,
                                      java.util.Set<String> excludeKeys) {
        int[] size = displaySize();
        Rect bounds = new Rect();
        for (int up = 0; node != null && up <= MAX_DEPTH; up++, node = node.getParent()) {
            if (!supportsClick(node)) continue;
            node.getBoundsInScreen(bounds);
            if (!bounds.contains(x, y)) continue;
            if (!ScreenLogic.plausibleClickAncestor(
                    bounds.width(), bounds.height(), size[0], size[1])) continue;
            if (excludeKeys != null && excludeKeys.contains(targetKey(node))) continue;
            return new ClickTarget(node, up);
        }
        return null;
    }

    /** Packages of all visible windows (application + system), for prompt detection. */
    public java.util.List<String> windowPackages() {
        java.util.List<String> out = new ArrayList<>();
        try {
            for (android.view.accessibility.AccessibilityWindowInfo w : getWindows()) {
                AccessibilityNodeInfo root = w.getRoot();
                if (root != null && root.getPackageName() != null) {
                    out.add(root.getPackageName().toString());
                }
            }
        } catch (RuntimeException ignored) {
            // Windows unavailable during a transition; caller polls again.
        }
        if (out.isEmpty()) {
            String fg = foregroundPackage();
            if (fg != null) out.add(fg);
        }
        return out;
    }

    /** Whether the system biometric prompt is showing right now. */
    public boolean biometricPromptVisible() {
        return ScreenLogic.biometricPromptVisible(windowPackages(), snapshot());
    }

    /** Foreground packages right now, for last_open diagnostics. */
    public String frontDiag() {
        AccessibilityNodeInfo active = getRootInActiveWindow();
        String activePkg = active == null || active.getPackageName() == null
                ? "-" : active.getPackageName().toString();
        String topPkg = topApplicationPackage();
        return "front=" + activePkg + " top=" + (topPkg == null ? "-" : topPkg);
    }

    /** Package of the topmost application window, or null. One getWindows pass. */
    String topApplicationPackage() {
        try {
            android.view.accessibility.AccessibilityWindowInfo best = null;
            for (android.view.accessibility.AccessibilityWindowInfo w : getWindows()) {
                if (w.getType() != android.view.accessibility.AccessibilityWindowInfo.TYPE_APPLICATION) continue;
                if (best == null || w.getLayer() > best.getLayer()) best = w;
            }
            AccessibilityNodeInfo root = best == null ? null : best.getRoot();
            return root == null || root.getPackageName() == null
                    ? null : root.getPackageName().toString();
        } catch (RuntimeException e) {
            return null;
        }
    }

    // --------------------------------------------------------------- settling

    public static final class Settled {
        public final ScreenLogic.Snapshot screen;
        public final boolean settled;
        /** Median content displacement first->last snapshot, or null. */
        public final Integer movedPx;
        Settled(ScreenLogic.Snapshot screen, boolean settled) {
            this(screen, settled, null);
        }
        Settled(ScreenLogic.Snapshot screen, boolean settled, Integer movedPx) {
            this.screen = screen; this.settled = settled; this.movedPx = movedPx;
        }
    }

    /**
     * Settle timings, tightened for speed (v0.3.6): every plan step paid
     * the 300 ms quiet window at least twice (look + afterAction), which
     * is how SCROLL measured ~1.4 s and SEE ~2.2 s on the S23+ even when
     * the screen was already at rest. 150 ms of quiet still spans several
     * frames of an animation; the caps only bound a screen that never
     * rests. FIRST_CHANGE keeps its grace: an app that has not answered
     * yet must not read as settled.
     */
    public static final long FIRST_CHANGE_MS = 200;
    public static final long QUIET_MS = 40;
    public static final long SETTLE_CAP_MS = 900;

    /**
     * Waits for the tree to stop changing. {@code before} is the screen an action was taken
     * on: until something differs from it, a quiet screen may only mean the app has not
     * answered yet, so the first-change grace applies. {@code alreadyWaited} is for a plan
     * that has already seen its effect. Returns the latest screen either way.
     */
    public Settled settle(ScreenLogic.Snapshot before, long capMs, boolean alreadyWaited) {
        return settle(before, capMs, alreadyWaited, QUIET_MS, FIRST_CHANGE_MS);
    }

    /**
     * Settle with caller-chosen quiet/first-change windows. SCROLL and OPEN
     * pass shorter ones: their effect is already proven another way (the
     * gesture completed; the package is in front), and the next step
     * waits for its own label, so the full quiet window there is pure
     * step time — SCROLL measured 1.18-2.48 s and OPEN's settle 175 ms
     * of a 1,034 ms total on the S23+ (v0.3.6).
     */
    public Settled settle(ScreenLogic.Snapshot before, long capMs, boolean alreadyWaited,
                          long quietMs, long firstChangeMs) {
        long start = System.currentTimeMillis();
        String beforePrint = before == null ? null : before.fingerprint();
        ScreenLogic.Snapshot latest = snapshot();
        ScreenLogic.Snapshot first = latest;
        String print = latest == null ? null : latest.fingerprint();
        long quietSince = start;
        long lastSnapshotAt = System.currentTimeMillis();
        // Event-driven, not 8 ms sleep + full tree walk: the old loop
        // snapshotted back-to-back through every transition, competing
        // with the app being waited for. Now a snapshot is taken when
        // an accessibility event says the screen changed, plus one
        // final verification snapshot at the ready time — so a change
        // that produced no event is still caught before "settled" is
        // said, and the quiet/first-change/cap semantics are identical.
        while (true) {
            long now = System.currentTimeMillis();
            boolean changed = alreadyWaited || beforePrint == null
                    || (print != null && !print.equals(beforePrint));
            long ready = changed ? quietSince + quietMs : start + firstChangeMs;
            if (now >= start + capMs) return new Settled(latest, false, ScreenLogic.medianVerticalDisplacement(first, latest));
            if (latest != null && now >= ready) {
                if (lastSnapshotAt >= ready) return new Settled(latest, true, ScreenLogic.medianVerticalDisplacement(first, latest));
                // Fresh, never cache: this is the silent-change check.
                ScreenLogic.Snapshot verify = snapshotFresh();
                lastSnapshotAt = System.currentTimeMillis();
                if (verify == null) return new Settled(latest, true, ScreenLogic.medianVerticalDisplacement(first, latest));
                String verifyPrint = verify.fingerprint();
                if (verifyPrint.equals(print)) return new Settled(verify, true, ScreenLogic.medianVerticalDisplacement(first, verify));
                print = verifyPrint;
                latest = verify;
                quietSince = lastSnapshotAt;
                continue;
            }
            if (!AppState.isArmed()) return new Settled(latest, false, ScreenLogic.medianVerticalDisplacement(first, latest));
            long mark = lastEventAt;
            long waitMs = Math.max(1, Math.min(50,
                    Math.min(ready, start + capMs) - now));
            if (!waitForEventSince(mark, waitMs)) {
                if (Thread.currentThread().isInterrupted()) {
                    return new Settled(latest, false, ScreenLogic.medianVerticalDisplacement(first, latest));
                }
                continue; // silent interval: ready/cap checks above decide
            }
            ScreenLogic.Snapshot next = snapshot();
            lastSnapshotAt = System.currentTimeMillis();
            if (next == null) continue;
            String nextPrint = next.fingerprint();
            if (!nextPrint.equals(print)) {
                print = nextPrint;
                quietSince = lastSnapshotAt;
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
        /** Ancestor depth that took ACTION_CLICK (0 = node itself), -1 for a gesture. */
        public final int ancestorDepth;
        /** Bounds+class of the node that took the action, to exclude on retry. */
        public final String targetKey;
        TapResult(boolean ok, int x, int y, String how, String error) {
            this(ok, x, y, how, error, -1, null);
        }
        TapResult(boolean ok, int x, int y, String how, String error, int ancestorDepth) {
            this(ok, x, y, how, error, ancestorDepth, null);
        }
        TapResult(boolean ok, int x, int y, String how, String error, int ancestorDepth,
                  String targetKey) {
            this.ok = ok; this.x = x; this.y = y; this.how = how; this.error = error;
            this.ancestorDepth = ancestorDepth; this.targetKey = targetKey;
        }
        static TapResult failed(String error) { return new TapResult(false, 0, 0, null, error); }
    }

    /** A dispatched gesture awaiting its callback: completed/cancelled/timeout. */
    public static final class GestureRun {
        final CountDownLatch done = new CountDownLatch(1);
        final AtomicBoolean completed = new AtomicBoolean(false);
        final boolean sent;
        final long durationMs;
        GestureRun(boolean sent, long durationMs) { this.sent = sent; this.durationMs = durationMs; }
        /** completed | cancelled | timeout | not_sent */
        public String awaitOutcome() {
            if (!sent) return "not_sent";
            try {
                if (!done.await(durationMs + 800, TimeUnit.MILLISECONDS)) return "timeout";
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return "timeout";
            }
            return completed.get() ? "completed" : "cancelled";
        }
    }

    public GestureRun gestureAsync(Path path, long durationMs) {
        if (!AppState.isArmed()) return new GestureRun(false, durationMs);
        GestureDescription description = new GestureDescription.Builder()
                .addStroke(new GestureDescription.StrokeDescription(path, 0, Math.max(1, durationMs)))
                .build();
        GestureRun run = new GestureRun(true, durationMs);
        boolean sent = dispatchGesture(description, new GestureResultCallback() {
            @Override public void onCompleted(GestureDescription d) {
                run.completed.set(true); run.done.countDown();
            }
            @Override public void onCancelled(GestureDescription d) { run.done.countDown(); }
        }, null);
        return sent ? run : new GestureRun(false, durationMs);
    }

    /** One gesture, waited for. False when the system refused or cancelled it. */
    public boolean gesture(Path path, long durationMs) {
        return "completed".equals(gestureAsync(path, durationMs).awaitOutcome());
    }

    private static Path point(float x, float y) {
        Path path = new Path();
        path.moveTo(x, y);
        // A moveTo-only path can be dropped as a zero-length stroke
        // by some input pipelines; an explicit segment to the same
        // point is the tap shape the platform examples use.
        path.lineTo(x, y);
        return path;
    }

    private int clampX(double x) { return (int) Math.max(2, Math.min(displaySize()[0] - 2, Math.round(x))); }
    private int clampY(double y) { return (int) Math.max(2, Math.min(displaySize()[1] - 2, Math.round(y))); }

    /** A raw touch gesture at a point: double tap, long press, or the
     *  fallback when no node takes ACTION_CLICK. */
    public TapResult gesturePoint(double rawX, double rawY, boolean doubleTap,
                                  long longPressMs) {
        int x = clampX(rawX);
        int y = clampY(rawY);
        // Dispatch BEFORE showing the indicator: the bubble window is
        // touchable until the indicator's NOT_TOUCHABLE flag lands on
        // the main thread, and a gesture racing that move can hit the
        // bubble instead of the app (cancelled/no-response taps,
        // 2026-12-30). The disc still shows at the point, held after.
        String outcome;
        if (longPressMs >= 100) {
            GestureRun run = gestureAsync(point(x, y), Math.min(2000, longPressMs));
            TapIndicator.show(this, x, y, foregroundPackage());
            outcome = run.awaitOutcome();
        } else {
            GestureRun run = gestureAsync(point(x, y), 80);
            TapIndicator.show(this, x, y, foregroundPackage());
            outcome = run.awaitOutcome();
            if ("completed".equals(outcome) && doubleTap) {
                Waits.sleep(100);
                outcome = gestureAsync(point(x, y), 80).awaitOutcome();
            }
        }
        if ("completed".equals(outcome)) return new TapResult(true, x, y, "gesture", null);
        if (!AppState.isArmed()) return TapResult.failed(Waits.STOPPED);
        // Cancelled/timeout is not proof nothing happened (the app may
        // have opened); the caller checks the screen before failing.
        return TapResult.failed("gesture " + outcome);
    }

    /**
     * ACTION_CLICK on the entry's nearest clickable ancestor, or null
     * when there is none or every candidate refuses (stale node). The
     * caller then falls back to the gesture; a refused click is not an
     * attempt that could have had an effect.
     */
    public TapResult clickEntry(Entry entry) { return clickEntry(entry, null); }

    /** As clickEntry, skipping targets already tried without effect. */
    public TapResult clickEntry(Entry entry, java.util.Set<String> excludeKeys) {
        if (!AppState.isArmed() || entry == null) return null;
        int x = entry.item.x;
        int y = entry.item.y;
        AccessibilityNodeInfo node = entry.node;
        for (int up = 0; node != null && up <= MAX_DEPTH; up++, node = node.getParent()) {
            ClickTarget target = clickAncestor(node, x, y, excludeKeys);
            if (target == null) return null;
            TapIndicator.show(this, x, y, foregroundPackage());
            if (target.node.performAction(AccessibilityNodeInfo.ACTION_CLICK)) {
                return new TapResult(true, x, y, "click", null, up + target.depth,
                        targetKey(target.node));
            }
            node = target.node;
            up += target.depth;
        }
        return null;
    }

    static String targetKey(AccessibilityNodeInfo node) {
        Rect b = new Rect();
        node.getBoundsInScreen(b);
        CharSequence cls = node.getClassName();
        return b.left + "," + b.top + "," + b.right + "," + b.bottom + "/"
                + (cls == null ? "" : cls);
    }

    /**
     * ACTION_CLICK for a coordinate tap: hit-test the tree for nodes
     * containing the point (smallest first, so a label/icon inside a
     * card wins over the card), then each candidate's clickable
     * ancestor. Null when nothing at the point takes a click. Before
     * v0.3.22 a coordinate tap was always a gesture, which rows that
     * only answer ACTION_CLICK simply ignored.
     */
    public TapResult clickPoint(double rawX, double rawY) {
        return clickPoint(rawX, rawY, null);
    }

    public TapResult clickPoint(double rawX, double rawY, java.util.Set<String> excludeKeys) {
        return pointAction(rawX, rawY, false, excludeKeys);
    }

    /** ACTION_LONG_CLICK at a point (coordinate long-press parity with label). */
    public TapResult longClickPoint(double rawX, double rawY, java.util.Set<String> excludeKeys) {
        return pointAction(rawX, rawY, true, excludeKeys);
    }

    public TapResult longClickEntry(Entry entry, java.util.Set<String> excludeKeys) {
        if (!AppState.isArmed() || entry == null) return null;
        int x = entry.item.x, y = entry.item.y;
        AccessibilityNodeInfo node = entry.node;
        for (int up = 0; node != null && up <= MAX_DEPTH; up++, node = node.getParent()) {
            if (!supportsLongClick(node)) continue;
            Rect b = new Rect(); node.getBoundsInScreen(b);
            if (!b.contains(x, y)) continue;
            if (excludeKeys != null && excludeKeys.contains(targetKey(node))) continue;
            TapIndicator.show(this, x, y, foregroundPackage());
            if (node.performAction(AccessibilityNodeInfo.ACTION_LONG_CLICK)) {
                return new TapResult(true, x, y, "long_click", null, up, targetKey(node));
            }
        }
        return null;
    }

    /** Last coordinate hit-test outcome, for tap_diag. No screen text. */
    private static volatile String lastPointDiag = "never hit-tested";
    public static String lastPointDiag() { return lastPointDiag; }

    private TapResult pointAction(double rawX, double rawY, boolean longClick,
                                  java.util.Set<String> excludeKeys) {
        if (!AppState.isArmed()) return null;
        int x = clampX(rawX);
        int y = clampY(rawY);
        AccessibilityNodeInfo root = root();
        if (root == null) return null;
        List<AccessibilityNodeInfo> candidates = new ArrayList<>();
        Deque<Object[]> stack = new ArrayDeque<>();
        stack.push(new Object[]{root, 0});
        Rect bounds = new Rect();
        int seen = 0;
        while (!stack.isEmpty() && seen < MAX_NODES) {
            Object[] frame = stack.pop();
            AccessibilityNodeInfo node = (AccessibilityNodeInfo) frame[0];
            int depth = (Integer) frame[1];
            seen++;
            if (node.isVisibleToUser()) {
                node.getBoundsInScreen(bounds);
                if (bounds.width() > 0 && bounds.height() > 0 && bounds.contains(x, y)) {
                    candidates.add(node);
                }
            }
            if (depth >= MAX_DEPTH) continue;
            for (int i = node.getChildCount() - 1; i >= 0; i--) {
                AccessibilityNodeInfo child = node.getChild(i);
                if (child != null) stack.push(new Object[]{child, depth + 1});
            }
        }
        // Resolve each candidate to its action ancestor first, then try
        // the smallest ancestor (the actual button/row) first — smallest
        // candidate first could pick a decorative child whose ancestor
        // is a big container that swallows the click with no effect.
        java.util.Map<String, ClickTarget> byKey = new java.util.LinkedHashMap<>();
        for (AccessibilityNodeInfo candidate : candidates) {
            ClickTarget target = longClick
                    ? longClickAncestor(candidate, x, y, excludeKeys)
                    : clickAncestor(candidate, x, y, excludeKeys);
            if (target != null) byKey.putIfAbsent(targetKey(target.node), target);
        }
        List<ClickTarget> targets = new ArrayList<>(byKey.values());
        targets.sort((a, b) -> {
            Rect ra = new Rect(); a.node.getBoundsInScreen(ra);
            Rect rb = new Rect(); b.node.getBoundsInScreen(rb);
            return Long.compare((long) ra.width() * ra.height(),
                    (long) rb.width() * rb.height());
        });
        int triedCount = 0;
        int refused = 0;
        for (ClickTarget target : targets) {
            if (triedCount++ >= 12) break;
            TapIndicator.show(this, x, y, foregroundPackage());
            int action = longClick ? AccessibilityNodeInfo.ACTION_LONG_CLICK
                    : AccessibilityNodeInfo.ACTION_CLICK;
            if (target.node.performAction(action)) {
                lastPointDiag = "point=" + x + "," + y + " candidates=" + candidates.size()
                        + " targets=" + targets.size() + " refused=" + refused
                        + " hit=" + targetKey(target.node);
                return new TapResult(true, x, y, longClick ? "long_click" : "click",
                        null, target.depth, targetKey(target.node));
            }
            refused++;
        }
        // No clickable ancestor took the action: record why, so a
        // gesture-only tap on a switch row is diagnosable from the
        // result instead of guess-patched (2027-01-01).
        String smallest = "-";
        long smallestArea = Long.MAX_VALUE;
        for (AccessibilityNodeInfo candidate : candidates) {
            Rect b = new Rect();
            candidate.getBoundsInScreen(b);
            long area = (long) b.width() * b.height();
            if (area < smallestArea) {
                smallestArea = area;
                smallest = targetKey(candidate)
                        + " clickable=" + candidate.isClickable()
                        + " checkable=" + candidate.isCheckable()
                        + " enabled=" + candidate.isEnabled();
            }
        }
        lastPointDiag = "point=" + x + "," + y + " candidates=" + candidates.size()
                + " targets=" + targets.size() + " refused=" + refused
                + " smallest=" + smallest;
        return null;
    }

    private ClickTarget longClickAncestor(AccessibilityNodeInfo node, int x, int y,
                                          java.util.Set<String> excludeKeys) {
        int[] size = displaySize();
        Rect bounds = new Rect();
        for (int up = 0; node != null && up <= MAX_DEPTH; up++, node = node.getParent()) {
            if (!supportsLongClick(node)) continue;
            node.getBoundsInScreen(bounds);
            if (!bounds.contains(x, y)) continue;
            if (!ScreenLogic.plausibleClickAncestor(
                    bounds.width(), bounds.height(), size[0], size[1])) continue;
            if (excludeKeys != null && excludeKeys.contains(targetKey(node))) continue;
            return new ClickTarget(node, up);
        }
        return null;
    }

    /**
     * Tap a point: a single tap prefers ACTION_CLICK on the control at
     * the point (or its clickable ancestor) and falls back to the
     * gesture; double tap and long press stay gestures.
     */
    public TapResult tapPoint(double rawX, double rawY, boolean doubleTap, long longPressMs) {
        if (!doubleTap && longPressMs < 100) {
            TapResult clicked = clickPoint(rawX, rawY);
            if (clicked != null) return clicked;
        }
        if (longPressMs >= 100) {
            TapResult longClicked = longClickPoint(rawX, rawY, null);
            if (longClicked != null) return longClicked;
        }
        return gesturePoint(rawX, rawY, doubleTap, longPressMs);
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
        if (doubleTap) return gesturePoint(x, y, true, 0);
        if (longPressMs >= 100) {
            TapResult longClicked = longClickEntry(entry, null);
            if (longClicked != null) return longClicked;
            return gesturePoint(x, y, false, longPressMs);
        }
        TapResult clicked = clickEntry(entry);
        if (clicked != null) return clicked;
        // Nothing in the tree takes a click (a canvas, a web view): touch it.
        return gesturePoint(x, y, false, 0);
    }

    /** Entries matching a label the way phone.tap searches, in reading order. */
    public List<Entry> findLabel(String label) {
        List<Entry> all = entries();
        ScreenLogic.Snapshot screen = snapshotOf(all);
        return entriesFor(all, ScreenLogic.labelMatches(screen, label));
    }

    /** The entry still showing an item a snapshot found, for a plan's TAP.
     *  Reuses the retained entries of the last snapshot walk when no
     *  accessibility event has arrived since it started (the screen the
     *  item came from is unchanged, so its node is the same node);
     *  TAP used to pay a second full tree walk here (entryMs in
     *  last_tap). A stale node, if any, refuses ACTION_CLICK and
     *  tapEntry falls back to the gesture, as before. */
    public Entry entryFor(ScreenLogic.Item wanted) {
        List<Entry> pool = cachedEntries;
        if (pool == null || lastEventAt > cachedEventMark) pool = entries();
        Entry best = null;
        long bestDistance = Long.MAX_VALUE;
        for (Entry entry : pool) {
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
        Path path = new Path();
        path.moveTo(clampX(fromX), clampY(fromY));
        path.lineTo(clampX(toX), clampY(toY));
        return gesture(path, Math.max(60, Math.min(1500, durationMs)));
    }

    /** Method/drag of the most recent scroll, for device.health. No screen text. */
    private static volatile String lastScrollDiag = "never scrolled";
    public static String lastScrollDiag() { return lastScrollDiag; }
    public static void recordScrollDiag(String diag) { lastScrollDiag = diag; }

    /** Drag distance of a full SCROLL, as a fraction of screen height. */
    public static final double SCROLL_DRAG_FRACTION = 0.58;
    /** Drag distance of an edge-item nudge, as a fraction of screen height. */
    public static final double SCROLL_NUDGE_FRACTION = 0.34;

    public boolean scroll(boolean down) {
        return scroll(down, SCROLL_DRAG_FRACTION);
    }

    /**
     * Scroll by a controlled drag, not a page action. Calibration from the
     * S23+ measurements, because both directions of error are on record:
     * ACTION_SCROLL_FORWARD moved 64% of screen height; the v0.3.5 eased
     * drag at dragPct=48 moved 68% (release fling adds roughly 1.4x); the
     * v0.3.6 drag at dragPct=84 with an accelerating (fling-heavy) profile
     * overshot the whole Settings list to the bottom and the following
     * TAP 배터리 found nothing. So the drag distance is now an explicit
     * fraction of screen height (58% for a full scroll, targeting a
     * 70-85% content move with the quick-start soft release below), centred in the
     * scrollable node's band and clamped inside it — never the whole
     * band, and never ACTION_SCROLL_DOWN/UP, whose page size is the
     * node's choice and cannot be asked for less. The plain node action
     * (measured 64%) is only the fallback when the gesture is refused.
     * Actual content movement is measured by the caller (PlanExecutor)
     * into last_scroll; dragPx here is the finger distance, honestly
     * labelled, not the content distance.
     */
    /** The largest scrollable node that is not shade-like, with its bounds. */
    private static final class ScrollTarget {
        final AccessibilityNodeInfo node;
        final Rect bounds;
        ScrollTarget(AccessibilityNodeInfo node, Rect bounds) {
            this.node = node; this.bounds = bounds;
        }
    }

    private ScrollTarget findScrollTarget(int[] size) {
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
                    // Skip containers that start in the status-bar strip and
                    // cover (nearly) the whole screen: asking one of those
                    // to scroll is what pulled the notification shade down
                    // instead of scrolling the list under it.
                    boolean shadeLike = b.top < size[1] * 0.04
                            && b.height() > size[1] * 0.92;
                    long area = (long) b.width() * b.height();
                    if (!shadeLike && area > bestArea) {
                        bestArea = area; best = node; bestBounds = new Rect(b);
                    }
                }
                for (int i = 0; i < node.getChildCount(); i++) {
                    AccessibilityNodeInfo child = node.getChild(i);
                    if (child != null) stack.push(child);
                }
            }
        }
        return best == null ? null : new ScrollTarget(best, bestBounds);
    }

    /**
     * Scroll target, retrying briefly when none is found. Intermittent
     * node=none on the S23+ (v0.3.13, 2 of 5 runs) correlates with a
     * fast OPEN: the list's scrollable node is not in the tree yet when
     * SCROLL runs. Waiting ~400 ms for it beats a blind generic drag.
     * Only the failure path pays; a found node returns immediately.
     */
    private ScrollTarget findScrollTargetRetry(int[] size) {
        ScrollTarget target = findScrollTarget(size);
        for (int i = 0; target == null && i < 8; i++) {
            if (!Waits.sleep(50)) break;
            target = findScrollTarget(size);
        }
        return target;
    }

    private void closeShadeIfOpen() {
        // A shade left open by an earlier gesture would take the scroll
        // itself; close it first so the scroll reaches the app.
        if ("com.android.systemui".equals(foregroundPackage())) {
            back();
            Waits.sleep(250);
        }
    }

    /**
     * Band the finger may travel in. The top is kept at or below 20% of
     * screen height: Settings carries an app bar, a search field and a
     * recommendation banner (수면 충전 제한, measured v0.3.7) in roughly
     * the top fifth, and a drag that starts or ends up there can be
     * consumed by that chrome instead of the list. The drag distance is
     * the requested fraction of screen height, centred in the band and
     * shortened to fit it — the band is a limit, not the distance
     * (using the whole band was the v0.3.6 overshoot).
     *
     * @return {bandTop, bandBottom, x}
     */
    private double[] scrollBand(ScrollTarget target, int[] size, double xFraction) {
        double bandTop, bandBottom, x;
        if (target != null && target.bounds.height() > size[1] * 0.3) {
            bandTop = Math.max(size[1] * 0.20,
                    target.bounds.top + target.bounds.height() * 0.03);
            bandBottom = Math.min(size[1] * 0.94,
                    target.bounds.bottom - target.bounds.height() * 0.03);
            double wantedX = target.bounds.left + target.bounds.width() * xFraction;
            x = Math.max(size[0] * 0.2, Math.min(size[0] * 0.8, wantedX));
        } else {
            bandTop = size[1] * 0.20;
            bandBottom = size[1] * 0.92;
            x = size[0] * xFraction;
        }
        return new double[]{bandTop, bandBottom, x};
    }

    public boolean scroll(boolean down, double dragFraction) {
        if (!AppState.isArmed()) return false;
        long start = System.currentTimeMillis();
        closeShadeIfOpen();
        int[] size = displaySize();
        ScrollTarget target = findScrollTargetRetry(size);
        if (target == null) dragFraction = ScreenLogic.noNodeDragFraction(dragFraction);
        double[] band = scrollBand(target, size, 0.5);
        double wanted = size[1] * Math.max(0.1, Math.min(0.75, dragFraction));
        double drag = Math.min(wanted, Math.max(0, band[1] - band[0]));
        double centre = (band[0] + band[1]) / 2;
        double startY = down ? centre + drag / 2 : centre - drag / 2;
        double endY = down ? centre - drag / 2 : centre + drag / 2;
        // ~180 ms at full fraction (v0.3.18, with the front-loaded
        // profile). 148 ms (v0.3.15) coincided with repeated scroll
        // fallbacks and a lost list position, but that build also had
        // the empty-baseline OPEN running SCROLL mid-transition;
        // 213 ms (v0.3.16/17) was stable yet read as sluggish. 180 ms
        // keeps clear of the 148 ms extreme while shortening the
        // visible motion; the verified fallback chain still catches a
        // drag that moves nothing.
        long durationMs = Math.round(105 + dragFraction * 130);
        boolean ok = drag > 0 && easedDrag(band[2], startY, band[2], endY, durationMs);
        String method = "drag";
        if (!ok) {
            // Gesture refused outright: the node action is the fallback.
            // (A gesture that completes but moves nothing is detected by
            // the caller measuring the screen, which then falls back to
            // scrollNodeAction / scrollAlternateDrag — see PlanExecutor.)
            ok = nodeScroll(target, down);
            method = "node-action";
            durationMs = 0;
        }
        recordScrollAttempt(down, method, drag, size, durationMs, start, ok,
                band[2], startY, endY, target);
        return ok;
    }

    /**
     * Scroll through the node's own action (ACTION_SCROLL_FORWARD /
     * BACKWARD, measured 64% of screen height on the S23+), falling back
     * to the page action when the plain one is unsupported or refused.
     * This is the verified fallback when a drag completes but the screen
     * does not move (v0.3.7: dragPct=56, movedPx=0, ok=true).
     */
    public boolean scrollNodeAction(boolean down) {
        if (!AppState.isArmed()) return false;
        long start = System.currentTimeMillis();
        closeShadeIfOpen();
        int[] size = displaySize();
        ScrollTarget target = findScrollTargetRetry(size);
        boolean ok = nodeScroll(target, down);
        String method = "node-action";
        if (!ok && target != null) {
            int page = down ? AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_DOWN.getId()
                    : AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_UP.getId();
            if (supports(target.node, page) && target.node.performAction(page)) {
                ok = true;
                method = "node-page";
            }
        }
        recordScrollAttempt(down, method, 0, size, 0, start, ok, -1, -1, -1, target);
        return ok;
    }

    private boolean nodeScroll(ScrollTarget target, boolean down) {
        if (target == null) return false;
        int action = down ? AccessibilityNodeInfo.ACTION_SCROLL_FORWARD
                : AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD;
        return supports(target.node, action) && target.node.performAction(action);
    }

    /**
     * Last-resort drag: a plain straight line, offset from centre
     * (35% width, clear of the right-edge bubble and of centre-row
     * controls), faster than the primary drag. Different x, different
     * profile, different start — if the primary drag was being consumed
     * by whatever sits under its path, this one is not under it.
     */
    public boolean scrollAlternateDrag(boolean down, double dragFraction) {
        if (!AppState.isArmed()) return false;
        long start = System.currentTimeMillis();
        closeShadeIfOpen();
        int[] size = displaySize();
        ScrollTarget target = findScrollTarget(size);
        if (target == null) dragFraction = ScreenLogic.noNodeDragFraction(dragFraction);
        double[] band = scrollBand(target, size, 0.35);
        double wanted = size[1] * Math.max(0.1, Math.min(0.75, dragFraction));
        double drag = Math.min(wanted, Math.max(0, band[1] - band[0]));
        double centre = (band[0] + band[1]) / 2;
        double startY = down ? centre + drag / 2 : centre - drag / 2;
        double endY = down ? centre - drag / 2 : centre + drag / 2;
        long durationMs = 200;
        Path path = new Path();
        path.moveTo(clampX(band[2]), clampY(startY));
        path.lineTo(clampX(band[2]), clampY(endY));
        boolean ok = drag > 0 && gesture(path, durationMs);
        recordScrollAttempt(down, "drag-alt-linear", drag, size, durationMs,
                start, ok, band[2], startY, endY, target);
        return ok;
    }

    private void recordScrollAttempt(boolean down, String method, double drag,
                                     int[] size, long durationMs, long start,
                                     boolean ok, double x, double startY, double endY,
                                     ScrollTarget target) {
        int dragPx = (int) Math.round(drag);
        lastScrollDiag = "dir=" + (down ? "down" : "up")
                + " method=" + method
                + " dragPx=" + dragPx
                + " dragPct=" + (size[1] > 0 ? Math.round(100.0 * dragPx / size[1]) : 0)
                + " durationMs=" + durationMs
                + " elapsedMs=" + (System.currentTimeMillis() - start)
                + " ok=" + ok
                + (x >= 0 ? " x=" + Math.round(x)
                        + " startY=" + Math.round(startY)
                        + " endY=" + Math.round(endY) : "")
                + (target != null ? " node=" + target.bounds.left + "," + target.bounds.top
                        + "-" + target.bounds.right + "," + target.bounds.bottom : " node=none");
    }

    /**
     * One vertical drag with the quick-start / soft-release profile
     * ({@link ScreenLogic#scrollProfile}): touch slop is crossed in the
     * first frames so the list unambiguously takes the gesture, and the
     * finger is at rest at release so the list stops where the finger
     * stops instead of flinging past the target row. The v0.3.7
     * smoothstep (zero velocity at pickup) measured as a completed
     * gesture with zero movement on Settings; the v0.3.6 accelerating
     * profile (fast at release) overshot to the bottom. This is the
     * profile between those two measured failures.
     */
    private boolean easedDrag(double fromX, double fromY, double toX, double toY,
                              long durationMs) {
        Path path = new Path();
        int steps = 24;
        for (int i = 0; i <= steps; i++) {
            double eased = ScreenLogic.scrollProfile((double) i / steps);
            float px = (float) (fromX + (toX - fromX) * eased);
            float py = (float) (fromY + (toY - fromY) * eased);
            if (i == 0) path.moveTo(clampX(px), clampY(py));
            else path.lineTo(clampX(px), clampY(py));
        }
        return gesture(path, durationMs);
    }

    private static boolean supports(AccessibilityNodeInfo node, int action) {
        for (AccessibilityNodeInfo.AccessibilityAction a : node.getActionList()) {
            if (a.getId() == action) return true;
        }
        return false;
    }

    // ---------------------------------------------------------- global actions

    public boolean global(int action) {
        return AppState.isArmed() && performGlobalAction(action);
    }

    public boolean home() { return global(GLOBAL_ACTION_HOME); }
    public boolean back() { return global(GLOBAL_ACTION_BACK); }
    public boolean recents() { return global(GLOBAL_ACTION_RECENTS); }

    private static volatile String cachedHomePackage;

    /** The package the Home button leads to, so HOME can be checked rather than assumed. */
    public String homePackage() {
        String cached = cachedHomePackage;
        if (cached != null) return cached;
        Intent intent = new Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME);
        ResolveInfo info = getPackageManager().resolveActivity(intent, PackageManager.MATCH_DEFAULT_ONLY);
        String pkg = info == null || info.activityInfo == null ? null : info.activityInfo.packageName;
        if (pkg != null) cachedHomePackage = pkg;
        return pkg;
    }

    // ------------------------------------------------------------------- apps

    public static final class AppEntry {
        public final String label;
        public final String packageName;
        AppEntry(String label, String packageName) { this.label = label; this.packageName = packageName; }
    }

    /**
     * Launcher apps by the name under the icon. Querying every launcher
     * activity and loading every label measured 11,008 ms inside one OPEN
     * on the S23+ (v0.3.5 diagnostic, first OPEN after an update install,
     * scanCached=false; cached resolves measured 28-40 ms). The list
     * barely changes, so no OPEN should ever pay that synchronously:
     *
     * <ul>
     *   <li>The cache is prewarmed in the background when the service
     *       connects — which is also when it reconnects after an update
     *       install, the exact moment the cold scan used to strike.
     *   <li>The cache persists in SharedPreferences (app data survives an
     *       update install), so even a cold process resolves from disk
     *       immediately and refreshes behind the answer.
     *   <li>Stale-while-revalidate: an expired in-memory cache is served
     *       as-is and refreshed in the background, never blocking OPEN.
     *   <li>When a real scan does run, labels load on a small thread pool
     *       instead of one by one; loadLabel opens each app's resources
     *       and was the bulk of the 11 s.
     * </ul>
     * Only a first-ever run with no persisted cache and a prewarm that has
     * not finished yet can still scan synchronously — and then in parallel.
     */
    private static volatile List<AppEntry> cachedApps;
    private static volatile long cachedAppsAtMs;
    private static final long APP_CACHE_MS = 10 * 60_000;
    private static final String APP_CACHE_PREFS = "app_label_cache";
    private static final AtomicBoolean scanRunning = new AtomicBoolean(false);
    /** Whether the last launcherApps() call was served from the cache. */
    private volatile boolean lastScanCached;

    public List<AppEntry> launcherApps() {
        List<AppEntry> cached = cachedApps;
        if (cached != null) {
            lastScanCached = true;
            if (System.currentTimeMillis() - cachedAppsAtMs >= APP_CACHE_MS) {
                refreshAppsAsync();
            }
            return cached;
        }
        List<AppEntry> persisted = loadPersistedApps();
        if (persisted != null && !persisted.isEmpty()) {
            cachedApps = persisted;
            cachedAppsAtMs = 0;   // serve now, refresh behind the answer
            lastScanCached = true;
            refreshAppsAsync();
            return persisted;
        }
        lastScanCached = false;
        return scanApps();
    }

    /** Background prewarm from onServiceConnected; harmless if repeated. */
    void prewarmAppsAsync() {
        if (cachedApps == null) {
            List<AppEntry> persisted = loadPersistedApps();
            if (persisted != null && !persisted.isEmpty()) {
                cachedApps = persisted;
                cachedAppsAtMs = 0;
            }
        }
        refreshAppsAsync();
    }

    private void refreshAppsAsync() {
        if (!scanRunning.compareAndSet(false, true)) return;
        new Thread(() -> {
            try {
                scanApps();
            } catch (RuntimeException ignored) {
                // A failed refresh leaves the previous cache in place.
            } finally {
                scanRunning.set(false);
            }
        }, "musedive-app-scan").start();
    }

    /** The real scan: query once, load labels in parallel, cache + persist. */
    private List<AppEntry> scanApps() {
        PackageManager pm = getPackageManager();
        Intent intent = new Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER);
        Map<String, ResolveInfo> byPackage = new HashMap<>();
        for (ResolveInfo info : pm.queryIntentActivities(intent, 0)) {
            if (info.activityInfo == null) continue;
            byPackage.putIfAbsent(info.activityInfo.packageName, info);
        }
        List<AppEntry> out = Collections.synchronizedList(new ArrayList<>());
        ExecutorService pool = Executors.newFixedThreadPool(8);
        List<Future<?>> pending = new ArrayList<>();
        for (Map.Entry<String, ResolveInfo> e : byPackage.entrySet()) {
            pending.add(pool.submit(() -> {
                CharSequence label = e.getValue().loadLabel(pm);
                out.add(new AppEntry(label == null ? e.getKey() : label.toString(), e.getKey()));
            }));
        }
        pool.shutdown();
        // Bounded: loadLabel opens another app's resources and can hang;
        // an unbounded f.get() here once had no way back at all. Apps
        // whose label did not load in 8 s are skipped this round (the
        // background refresh retries), never waited on forever.
        long scanDeadline = System.currentTimeMillis() + 8000;
        for (Future<?> f : pending) {
            try {
                long left = scanDeadline - System.currentTimeMillis();
                if (left <= 0) { f.cancel(true); continue; }
                f.get(left, TimeUnit.MILLISECONDS);
            } catch (Exception ignored) {
                // One app's broken resources must not lose the whole list.
                f.cancel(true);
            }
        }
        pool.shutdownNow();
        List<AppEntry> result = new ArrayList<>(out);
        cachedApps = result;
        cachedAppsAtMs = System.currentTimeMillis();
        persistApps(result);
        return result;
    }

    private List<AppEntry> loadPersistedApps() {
        try {
            String raw = getSharedPreferences(APP_CACHE_PREFS, MODE_PRIVATE)
                    .getString("apps", null);
            if (raw == null || raw.isEmpty()) return null;
            List<AppEntry> out = new ArrayList<>();
            for (String line : raw.split("\n")) {
                int tab = line.indexOf('\t');
                if (tab <= 0 || tab == line.length() - 1) continue;
                out.add(new AppEntry(line.substring(tab + 1), line.substring(0, tab)));
            }
            return out;
        } catch (RuntimeException e) {
            return null;
        }
    }

    private void persistApps(List<AppEntry> apps) {
        try {
            StringBuilder raw = new StringBuilder();
            for (AppEntry app : apps) {
                raw.append(app.packageName).append('\t')
                        .append(app.label.replace('\t', ' ').replace('\n', ' '))
                        .append('\n');
            }
            SharedPreferences.Editor editor =
                    getSharedPreferences(APP_CACHE_PREFS, MODE_PRIVATE).edit();
            editor.putString("apps", raw.toString());
            editor.putLong("at_ms", System.currentTimeMillis());
            editor.apply();
        } catch (RuntimeException ignored) {
            // Persistence is an optimisation; the in-memory cache stands.
        }
    }

    /** Timing/path of the most recent OPEN, for device.health. No screen text. */
    private static volatile String lastOpenDiag = "never opened";
    public static String lastOpenDiag() { return lastOpenDiag; }
    public static void recordOpenDiag(String diag) { lastOpenDiag = diag; }

    public static final class OpenResult {
        public final boolean ok;
        public final boolean notFound;
        public final String label;
        public final String packageName;
        public final String error;
        /** Already in front: no launch intent was sent. */
        public final boolean fastPath;
        /** Milliseconds spent resolving the name (scan, or the fast check). */
        public final long resolveMs;
        public final boolean scanCached;
        OpenResult(boolean ok, boolean notFound, String label, String packageName, String error) {
            this(ok, notFound, label, packageName, error, false, 0, false);
        }
        OpenResult(boolean ok, boolean notFound, String label, String packageName, String error,
                   boolean fastPath, long resolveMs, boolean scanCached) {
            this.ok = ok; this.notFound = notFound; this.label = label;
            this.packageName = packageName; this.error = error;
            this.fastPath = fastPath; this.resolveMs = resolveMs; this.scanCached = scanCached;
        }
    }

    /**
     * Opens an app by name: an exact label first (any of the alternatives), then a label
     * that starts with the name, then the shortest label containing it. A tie at the last
     * step is refused with the candidates rather than guessed.
     */
    public OpenResult openApp(List<String> names) {
        if (!AppState.isArmed()) return new OpenResult(false, false, null, null, Waits.STOPPED);
        long resolveStart = System.currentTimeMillis();
        // Fast path first, before the launcher scan: if the app asked for is
        // already in front (possibly on a sub-screen it was left on), OPEN
        // is done — no scan, no relaunch transition. Checking only after
        // resolving the name meant every repeat OPEN paid the full scan,
        // and the old check looked at the active window only, so a shade,
        // dialog or IME in front also missed it and relaunched. Candidates:
        // the active window's package and the topmost application window's.
        // Exact label match only; anything fuzzier goes through the scan.
        for (String candidate : new String[]{foregroundPackage(), topApplicationPackage()}) {
            if (candidate == null) continue;
            String label = appLabel(candidate);
            if (label == null) continue;
            for (String name : names) {
                if (!name.trim().isEmpty()
                        && ScreenLogic.fold(label).equals(ScreenLogic.fold(name))) {
                    return new OpenResult(true, false, label, candidate, null,
                            true, System.currentTimeMillis() - resolveStart, false);
                }
            }
        }
        // Direct resolution before the scan: a package name, or a
        // well-known system app by its usual names. 설정/Settings is the
        // measured case — it must never wait on a launcher scan, and its
        // sub-screens live in sibling packages (see PACKAGE_FAMILIES), so
        // "already in front" is a family check, not a label check: the
        // battery screen's package label is not 설정.
        for (String name : names) {
            String pkg = directPackage(name);
            if (pkg == null) continue;
            Intent launch = launchIntent(pkg);
            if (launch == null) continue;
            String label = appLabel(pkg);
            long resolveMs = System.currentTimeMillis() - resolveStart;
            if (isPackageInFront(pkg)) {
                return new OpenResult(true, false, label == null ? name : label, pkg, null,
                        true, resolveMs, true);
            }
            launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK
                    | Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED
                    | Intent.FLAG_ACTIVITY_NO_ANIMATION);
            try {
                startActivity(launch);
            } catch (RuntimeException e) {
                return new OpenResult(false, false, label, pkg,
                        "Android refused to start that app", false, resolveMs, true);
            }
            return new OpenResult(true, false, label == null ? name : label, pkg, null,
                    false, resolveMs, true);
        }
        List<AppEntry> apps = launcherApps();
        boolean scanCached = lastScanCached;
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
        Intent launch = launchIntent(chosen.packageName);
        if (launch == null) {
            return new OpenResult(false, true, chosen.label, chosen.packageName,
                    "that app has no launcher screen");
        }
        long resolveMs = System.currentTimeMillis() - resolveStart;
        if (isPackageInFront(chosen.packageName)) {
            // Already in front (possibly on a sub-screen the user left it
            // on): relaunching only replays the transition and the wait
            // for it, which is where OPEN spent most of its seconds.
            return new OpenResult(true, false, chosen.label, chosen.packageName, null,
                    true, resolveMs, scanCached);
        }
        launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED
                    | Intent.FLAG_ACTIVITY_NO_ANIMATION);
        try {
            startActivity(launch);
        } catch (RuntimeException e) {
            return new OpenResult(false, false, chosen.label, chosen.packageName,
                    "Android refused to start that app", false, resolveMs, scanCached);
        }
        return new OpenResult(true, false, chosen.label, chosen.packageName, null,
                false, resolveMs, scanCached);
    }

    /**
     * A name that resolves without the launcher scan: an installed package
     * name given verbatim, or a well-known system app. Only names whose
     * package is effectively universal belong here; everything else goes
     * through label matching so a same-named third-party app still wins
     * by its real label. Verified by the caller having a launch intent.
     */
    private String directPackage(String name) {
        String wanted = ScreenLogic.fold(name);
        if (wanted.isEmpty()) return null;
        String known = KNOWN_APPS.get(wanted);
        if (known != null) return known;
        if (name.trim().matches("[a-zA-Z][a-zA-Z0-9_]*(\\.[a-zA-Z][a-zA-Z0-9_]*)+")) {
            try {
                getPackageManager().getApplicationInfo(name.trim(), 0);
                return name.trim();
            } catch (PackageManager.NameNotFoundException e) {
                return null;
            }
        }
        return null;
    }

    private static final Map<String, String> KNOWN_APPS = new HashMap<>();
    static {
        KNOWN_APPS.put("설정", "com.android.settings");
        KNOWN_APPS.put("settings", "com.android.settings");
        KNOWN_APPS.put("play 스토어", "com.android.vending");
        KNOWN_APPS.put("play store", "com.android.vending");
        KNOWN_APPS.put("google play", "com.android.vending");
    }

    private static final Map<String, String> LABEL_CACHE =
            new java.util.concurrent.ConcurrentHashMap<>();
    private static final Map<String, android.content.ComponentName> LAUNCH_CACHE =
            new java.util.concurrent.ConcurrentHashMap<>();

    /** The label under an app's icon, for one package; null when unknown. Cached:
     *  OPEN resolves the same packages repeatedly and label loading opens the
     *  app's resources each time. */
    private String appLabel(String pkg) {
        String cached = LABEL_CACHE.get(pkg);
        if (cached != null) return cached;
        try {
            PackageManager pm = getPackageManager();
            CharSequence label = pm.getApplicationLabel(pm.getApplicationInfo(pkg, 0));
            String text = label == null ? null : label.toString();
            if (text != null) LABEL_CACHE.put(pkg, text);
            return text;
        } catch (RuntimeException | PackageManager.NameNotFoundException e) {
            return null;
        }
    }

    /** Launch intent for a package, component cached per process (an update
     *  install restarts the process, so the cache cannot go stale across one).
     *
     *  <p>v0.3.8 regression, measured on the S23+: this cache-miss branch
     *  called {@code launchIntent(pkg)} — itself — instead of
     *  {@link PackageManager#getLaunchIntentForPackage}. The cache starts
     *  empty every process, so every OPEN that got past the already-in-front
     *  label check (설정 via the direct-package path included) recursed
     *  until StackOverflowError. That is an Error, not a RuntimeException,
     *  so it killed the invoke thread with no reply: phone.open 설정 alone
     *  hit the 45 s node timeout and the gadget read as offline, and a plan
     *  OPEN step did the same at 120 s. v0.3.7 had no such helper and OPEN
     *  measured 775 ms. Never rename this back into a self-call. */
    private Intent launchIntent(String pkg) {
        android.content.ComponentName component = LAUNCH_CACHE.get(pkg);
        if (component != null) {
            return new Intent(Intent.ACTION_MAIN)
                    .addCategory(Intent.CATEGORY_LAUNCHER)
                    .setComponent(component);
        }
        Intent launch = getPackageManager().getLaunchIntentForPackage(pkg);
        if (launch != null && launch.getComponent() != null) {
            LAUNCH_CACHE.put(pkg, launch.getComponent());
        }
        return launch;
    }

    /**
     * Resolve OPEN targets in the background while an earlier step
     * (HOME's launcher transition, ~650 ms measured) is still running:
     * launcher-app cache, direct-package launch component and label.
     * Resolution measured 17-85 ms inside OPEN; paid in parallel here
     * it is off the step's clock. Starts nothing, touches no screen.
     */
    public void prewarmOpenAsync(List<List<String>> openNames) {
        if (openNames == null || openNames.isEmpty()) return;
        new Thread(() -> {
            try {
                launcherApps();
                for (List<String> names : openNames) {
                    for (String name : names) {
                        String pkg = directPackage(name);
                        if (pkg != null) { launchIntent(pkg); appLabel(pkg); }
                    }
                }
            } catch (RuntimeException ignored) {
                // Prewarm is an optimisation; OPEN resolves for itself.
            }
        }, "musedive-open-prewarm").start();
    }

    // Scroll mechanism memory, persisted: which mechanism ("drag"/"node")
    // measurably moved each package. In-memory only, it reset on every
    // update install and the first SCROLL paid a failed drag attempt
    // (~0.5-1.4 s) before the fallback that works.
    private static final Map<String, String> SCROLL_MECHANISM =
            new java.util.concurrent.ConcurrentHashMap<>();
    private static volatile boolean scrollMechanismLoaded;

    public String scrollMechanismFor(String pkg) {
        if (pkg == null) return null;
        if (!scrollMechanismLoaded) {
            scrollMechanismLoaded = true;
            try {
                String raw = getSharedPreferences("scroll_mechanism", MODE_PRIVATE)
                        .getString("map", "");
                for (String line : raw.split("\n")) {
                    int tab = line.indexOf('\t');
                    if (tab > 0) SCROLL_MECHANISM.put(line.substring(0, tab), line.substring(tab + 1));
                }
            } catch (RuntimeException ignored) { }
        }
        return SCROLL_MECHANISM.get(pkg);
    }

    public void rememberScrollMechanism(String pkg, String mechanism) {
        if (pkg == null || mechanism == null) return;
        if (mechanism.equals(SCROLL_MECHANISM.put(pkg, mechanism))) return;
        try {
            StringBuilder raw = new StringBuilder();
            for (Map.Entry<String, String> e : SCROLL_MECHANISM.entrySet()) {
                raw.append(e.getKey()).append('\t').append(e.getValue()).append('\n');
            }
            getSharedPreferences("scroll_mechanism", MODE_PRIVATE).edit()
                    .putString("map", raw.toString()).apply();
        } catch (RuntimeException ignored) { }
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
