package io.github.papilion.musedive.phone;

import java.text.Normalizer;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * What a screen is, for the purposes of checking a step, and the rules that judge it.
 *
 * <p>The iPhone version reads the screen with OCR and compares a downscaled luminance
 * grid: how many cells changed, whether a row changed, whether a banner slid in over an
 * unchanged page. Android hands us the accessibility tree instead, so the same questions
 * are answered over the set of visible items (folded text, roughly where it sits, and the
 * state a control shows). The rules keep their upstream shape and intent; the thresholds
 * are re-derived for item sets and are NOT the upstream cell fractions. They have not
 * been tuned on a real device yet — see notes-B.
 *
 * <p>Pure JVM: no Android types.
 */
public final class ScreenLogic {

    private ScreenLogic() {}

    /**
     * Scroll-drag easing, t in [0,1] to distance fraction. Quick start,
     * soft release: the first 12% of the time covers 30% of the distance
     * so the list's touch slop is crossed immediately and the gesture is
     * unambiguously a scroll from the first frames, then a cubic ease-out
     * brings the finger to rest at release so there is no fling past the
     * target row. Front-loaded more than the v0.3.17 quadratic (25% in
     * 15%, ~74% by half-time): that profile's long slow tail read as a
     * sluggish scroll on the S23+ even at SCROLL 0.460 s, because the
     * last quarter of the distance crawled through the second half of
     * the gesture. Here ~85% of the distance is done by half-time and
     * the tail is a short settle, not a crawl. Replaces the v0.3.7
     * smoothstep (zero velocity at pickup): on the S23+ that drag
     * completed (ok=true, dragPct=56) yet the Settings list did not move
     * at all, while the v0.3.6 profile with a fast phase scrolled the
     * same screen. Pure, so it is tested.
     */
    public static double scrollProfile(double t) {
        if (t <= 0) return 0;
        if (t >= 1) return 1;
        if (t < 0.12) return t / 0.12 * 0.30;
        double u = (t - 0.12) / 0.88;
        double rest = 1 - u;
        return 0.30 + 0.70 * (1 - rest * rest * rest);
    }

    /**
     * Extra drag fraction to top a short full scroll up toward ~64% of
     * screen height, or 0 when it already moved enough. Measured
     * v0.3.11: node-first scroll moved only 39% (911/2340) where the
     * same node action had moved 64% before — the node's page size
     * varies with where the list sits, so a full SCROLL verifies the
     * distance, not just that something moved, and tops up the deficit
     * with a short drag. Measured v0.3.12: a 0.225 drag fraction on top
     * of a 39% node scroll landed at movedPct=90 — the drag moves the
     * content roughly 2.3x its own length (fling carries past the
     * release), so the top-up is 0.4x the deficit, clamped so it can
     * neither be a no-op tap nor overshoot into a second page.
     */
    public static double scrollTopUpFraction(Integer movedPx, int heightPx) {
        if (movedPx == null || heightPx <= 0) return 0;
        double movedFraction = Math.abs(movedPx) / (double) heightPx;
        if (movedFraction >= 0.55) return 0;
        return Math.max(0.08, Math.min(0.20, (0.64 - movedFraction) * 0.4));
    }

    /** Whether a measured scroll actually moved: changed share or displacement. */
    public static boolean scrollMoved(double changedShare, Integer movedPx, int heightPx) {
        if (changedShare > STROKE_MOVED) return true;
        return movedPx != null && heightPx > 0
                && Math.abs(movedPx) >= Math.max(24, heightPx * 0.02);
    }

    /**
     * Whether a scroll's movement is verified by a measured displacement.
     * changedShare alone is not verification: v0.3.13 failures recorded
     * changed=1.0, movedPx=unknown, ok=true after a node=none drag that
     * had in fact overshot/lost the list. Unknown movement may stop the
     * fallback chain (scrolling more would worsen an overshoot) but must
     * never be reported ok.
     */
    public static boolean scrollVerified(Integer movedPx, int heightPx) {
        return movedPx != null && heightPx > 0
                && Math.abs(movedPx) >= Math.max(24, heightPx * 0.02);
    }

    /**
     * Drag fraction when no scrollable node could be found. A blind
     * full-page drag (58%) over a generic band overshoots unpredictably
     * (v0.3.13 node=none failures); cap it so the target row stays
     * within one recovery scroll. Nudges/top-ups pass through unchanged.
     */
    public static double noNodeDragFraction(double dragFraction) {
        return dragFraction > 0.40 ? 0.36 : dragFraction;
    }

    // ------------------------------------------------------------ screen shape

    /** One visible thing: text or a content description, in display pixels, centre first. */
    public static final class Item {
        public final String text;
        public final int x, y, w, h;          // centre x/y, size, display pixels
        public final boolean clickable, editable, focused, enabled, checkable, checked;
        public final boolean selected, scrollable, description;
        public final String viewId;           // short resource id, or null

        public Item(String text, int x, int y, int w, int h, boolean clickable, boolean editable,
                    boolean focused, boolean enabled, boolean checkable, boolean checked,
                    boolean selected, boolean scrollable, boolean description, String viewId) {
            this.text = text == null ? "" : text;
            this.x = x; this.y = y; this.w = w; this.h = h;
            this.clickable = clickable; this.editable = editable; this.focused = focused;
            this.enabled = enabled; this.checkable = checkable; this.checked = checked;
            this.selected = selected; this.scrollable = scrollable; this.description = description;
            this.viewId = viewId;
        }

        /** A plain text item, for tests and for callers that only have a label and a box. */
        public static Item text(String text, int x, int y, int w, int h) {
            return new Item(text, x, y, w, h, false, false, false, true, false, false,
                    false, false, false, null);
        }

        public Item withChecked(boolean value) {
            return new Item(text, x, y, w, h, clickable, editable, focused, enabled, true, value,
                    selected, scrollable, description, viewId);
        }

        private volatile String foldedCache;

        /** Folded text, computed once: fold() runs NFKC normalisation and
         *  was being repeated for every pair in distinctSightings and
         *  every settle/SEE comparison over the same immutable items. */
        public String foldedText() {
            String f = foldedCache;
            if (f == null) { f = fold(text); foldedCache = f; }
            return f;
        }

        public int left() { return x - w / 2; }
        public int top() { return y - h / 2; }
        public int right() { return left() + w; }
        public int bottom() { return top() + h; }

        @Override public String toString() { return "Item(\"" + text + "\" @" + x + "," + y + " " + w + "x" + h + ")"; }
    }

    /** The visible window at one moment. Items are in reading order. */
    public static final class Snapshot {
        public final List<Item> items;
        public final int width, height;       // display pixels
        public final String packageName;      // foreground package, or null
        public final long atMillis;

        public Snapshot(List<Item> items, int width, int height, String packageName, long atMillis) {
            this.items = items;
            this.width = width;
            this.height = height;
            this.packageName = packageName;
            this.atMillis = atMillis;
        }

        private volatile String fingerprintCache;

        /** Identity of what is on screen, for settle detection. Never logged with content. */
        public String fingerprint() {
            String cached = fingerprintCache;
            if (cached != null) return cached;
            StringBuilder b = new StringBuilder();
            b.append(packageName).append('/').append(width).append('x').append(height);
            for (Item i : items) {
                b.append('|').append(i.text).append('@').append(i.x).append(',').append(i.y)
                        .append(',').append(i.w).append('x').append(i.h)
                        .append(i.checked ? 'c' : '-').append(i.selected ? 's' : '-')
                        .append(i.focused ? 'f' : '-').append(i.enabled ? '-' : 'd');
            }
            String print = b.toString();
            fingerprintCache = print;
            return print;
        }
    }

    /** What a plan did last, as far as a later SEE has to find its effect. */
    public static final class Deed {
        public enum Kind { CLICK, STROKE, KEY }
        public final Kind kind;
        public final Item clicked;            // CLICK only

        private Deed(Kind kind, Item clicked) { this.kind = kind; this.clicked = clicked; }
        public static Deed click(Item item) { return new Deed(Kind.CLICK, item); }
        public static Deed stroke() { return new Deed(Kind.STROKE, null); }
        public static Deed key() { return new Deed(Kind.KEY, null); }
    }

    // ------------------------------------------------------------------ tuning

    /** Fraction of the height a notification banner can cover (upstream 0.19). */
    public static final double BANNER_BAND = 0.19;
    /** Status bar and navigation bar change by themselves (upstream 6% / 4%). */
    public static final double CONTENT_TOP = 0.06;
    public static final double CONTENT_BOTTOM = 0.96;
    /**
     * Item-set thresholds. Upstream cell fractions (nothing 0.004, stroke 0.03, page 0.10)
     * do not transfer: one changed row out of twenty is about 0.09 of an item set and well
     * under 0.01 of a picture. These are starting values, not measured ones.
     */
    public static final double NOTHING_HAPPENED = 0.05;
    public static final double KEY_CHANGED = 0.02;
    public static final double STROKE_MOVED = 0.10;
    public static final double PAGE_TURNED = 0.45;
    /** How close two sightings of one label may sit and still be the same place. */
    public static final double SAME_X = 0.015;
    public static final double SAME_Y = 0.012;

    // --------------------------------------------------------------- text fold

    /**
     * Case, width and spacing are folded so that a label from a plan and the text on the
     * screen compare equal. NFKC does the width work (full-width Latin, half-width kana)
     * and also folds a few compatibility characters the iPhone version leaves alone.
     */
    public static String fold(String text) {
        if (text == null) return "";
        String folded = Normalizer.normalize(text, Normalizer.Form.NFKC).toLowerCase(Locale.ROOT);
        StringBuilder out = new StringBuilder();
        boolean pendingSpace = false;
        for (int i = 0; i < folded.length();) {
            int cp = folded.codePointAt(i);
            i += Character.charCount(cp);
            if (PilotPlan.isWhitespace(cp)) {
                pendingSpace = out.length() > 0;
            } else {
                if (pendingSpace) out.append(' ');
                pendingSpace = false;
                out.appendCodePoint(cp);
            }
        }
        return out.toString();
    }

    private static final String LEADING_MARKS = "•·∙◦‣>›»*";
    private static final String TRAILING_MARKS = ">›»→〉";

    /**
     * The line without the marks a decoration leaves at its ends ("General ›", "• Battery").
     * Only those go: "…" means the label was cut short, and "+", "!" or "#" belong to names.
     */
    public static String withoutEdgeSymbols(String line) {
        int first = 0, last = line.length();
        while (first < last) {
            int cp = line.codePointAt(first);
            if (!PilotPlan.isWhitespace(cp) && LEADING_MARKS.indexOf(cp) < 0
                    && Character.getType(cp) != Character.OTHER_SYMBOL) break;
            first += Character.charCount(cp);
        }
        while (last > first) {
            int cp = line.codePointBefore(last);
            if (!PilotPlan.isWhitespace(cp) && TRAILING_MARKS.indexOf(cp) < 0) break;
            last -= Character.charCount(cp);
        }
        String bare = line.substring(first, last);
        return bare.isEmpty() ? line : bare;
    }

    /**
     * The screen spells the label out. This is what a plan may click or confirm: the
     * folded text itself, or the text with decoration marks taken off its ends. Unlike
     * the OCR version there is no "icon read as a stray letter" or cut-short tolerance —
     * the tree gives the real string, and a tolerance would only let a plan click a row
     * it did not name. An ellipsised label in the tree is the app's own truncation of the
     * drawn text, but the node text is normally the full string.
     */
    public static boolean spellsOut(String screenText, Set<String> foldedLabels) {
        String folded = fold(screenText);
        if (folded.isEmpty()) return false;
        return foldedLabels.contains(folded) || foldedLabels.contains(withoutEdgeSymbols(folded));
    }

    public static Set<String> folded(List<String> labels) {
        Set<String> out = new LinkedHashSet<>();
        for (String label : labels) out.add(fold(label));
        return out;
    }

    // ------------------------------------------------------- biometric prompt

    /**
     * Packages that host the system biometric prompt. The prompt is a
     * SystemUI dialog on stock Android and Samsung One UI; some OEMs use a
     * dedicated biometrics package. A package alone is not proof (SystemUI
     * also hosts the shade), so it must coincide with prompt text below,
     * unless the package is biometric-specific.
     */
    private static final String[] BIOMETRIC_PACKAGES = {
            "com.samsung.android.biometrics",
            "com.android.biometrics",
            "com.google.android.biometrics",
    };

    /** Folded prompt markers (Korean/English/Japanese/Chinese, common OEM wording). */
    private static final String[] BIOMETRIC_TEXT_MARKERS = {
            "지문", "생체 인식", "생체인증", "얼굴 인식", "얼굴인식",
            "fingerprint", "biometric", "face recognition", "face unlock",
            "指紋", "顔認証", "指纹", "面部识别", "人脸识别",
    };

    /**
     * Whether a biometric prompt is showing, from the packages of all
     * visible windows and the active window's items. Accuracy first: a
     * biometric-specific package window counts on its own; SystemUI counts
     * only with prompt text on screen, so the notification shade or a
     * settings page mentioning 지문 in another app is not a prompt. The
     * active package being SystemUI with prompt text also counts even if
     * the window list was unavailable.
     */
    public static boolean biometricPromptVisible(java.util.List<String> windowPackages,
                                                 Snapshot screen) {
        boolean systemUiWindow = false;
        if (windowPackages != null) {
            for (String pkg : windowPackages) {
                if (pkg == null) continue;
                for (String bio : BIOMETRIC_PACKAGES) {
                    if (pkg.equals(bio) || pkg.startsWith(bio + ".")) return true;
                }
                if (pkg.equals("com.android.systemui")) systemUiWindow = true;
            }
        }
        if (screen == null) return false;
        boolean promptText = false;
        for (Item item : screen.items) {
            String folded = item.foldedText();
            for (String marker : BIOMETRIC_TEXT_MARKERS) {
                if (folded.contains(marker)) { promptText = true; break; }
            }
            if (promptText) break;
        }
        if (!promptText) return false;
        return systemUiWindow || "com.android.systemui".equals(screen.packageName);
    }

    /** A package that is a real app in front, not a system surface. */
    public static boolean isAppPackage(String pkg, String homePackage, String ownPackage) {
        return pkg != null && !pkg.isEmpty()
                && !pkg.equals("com.android.systemui")
                && !pkg.equals(homePackage)
                && !pkg.equals(ownPackage);
    }

    // ---------------------------------------------------------------- matching

    /** Reading order: rows first, then left to right inside a row. */
    public static void sortReadingOrder(List<Item> items, int height) {
        final double row = Math.max(1, height * 0.015);
        items.sort(Comparator
                .comparingDouble((Item i) -> Math.floor(i.y / row))
                .thenComparingInt(i -> i.y)
                .thenComparingInt(i -> i.x));
    }

    /**
     * The same label reported twice at one place is one sighting. Android does this
     * constantly: a clickable row carries a content description and its child carries
     * the same text. The sighting kept is the most useful one (clickable, then editable),
     * so a tap has something to click.
     */
    public static List<Item> distinctSightings(List<Item> items, int width, int height) {
        List<Item> out = new ArrayList<>();
        for (Item item : items) {
            int at = -1;
            for (int i = 0; i < out.size(); i++) {
                if (isSameSighting(out.get(i), item, width, height)) { at = i; break; }
            }
            if (at < 0) {
                out.add(item);
            } else if (usefulness(item) > usefulness(out.get(at))) {
                out.set(at, item);
            }
        }
        return out;
    }

    private static int usefulness(Item i) {
        return (i.editable ? 4 : 0) + (i.clickable ? 2 : 0) + (i.description ? 0 : 1);
    }

    private static boolean isSameSighting(Item a, Item b, int width, int height) {
        if (a.text.isEmpty() || !a.foldedText().equals(b.foldedText())) return false;
        double dx = width <= 0 ? 0 : (double) (a.x - b.x) / width;
        double dy = height <= 0 ? 0 : (double) (a.y - b.y) / height;
        // A row and the text inside it share a centre vertically but not horizontally,
        // so overlapping boxes at one height count as one sighting too.
        boolean overlap = a.left() < b.right() && b.left() < a.right()
                && a.top() < b.bottom() && b.top() < a.bottom();
        return Math.hypot(dx, dy) <= SAME_Y || (overlap && Math.abs(dy) <= SAME_Y);
    }

    /** Clickable/editable first, then the shortest text: a button beats a title. */
    private static void rankForTap(List<Item> hits) {
        hits.sort(Comparator
                .comparingInt((Item i) -> i.clickable || i.editable ? 0 : 1)
                .thenComparingInt(i -> i.foldedText().length()));
    }

    /** Items that spell one of the labels out, one per place, tap-ranked. */
    public static List<Item> exactMatches(Snapshot screen, List<String> labels) {
        Set<String> wanted = folded(labels);
        List<Item> hits = new ArrayList<>();
        for (Item item : screen.items) {
            String folded = item.foldedText();
            if (!folded.isEmpty() && (wanted.contains(folded)
                    || wanted.contains(withoutEdgeSymbols(folded)))) hits.add(item);
        }
        List<Item> out = distinctSightings(hits, screen.width, screen.height);
        rankForTap(out);
        return out;
    }

    /**
     * phone.tap's looser search: exact matches win, otherwise the items whose folded text
     * contains the label. A plan never gets this; a direct command asked for a label and
     * can see the result.
     */
    public static List<Item> labelMatches(Snapshot screen, String label) {
        List<Item> exact = exactMatches(screen, java.util.Collections.singletonList(label));
        if (!exact.isEmpty()) return exact;
        String wanted = fold(label);
        List<Item> hits = new ArrayList<>();
        if (wanted.isEmpty()) return hits;
        for (Item item : screen.items) {
            String folded = item.foldedText();
            if (!folded.contains(wanted)) continue;
            // A long non-clickable sentence containing the word is a
            // title ("앱을 설치하시겠습니까?" for label 설치, measured
            // 2026-12-30), not the button: tapping it does nothing and
            // hides the real target. Short row text still matches.
            if (!item.clickable && !item.editable
                    && folded.length() > wanted.length() * 2 + 6) continue;
            hits.add(item);
        }
        List<Item> out = distinctSightings(hits, screen.width, screen.height);
        rankForTap(out);
        return out;
    }

    /** Where a plan may click: clear of the status bar and the navigation bar. */
    public static boolean inTapRegion(Item item, Snapshot screen) {
        if (screen.width <= 0 || screen.height <= 0) return true;
        double x = (double) item.x / screen.width;
        double y = (double) item.y / screen.height;
        return x >= 0.02 && x <= 0.98 && y >= CONTENT_TOP && y <= 0.955;
    }

    /**
     * Where a plan should click without first scrolling the item toward the
     * middle: fully on screen and clear of both edges. Measured on the
     * S23+ (v0.3.6): 배터리 sat at y=2303 of 2340, half under the bottom
     * edge; the centre was outside the tap region, so TAP reported
     * labelNotFound and the search scroll then moved a full page past it.
     * An exact match that is visible but not comfortable is a reason to
     * nudge-scroll, not to scan a page or to tap the clipped row.
     */
    public static boolean comfortableTap(Item item, Snapshot screen) {
        if (!inTapRegion(item, screen)) return false;
        if (screen.height <= 0) return true;
        double y = (double) item.y / screen.height;
        return y >= 0.12 && y <= 0.88
                && item.top() >= screen.height * 0.04
                && item.bottom() <= screen.height * 0.97;
    }

    // ------------------------------------------------------------------ change

    private static Set<String> keys(Snapshot screen, double topFraction, double bottomFraction) {
        Set<String> out = new HashSet<>();
        if (screen == null) return out;
        double top = screen.height * topFraction;
        double bottom = screen.height * bottomFraction;
        for (Item i : screen.items) {
            if (i.y < top || i.y > bottom) continue;
            // Position in coarse buckets: a list that scrolled is a different screen even
            // when it shows the same words, and a pixel of jitter is not.
            long bx = screen.width <= 0 ? i.x : Math.round((double) i.x / screen.width / 0.02);
            long by = screen.height <= 0 ? i.y : Math.round((double) i.y / screen.height / 0.02);
            out.add(i.foldedText() + "@" + bx + "," + by
                    + (i.checkable ? (i.checked ? "c" : "u") : "")
                    + (i.selected ? "s" : "") + (i.enabled ? "" : "d"));
        }
        return out;
    }

    /**
     * How much of the screen differs, 0..1 (Jaccard distance over visible items in a band
     * of the height). A different foreground package is a different screen outright, which
     * the picture version could only infer.
     */
    public static double changedShare(Snapshot before, Snapshot after, double top, double bottom) {
        if (before == null || after == null) return 1;
        if (before.packageName != null && after.packageName != null
                && !before.packageName.equals(after.packageName)) return 1;
        Set<String> a = keys(before, top, bottom);
        Set<String> b = keys(after, top, bottom);
        if (a.isEmpty() && b.isEmpty()) return 0;
        if (a.isEmpty() || b.isEmpty()) return 1;
        int shared = 0;
        for (String key : a) if (b.contains(key)) shared++;
        int union = a.size() + b.size() - shared;
        return union == 0 ? 0 : 1.0 - (double) shared / union;
    }

    public static double changedShare(Snapshot before, Snapshot after) {
        return changedShare(before, after, CONTENT_TOP, CONTENT_BOTTOM);
    }

    /** Whether anything the user can see changed, for a command's {@code screen_changed}. */
    public static boolean screenChanged(Snapshot before, Snapshot after) {
        return changedShare(before, after) > KEY_CHANGED;
    }

    /**
     * Whether a tap visibly did something: the page changed, or the
     * tapped row itself changed state (a switch/check whose page share
     * is too small to cross screenChanged on a long list). This is the
     * gate for alternating tap retries (v0.3.22): retrying a tap that
     * already worked would toggle it back, so a row change counts as
     * an effect even when the page as a whole barely moved. Focus
     * alone never counts (rowChanged excludes it).
     */
    public static boolean tapEffectSeen(Snapshot before, Snapshot after, Item clicked) {
        if (before == null || after == null) return false;
        return screenChanged(before, after) || rowChanged(clicked, before, after);
    }

    /**
     * Whether a clickable ancestor's bounds are a plausible tap target
     * for a point inside it, rather than the whole window wearing a
     * click handler. A card/row/button may span the full width, but a
     * node covering (nearly) the full width AND height is the root
     * container: ACTION_CLICK on it is not the control the label sits
     * in, and clicking it could fire an unrelated whole-screen handler.
     */
    public static boolean plausibleClickAncestor(int w, int h, int screenW, int screenH) {
        if (w <= 0 || h <= 0) return false;
        if (screenW <= 0 || screenH <= 0) return true;
        return !(w >= screenW * 0.98 && h >= screenH * 0.92);
    }

    /** Tap methods, in the order alternating retries walk them. */
    public enum TapMethod { CLICK, GESTURE }

    /**
     * Method for retry {@code attempt} (0-based) given the first method
     * tried: attempts alternate click/gesture. When no clickable
     * ancestor exists at all, every attempt is a gesture (the first
     * may have been swallowed by scroll inertia or a transition).
     */
    public static TapMethod tapMethodForAttempt(TapMethod first, int attempt,
                                                boolean clickAvailable) {
        if (!clickAvailable) return TapMethod.GESTURE;
        if (attempt % 2 == 0) return first;
        return first == TapMethod.CLICK ? TapMethod.GESTURE : TapMethod.CLICK;
    }

    /**
     * Whether an empty-text clickable/checkable node is a plausible
     * preference row whose title lives in a child (Samsung Settings
     * switch rows, measured 2027-01-01: USB/무선 디버깅 title and
     * summary never reached texts, so label tap said labelNotFound
     * and a coordinate tap found no clickable ancestor). The row
     * itself carries no text; its title child may be marked not
     * important for accessibility. A full-window container is not a
     * row, and a node that is neither clickable nor checkable has
     * no action for a synthesized label to take.
     */
    public static boolean plausibleRowSynthesis(int w, int h, int screenW, int screenH,
                                                boolean clickable, boolean checkable) {
        if (!clickable && !checkable) return false;
        if (w <= 0 || h <= 0) return false;
        if (screenW <= 0 || screenH <= 0) return true;
        return w < screenW * 0.98 || h < screenH * 0.30;
    }

    /**
     * The title text inside a row's bounds: the topmost, then
     * leftmost, non-empty text item whose centre sits in the row
     * and which is smaller than the row (the row's own synthesized
     * item must not title itself). Clickable/editable children are
     * controls of their own, not the row's title. Null when the
     * row shows no title text at all.
     */
    public static Item rowTitleCandidate(Item row, List<Item> items) {
        Item best = null;
        long rowArea = (long) row.w * row.h;
        for (Item i : items) {
            if (i == row || i.text.trim().isEmpty()) continue;
            if (i.clickable || i.editable) continue;
            if (i.x < row.left() || i.x >= row.right()
                    || i.y < row.top() || i.y >= row.bottom()) continue;
            if ((long) i.w * i.h >= rowArea) continue;
            if (best == null || i.top() < best.top()
                    || (i.top() == best.top() && i.left() < best.left())) best = i;
        }
        return best;
    }

    /**
     * The list row a coordinate point falls in, for snapping a
     * screenshot coordinate to the row's current centre: the
     * smallest clickable/checkable item containing the point whose
     * height is row-like (not a page container). Null when the
     * point is not in such a row — the coordinate then stands as
     * given. A list that shifted between screenshot and tap
     * (measured 2027-01-01, developer options) otherwise lands
     * the gesture on whatever row slid under the stale point.
     */
    public static Item snapPointToRow(int x, int y, List<Item> items, int screenH) {
        Item best = null;
        long bestArea = Long.MAX_VALUE;
        for (Item i : items) {
            if (!i.clickable && !i.checkable) continue;
            if (screenH > 0 && i.h > screenH * 0.18) continue;
            if (x < i.left() || x >= i.right() || y < i.top() || y >= i.bottom()) continue;
            long area = (long) i.w * i.h;
            if (area < bestArea) { bestArea = area; best = i; }
        }
        return best;
    }

    /** Screen state for honest reporting: off / locked / no_window / on. */
    public static String classifyScreenState(boolean interactive, boolean keyguardLocked,
                                             boolean hasWindow) {
        if (!interactive) return "off";
        if (keyguardLocked) return "locked";
        if (!hasWindow) return "no_window";
        return "on";
    }

    /** Same label still at (nearly) the same place: the tap target did not move or vanish. */
    public static boolean samePlace(Item a, Item b, int width, int height) {
        if (a == null || b == null) return false;
        double dx = width <= 0 ? Math.abs(a.x - b.x) : Math.abs((double) (a.x - b.x) / width);
        double dy = height <= 0 ? Math.abs(a.y - b.y) : Math.abs((double) (a.y - b.y) / height);
        return dx <= 0.03 && dy <= 0.03;
    }

    /**
     * How far the content moved vertically between two snapshots, in display
     * pixels: positive when it moved up (scrolled down). Median over items
     * whose folded text is unique on both screens and whose x barely moved,
     * so a fixed header or a duplicated label cannot skew it. Null when
     * fewer than two such items survive — a full-page scroll may leave none,
     * which is itself information the caller records as unknown, not zero.
     * Used for scroll diagnostics (device.health last_scroll).
     */
    public static Integer medianVerticalDisplacement(Snapshot before, Snapshot after) {
        if (before == null || after == null) return null;
        java.util.Map<String, Item> a = uniqueByText(before);
        java.util.Map<String, Item> b = uniqueByText(after);
        List<Integer> dys = new ArrayList<>();
        for (java.util.Map.Entry<String, Item> e : a.entrySet()) {
            Item other = b.get(e.getKey());
            if (other == null) continue;
            if (before.width > 0
                    && Math.abs((double) (e.getValue().x - other.x) / before.width) > 0.05) continue;
            // Fixed chrome (app bar, search field, navigation bar) does not
            // scroll with the list. Counting it is how a scroll that
            // overshot to the bottom of Settings (v0.3.6) recorded
            // movedPx=0: the only common items left were the fixed header
            // rows, all with dy=0. Chrome is not evidence either way.
            if (before.height > 0
                    && ((e.getValue().y < before.height * 0.14
                            && other.y < before.height * 0.14)
                        || (e.getValue().y > before.height * 0.94
                            && other.y > before.height * 0.94))) continue;
            dys.add(e.getValue().y - other.y);
        }
        if (dys.size() < 2) return null;
        // A couple of rows that barely moved (a sticky section header, a
        // row the list kept pinned) must not outvote the rows that did:
        // when at least two items clearly displaced, the median is theirs.
        // When nothing clearly displaced, the small median stands — that
        // is a scroll that genuinely went nowhere, and 0 is honest there.
        double clear = Math.max(24, before.height * 0.01);
        List<Integer> displaced = new ArrayList<>();
        for (int dy : dys) if (Math.abs(dy) >= clear) displaced.add(dy);
        List<Integer> use = displaced.size() >= 2 ? displaced : dys;
        Collections.sort(use);
        int mid = use.size() / 2;
        return use.size() % 2 == 1 ? use.get(mid) : (use.get(mid - 1) + use.get(mid)) / 2;
    }

    private static java.util.Map<String, Item> uniqueByText(Snapshot s) {
        java.util.Map<String, Item> out = new java.util.HashMap<>();
        Set<String> dup = new HashSet<>();
        for (Item i : s.items) {
            String key = i.foldedText();
            if (key.isEmpty()) continue;
            if (out.put(key, i) != null) dup.add(key);
        }
        for (String key : dup) out.remove(key);
        return out;
    }

    public static boolean wasThere(Item hit, Snapshot earlier) {
        String text = hit.foldedText();
        for (Item i : earlier.items) {
            if (!i.foldedText().equals(text)) continue;
            double dx = earlier.width <= 0 ? 0 : Math.abs((double) (i.x - hit.x) / earlier.width);
            double dy = earlier.height <= 0 ? 0 : Math.abs((double) (i.y - hit.y) / earlier.height);
            if (dx < SAME_X && dy < SAME_Y) return true;
        }
        return false;
    }

    /**
     * A notification banner covers the top of whatever is in front. Text up there that the
     * screen did not show before, while the page under it stayed as it was, is a banner and
     * not part of the page. (The active accessibility window usually excludes the banner
     * already; this keeps the rule for the windows that do include it.)
     */
    public static boolean isBanner(Item hit, Snapshot now, Snapshot baseline) {
        if (baseline == null || now.height <= 0) return false;
        if ((double) hit.y / now.height >= BANNER_BAND) return false;
        return !wasThere(hit, baseline)
                && changedShare(baseline, now, BANNER_BAND, CONTENT_BOTTOM) <= NOTHING_HAPPENED;
    }

    /** The clicked row itself changed: its words, or the state it shows (a switch, a check). */
    public static boolean rowChanged(Item clicked, Snapshot before, Snapshot after) {
        if (clicked == null || before == null || after == null) return false;
        double margin = Math.max(8, before.height * 0.012);
        Set<String> a = rowKeys(before, clicked, margin);
        Set<String> b = rowKeys(after, clicked, margin);
        return !a.equals(b);
    }

    private static Set<String> rowKeys(Snapshot screen, Item row, double margin) {
        Set<String> out = new HashSet<>();
        for (Item i : screen.items) {
            if (i.y < row.top() - margin || i.y > row.bottom() + margin) continue;
            // Focus/selection are side effects of the click itself, not
            // its result: counting them let a tap that navigated nowhere
            // confirm itself (v0.3.18 SEE 0.021 s on the settings list).
            out.add(i.foldedText() + (i.checkable ? (i.checked ? "|c" : "|u") : "")
                    + (i.enabled ? "" : "|d"));
        }
        return out;
    }

    /**
     * SEE. The label is on the screen, spelled out. After a click, a stroke or a key that
     * alone says nothing: the label may have been there all along. So it must be in a place
     * where it was not before, or the page must have been replaced, or the row that was
     * clicked must itself have changed. Something that moved elsewhere meanwhile (a
     * spinner, a clock) does not make the old screen a result. Where a key shows its
     * effect is not known, so after a key any real change of the page counts.
     */
    /**
     * SEE fast path over exact-match hits found without a full tree walk
     * (AccessibilityNodeInfo.findAccessibilityNodeInfosByText). Only the
     * cases decidable from the hits alone return true: a hit clear of
     * the banner band (so the banner rule cannot apply) that is new
     * against the baseline, or any such hit when there is no deed to
     * prove. Everything else returns false and the caller falls back to
     * the full-snapshot {@link #seeSatisfied} — same verdict, the fast
     * path only ever proves, never disproves.
     */
    /** Jaccard overlap of the two screens' word sets, position aside. */
    private static double textOverlap(Snapshot a, Snapshot b) {
        Set<String> x = new HashSet<>(), y = new HashSet<>();
        for (Item i : a.items) if (!i.foldedText().isEmpty()) x.add(i.foldedText());
        for (Item i : b.items) if (!i.foldedText().isEmpty()) y.add(i.foldedText());
        if (x.isEmpty() || y.isEmpty()) return 0;
        int shared = 0;
        for (String t : x) if (y.contains(t)) shared++;
        return (double) shared / (x.size() + y.size() - shared);
    }

    /** The hit's words were nowhere on the baseline screen at all. */
    private static boolean textAbsent(Item hit, Snapshot baseline) {
        String text = hit.foldedText();
        for (Item i : baseline.items) if (i.foldedText().equals(text)) return false;
        return true;
    }

    public static boolean seeFastSatisfied(List<Item> hits, int height,
                                           Snapshot baseline, Deed deed) {
        for (Item hit : hits) {
            if (height > 0 && (double) hit.y / height < BANNER_BAND) continue;
            if (deed == null || baseline == null) return true;
            // After a click, the same words in a new place prove nothing
            // on their own: the tapped row itself, shifted by a scroll or
            // a stale baseline, is exactly that (v0.3.18 false SEE).
            // Only words the baseline never showed prove a click here;
            // everything else waits for the full-snapshot verdict.
            if (deed.kind == Deed.Kind.CLICK) {
                if (textAbsent(hit, baseline)) return true;
            } else if (!wasThere(hit, baseline)) return true;
        }
        return false;
    }

    public static boolean seeSatisfied(List<String> labels, Snapshot now, Snapshot baseline, Deed deed) {
        List<Item> hits = new ArrayList<>();
        for (Item hit : exactMatches(now, labels)) {
            if (!isBanner(hit, now, baseline)) hits.add(hit);
        }
        if (hits.isEmpty()) return false;
        if (deed == null || baseline == null) return true;
        double share = changedShare(baseline, now, BANNER_BAND, CONTENT_BOTTOM);
        switch (deed.kind) {
            case CLICK: {
                // Accuracy over speed: a click is confirmed only by words
                // the baseline never showed, a replaced page, the clicked
                // row's real state change, or a new non-clickable sighting
                // (a title/dialog text, not the row itself) on a page that
                // measurably changed. The tapped row still sitting in the
                // list — same place, shifted, focused — confirms nothing.
                for (Item hit : hits) if (textAbsent(hit, baseline)) return true;
                // A replaced page, not the same words shifted: a scrolled
                // list changes every position bucket (share ~1) while
                // showing the same text set, and must not read as a turn.
                if (share > PAGE_TURNED && textOverlap(baseline, now) <= 0.6) return true;
                // Row-band comparison is only meaningful on a page that
                // stayed put; on a shifted list another row sits in the
                // band and "changed" is just the shift.
                if (share <= 0.30 && rowChanged(deed.clicked, baseline, now)) return true;
                if (share > STROKE_MOVED) {
                    for (Item hit : hits) {
                        if (!hit.clickable && !wasThere(hit, baseline)) return true;
                    }
                }
                return false;
            }
            case KEY:
                for (Item hit : hits) if (!wasThere(hit, baseline)) return true;
                return share > KEY_CHANGED;
            case STROKE:
            default:
                for (Item hit : hits) if (!wasThere(hit, baseline)) return true;
                return false;
        }
    }
}
