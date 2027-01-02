package io.github.papilion.musedive.phone;

import java.text.Normalizer;
import java.util.ArrayList;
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

        /** Identity of what is on screen, for settle detection. Never logged with content. */
        public String fingerprint() {
            StringBuilder b = new StringBuilder();
            b.append(packageName).append('/').append(width).append('x').append(height);
            for (Item i : items) {
                b.append('|').append(i.text).append('@').append(i.x).append(',').append(i.y)
                        .append(',').append(i.w).append('x').append(i.h)
                        .append(i.checked ? 'c' : '-').append(i.selected ? 's' : '-')
                        .append(i.focused ? 'f' : '-').append(i.enabled ? '-' : 'd');
            }
            return b.toString();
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
        if (a.text.isEmpty() || !fold(a.text).equals(fold(b.text))) return false;
        double dx = width <= 0 ? 0 : (double) (a.x - b.x) / width;
        double dy = height <= 0 ? 0 : (double) (a.y - b.y) / height;
        // A row and the text inside it share a centre vertically but not horizontally,
        // so overlapping boxes at one height count as one sighting too.
        boolean overlap = a.left() < b.right() && b.left() < a.right()
                && a.top() < b.bottom() && b.top() < a.bottom();
        return Math.hypot(dx, dy) <= SAME_Y || (overlap && Math.abs(dy) <= SAME_Y);
    }

    /** Items that spell one of the labels out, one per place, in reading order. */
    public static List<Item> exactMatches(Snapshot screen, List<String> labels) {
        Set<String> wanted = folded(labels);
        List<Item> hits = new ArrayList<>();
        for (Item item : screen.items) {
            if (spellsOut(item.text, wanted)) hits.add(item);
        }
        return distinctSightings(hits, screen.width, screen.height);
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
            if (fold(item.text).contains(wanted)) hits.add(item);
        }
        return distinctSightings(hits, screen.width, screen.height);
    }

    /** Where a plan may click: clear of the status bar and the navigation bar. */
    public static boolean inTapRegion(Item item, Snapshot screen) {
        if (screen.width <= 0 || screen.height <= 0) return true;
        double x = (double) item.x / screen.width;
        double y = (double) item.y / screen.height;
        return x >= 0.02 && x <= 0.98 && y >= CONTENT_TOP && y <= 0.955;
    }

    // ------------------------------------------------------- loading / compact

    /**
     * Strong loading phrases only, compared with spaces and punctuation removed
     * ("잠시만 기다려 주세요." and "잠시만기다려주세요" are one phrase). A generic
     * status word such as "처리 중" on a list row is deliberately NOT here: it
     * would make every settle on that screen run to its cap. The verb endings
     * ("처리 중입니다") are what a loading overlay actually says.
     */
    private static final String[] LOADING_PHRASES = {
            "잠시만기다려", "기다려주세요", "로딩중", "불러오는중입니다", "처리중입니다",
            "연결중입니다", "pleasewait", "justamoment", "onemoment", "nowloading",
            "読み込み中", "しばらくお待ち",
    };

    private static String squashed(String text) {
        String folded = fold(text);
        StringBuilder out = new StringBuilder();
        for (int i = 0; i < folded.length(); i++) {
            char c = folded.charAt(i);
            if (c != ' ' && c != '.' && c != '…' && c != '!' && c != '·') out.append(c);
        }
        return out.toString();
    }

    /** Whether one item's text is a loading overlay saying so, in Korean, English or Japanese. */
    public static boolean isLoadingText(String text) {
        String squashed = squashed(text);
        if (squashed.isEmpty() || squashed.length() > 40) return false;
        if (squashed.equals("loading")) return true;
        for (String phrase : LOADING_PHRASES) if (squashed.contains(phrase)) return true;
        return false;
    }

    /** Whether the screen is telling the user to wait. */
    public static boolean showsLoading(Snapshot screen) {
        if (screen == null) return false;
        for (Item item : screen.items) if (isLoadingText(item.text)) return true;
        return false;
    }

    /**
     * What a command hands back, as opposed to what the phone reasons over. The
     * snapshot already drops off-screen and zero-size nodes and merges a row with
     * the text inside it; this also merges the WebView habit of repeating one
     * label on a container and its child, whose centres can sit far apart, and
     * re-checks the bounds so a caller-built snapshot is held to the same rule.
     * Internal matching (SEE, TAP) keeps the full snapshot: only the reply,
     * which a model pays for on every step, is compacted. Field shapes do not
     * change, and nothing is truncated by count - a missing target costs a
     * whole extra round trip, which is the thing being saved.
     */
    public static List<Item> compactItems(Snapshot screen) {
        List<Item> kept = new ArrayList<>();
        if (screen == null) return kept;
        for (Item item : screen.items) {
            if (item.w <= 0 || item.h <= 0) continue;
            if (screen.width > 0 && screen.height > 0
                    && (item.right() <= 0 || item.bottom() <= 0
                            || item.left() >= screen.width || item.top() >= screen.height)) {
                continue;
            }
            if (item.text.trim().isEmpty() && !item.editable) continue;
            int at = -1;
            for (int i = 0; i < kept.size(); i++) {
                if (isSameSighting(kept.get(i), item, screen.width, screen.height)
                        || isContainerRepeat(kept.get(i), item)) { at = i; break; }
            }
            if (at < 0) {
                kept.add(item);
            } else if (betterSighting(item, kept.get(at))) {
                kept.set(at, item);
            }
        }
        return kept;
    }

    /** One label, where either box holds the other's centre: a container and its child. */
    private static boolean isContainerRepeat(Item a, Item b) {
        if (a.text.isEmpty() || !fold(a.text).equals(fold(b.text))) return false;
        return holds(a, b.x, b.y) || holds(b, a.x, a.y);
    }

    private static boolean holds(Item box, int x, int y) {
        return x >= box.left() && x <= box.right() && y >= box.top() && y <= box.bottom();
    }

    /** The more useful sighting; between equals the smaller box, whose centre is the label's. */
    private static boolean betterSighting(Item candidate, Item kept) {
        int a = usefulness(candidate), b = usefulness(kept);
        if (a != b) return a > b;
        return (long) candidate.w * candidate.h < (long) kept.w * kept.h;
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
            out.add(fold(i.text) + "@" + bx + "," + by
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

    private static boolean wasThere(Item hit, Snapshot earlier) {
        String text = fold(hit.text);
        for (Item i : earlier.items) {
            if (!fold(i.text).equals(text)) continue;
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
            out.add(fold(i.text) + (i.checkable ? (i.checked ? "|c" : "|u") : "")
                    + (i.selected ? "|s" : "") + (i.enabled ? "" : "|d") + (i.focused ? "|f" : ""));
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
    public static boolean seeSatisfied(List<String> labels, Snapshot now, Snapshot baseline, Deed deed) {
        List<Item> hits = new ArrayList<>();
        for (Item hit : exactMatches(now, labels)) {
            if (!isBanner(hit, now, baseline)) hits.add(hit);
        }
        if (hits.isEmpty()) return false;
        if (deed == null || baseline == null) return true;
        for (Item hit : hits) {
            if (!wasThere(hit, baseline)) return true;
        }
        double share = changedShare(baseline, now, BANNER_BAND, CONTENT_BOTTOM);
        if (share > PAGE_TURNED) return true;
        switch (deed.kind) {
            case CLICK:
                return rowChanged(deed.clicked, baseline, now);
            case KEY:
                return share > KEY_CHANGED;
            case STROKE:
            default:
                return false;
        }
    }
}
