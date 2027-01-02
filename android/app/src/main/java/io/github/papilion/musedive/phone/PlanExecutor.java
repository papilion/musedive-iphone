package io.github.papilion.musedive.phone;

import android.content.Context;

import io.github.papilion.musedive.core.AppPolicy;
import io.github.papilion.musedive.core.AppPolicyStore;
import io.github.papilion.musedive.core.AppState;
import io.github.papilion.musedive.core.Json;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Runs an ADVPILOT 1 plan, checking every step on the screen before and after.
 *
 * <p>Anything it cannot confirm stops the run; nothing is clicked or typed on a guess,
 * and "verified" is said only when the last thing the plan did was seen to have had an
 * effect. The outcome and reason codes are the upstream ones, and so is the shape of the
 * search: a label that is not on the current screen is looked for further down and up
 * the page, and in Settings — where going back is safe and an app reopens where it was
 * left — on the screens behind this one as well.
 *
 * <p>What Android changes: HOME and OPEN are system actions with a checkable result
 * (which package is in front) instead of a stroke and a search; a label is clicked
 * through its control rather than by steering a pointer onto it, so there is no pointer
 * to confirm and no target that can move under the click; and the SEE rules run over the
 * accessibility tree (see {@link ScreenLogic}).
 *
 * <p>Blocking. Call it off the UI thread. The user's stop is noticed within about 50 ms
 * wherever the run is waiting, and before every action.
 */
public final class PlanExecutor {

    /** Upstream budgets, in milliseconds. */
    public static final long LOAD_TIME_MS = 2500;      // a page may take this long to show a label
    public static final long SEE_TIMEOUT_MS = 6000;    // a result may take this long to appear
    public static final long LAUNCH_TIMEOUT_MS = 6000; // an app may take this long to come up
    public static final long DEFAULT_LIMIT_MS = 110_000;
    public static final int MAX_BACKS = 3;
    public static final int MAX_SCROLLS_UP = 4;
    public static final int MAX_SCROLLS_DOWN = 4;
    public static final int SCROLLS_BELOW_FOLD = 1;
    /** SCROLL UNTIL's bound: ten screenfuls on the phone, then the step says so. */
    public static final int MAX_SCROLL_UNTIL = 10;

    /**
     * Apps in which a missing label is looked for on the screens behind the current one.
     * Elsewhere BACK may leave something the user was in the middle of, so only the plan
     * itself may ask for it.
     */
    private static final Set<String> BACK_SAFE_NAMES = new HashSet<>();
    static {
        BACK_SAFE_NAMES.add("settings");
        BACK_SAFE_NAMES.add("설정");
        BACK_SAFE_NAMES.add("設定");
    }

    private final Context context;
    private long deadline;
    private ScreenLogic.Snapshot baseline;
    private ScreenLogic.Deed deed;
    private boolean unchecked;
    private final Set<String> opened = new HashSet<>();
    private String openedPackage;

    public PlanExecutor(Context context) {
        this.context = context == null ? null : context.getApplicationContext();
    }

    public Context context() { return context; }

    private static final class Stop extends Exception {
        final String reason;
        Stop(String reason) { super(reason); this.reason = reason; }
    }

    /**
     * Runs a plan and answers with step numbers and reason codes only — never anything
     * read from the screen. Keys: outcome (verified | not_verified | blocked), reason,
     * failed_step (0-based, or null), steps (index/reason/seconds), total, and for a plan
     * that did not parse, error and line.
     */
    public Map<String, Object> run(String planText) { return run(planText, DEFAULT_LIMIT_MS); }

    public Map<String, Object> run(String planText, long limitMs) {
        PilotPlan plan;
        try {
            plan = PilotPlan.parse(planText);
        } catch (PilotPlan.ParseError e) {
            return Json.obj("outcome", "blocked", "reason", "invalid_plan", "failed_step", null,
                    "steps", new ArrayList<>(), "total", 0,
                    "error", "invalid plan: " + e.reason + (e.line > 0 ? " at line " + e.line : ""),
                    "line", e.line);
        }
        return run(plan, limitMs);
    }

    public Map<String, Object> run(PilotPlan plan, long limitMs) {
        // The upstream safety policy refuses nothing but an empty plan: sending, paying and
        // deleting are the user's and their agent's decision, and the guide says so. Kept,
        // with one Android addition the user sets on the phone: the app operation policy
        // (AppPolicy), checked before every step and on every OPEN target.
        if (plan.steps.isEmpty()) return report("blocked", "policy", null, new ArrayList<>(), 0);
        if (!AppState.isArmed()) {
            Map<String, Object> out = report("blocked", "cancelled", null, new ArrayList<>(), plan.steps.size());
            out.put("error", "MuseDive is not armed. Nothing was done.");
            return out;
        }
        if (MuseDiveAccessibilityService.instance() == null) {
            Map<String, Object> out = report("blocked", "captureLost", null, new ArrayList<>(), plan.steps.size());
            out.put("error", "the MuseDive accessibility service is not enabled. Nothing was done.");
            return out;
        }
        deadline = System.currentTimeMillis() + Math.max(5000, limitMs);
        baseline = null;
        deed = null;
        unchecked = false;
        opened.clear();
        openedPackage = null;

        List<Object> done = new ArrayList<>();
        for (int i = 0; i < plan.steps.size(); i++) {
            long started = System.currentTimeMillis();
            String reason = "ok";
            try {
                perform(plan.steps.get(i));
            } catch (Stop stop) {
                reason = stop.reason;
            } catch (RuntimeException e) {
                reason = "inputFailed";
            }
            done.add(Json.obj("index", i, "reason", reason,
                    "seconds", (System.currentTimeMillis() - started) / 1000.0));
            if (!reason.equals("ok")) {
                return report("not_verified", reason, i, done, plan.steps.size());
            }
        }
        if (unchecked) return report("not_verified", "nothingChecked", null, done, plan.steps.size());
        return report("verified", "ok", null, done, plan.steps.size());
    }

    private static Map<String, Object> report(String outcome, String reason, Integer failedStep,
                                              List<Object> steps, int total) {
        return Json.obj("outcome", outcome, "reason", reason, "failed_step", failedStep,
                "steps", steps, "total", total);
    }

    /**
     * The error an agent should see for a run that was not verified; null for a verified
     * one. Wording follows the upstream, because what an agent must not do next is the same.
     */
    public static String failureText(Map<String, Object> report) {
        String outcome = Json.str(report, "outcome", "");
        String reason = Json.str(report, "reason", "");
        int total = Json.integer(report, "total", 0);
        Object failed = report.get("failed_step");
        String at = failed instanceof Number
                ? " at step " + (((Number) failed).intValue() + 1) + " of " + total : "";
        if (outcome.equals("verified")) return null;
        if (outcome.equals("blocked")) {
            String error = Json.str(report, "error", "");
            return error.isEmpty() ? "plan blocked (" + reason + "). Nothing was done." : error;
        }
        if (reason.equals("nothingChecked")) {
            return "plan not verified (nothingChecked): every step ran (" + total + " in all), but the last "
                    + "action was not checked with SEE. Look with phone.screen before running any of them again.";
        }
        if (reason.startsWith(AppPolicy.BLOCKED_CODE + ":")) {
            return AppPolicy.refusalMessage(reason) + " The plan stopped" + at
                    + "; earlier steps may already have happened.";
        }
        if (reason.equals("cancelled")) {
            return "plan not verified (cancelled)" + at + ". The user stopped MuseDive during the run. "
                    + "Do not run it again unless asked.";
        }
        return "plan not verified (" + reason + ")" + at
                + ". The screen may have changed anyway: look with phone.screen before retrying.";
    }

    // ------------------------------------------------------------------ steps

    private void perform(PilotPlan.Step step) throws Stop {
        check();
        // App operation policy, per step, on what is in front now - so a plan may
        // HOME its way out of a blocked app but never tap, type or even SEE inside
        // one, including one an earlier step wandered into. OPEN is judged by its
        // target package where the name is resolved; HOME and WAIT are escapes.
        if (step.verb != PilotPlan.Verb.OPEN) checkPolicy(step.verb);
        switch (step.verb) {
            case HOME:
                baseline = goHome();
                deed = null;
                opened.clear();
                openedPackage = null;
                break;
            case OPEN:
                baseline = open(step.labels);
                deed = null;
                opened.clear();
                opened.addAll(ScreenLogic.folded(step.labels));
                break;
            case TAP:
                tap(step.labels);
                break;
            case SEE:
                see(step.labels);
                unchecked = false;
                break;
            case BACK:
                if (goBack() <= ScreenLogic.STROKE_MOVED) throw new Stop("noEffect");
                unchecked = true;
                break;
            case SCROLL:
                if (step.labels.isEmpty()) {
                    if (scroll(step.direction == PilotPlan.Direction.DOWN) <= ScreenLogic.STROKE_MOVED) {
                        throw new Stop("noEffect");
                    }
                    unchecked = true;
                } else {
                    // Finding the label is the check, as SEE's is.
                    scrollUntil(step.direction == PilotPlan.Direction.DOWN, step.labels);
                    unchecked = false;
                }
                break;
            case WAIT:
                long wanted = Math.round(step.seconds * 1000);
                long left = deadline - System.currentTimeMillis();
                if (!Waits.sleep(Math.max(0, Math.min(wanted, left)))) throw new Stop("cancelled");
                check();
                break;
            case TYPE:
                key(() -> {
                    MuseDiveAccessibilityService.TypeResult result = service().typeText(step.text, false);
                    return result.ok ? null : "inputFailed";
                });
                break;
            case ENTER:
                key(() -> service().pressKey("enter") == null ? null : "inputFailed");
                break;
            default:
                throw new Stop("inputFailed");
        }
    }

    /** The app operation policy on what is in front now, for one verb. */
    private void checkPolicy(PilotPlan.Verb verb) throws Stop {
        String refused = AppPolicyStore.refusalCode(
                context, verb.name(), service().foregroundPackage());
        if (refused != null) throw new Stop(refused);
    }

    private interface Action { String run() throws Stop; }

    private void key(Action action) throws Stop {
        ScreenLogic.Snapshot before = look();
        check();
        String failure = action.run();
        if (failure != null) throw new Stop(AppState.isArmed() ? failure : "cancelled");
        afterAction(before);
        baseline = before;
        deed = ScreenLogic.Deed.key();
        unchecked = true;
    }

    private void tap(List<String> labels) throws Stop {
        Found found = find(labels);
        check();
        MuseDiveAccessibilityService service = service();
        MuseDiveAccessibilityService.Entry entry = service.entryFor(found.item);
        MuseDiveAccessibilityService.TapResult result = entry == null
                ? service.tapPoint(found.item.x, found.item.y, false, 0)
                : service.tapEntry(entry, false, 0);
        if (!result.ok) throw new Stop(AppState.isArmed() ? "inputFailed" : "cancelled");
        baseline = found.screen;
        deed = ScreenLogic.Deed.click(found.item);
        unchecked = true;
    }

    private static final class Found {
        final ScreenLogic.Item item;
        final ScreenLogic.Snapshot screen;
        Found(ScreenLogic.Item item, ScreenLogic.Snapshot screen) { this.item = item; this.screen = screen; }
    }

    /**
     * The one place a label a plan wants clicked is at, if it is spelled out there. Two
     * places is ambiguous and stops the run: a plan has no index, and clicking the first
     * of two identical rows is a guess.
     */
    private Found target(List<String> labels, ScreenLogic.Snapshot screen) throws Stop {
        List<ScreenLogic.Item> hits = new ArrayList<>();
        for (ScreenLogic.Item hit : ScreenLogic.exactMatches(screen, labels)) {
            if (ScreenLogic.inTapRegion(hit, screen) && !ScreenLogic.isBanner(hit, screen, baseline)) {
                hits.add(hit);
            }
        }
        if (hits.isEmpty()) return null;
        if (hits.size() > 1) throw new Stop("labelAmbiguous");
        return new Found(hits.get(0), screen);
    }

    private Found find(List<String> labels) throws Stop {
        ScreenLogic.Snapshot first = comesToShow(LOAD_TIME_MS,
                screen -> !ScreenLogic.exactMatches(screen, labels).isEmpty());
        if (first == null) first = look();
        Found found = target(labels, first);
        if (found != null) return found;
        found = scan(labels, true, SCROLLS_BELOW_FOLD);
        if (found != null) return found;
        if (backSafe()) {
            for (int i = 0; i < MAX_BACKS; i++) {
                if (goBack() <= ScreenLogic.PAGE_TURNED) break;
                found = target(labels, look());
                if (found != null) return found;
            }
        }
        found = scan(labels, false, MAX_SCROLLS_UP);
        if (found != null) return found;
        found = scan(labels, true, MAX_SCROLLS_DOWN);
        if (found != null) return found;
        throw new Stop("labelNotFound");
    }

    private boolean backSafe() {
        for (String name : opened) if (BACK_SAFE_NAMES.contains(name)) return true;
        return openedPackage != null && openedPackage.toLowerCase(java.util.Locale.ROOT).contains("settings");
    }

    private Found scan(List<String> labels, boolean down, int pages) throws Stop {
        for (int i = 0; i < pages; i++) {
            if (scroll(down) <= ScreenLogic.STROKE_MOVED) return null;
            Found found = target(labels, look());
            if (found != null) return found;
        }
        return null;
    }

    private void see(List<String> labels) throws Stop {
        ScreenLogic.Snapshot seen = comesToShow(SEE_TIMEOUT_MS,
                screen -> ScreenLogic.seeSatisfied(labels, screen, baseline, deed));
        if (seen == null) throw new Stop("notSeen");
    }

    // --------------------------------------------------------------- gestures

    /** One screen back; returns how much of the screen changed. */
    private double goBack() throws Stop {
        ScreenLogic.Snapshot before = look();
        boolean keyboardWasUp = service().imeVisible();
        check();
        if (!service().back()) throw new Stop(AppState.isArmed() ? "inputFailed" : "cancelled");
        ScreenLogic.Snapshot after = afterAction(before);
        double changed = ScreenLogic.changedShare(before, after);
        // Back with the keyboard up only closes the keyboard, which the tree does not show.
        if (keyboardWasUp && !service().imeVisible()) changed = Math.max(changed, ScreenLogic.STROKE_MOVED + 0.1);
        baseline = before;
        deed = ScreenLogic.Deed.stroke();
        return changed;
    }

    private double scroll(boolean down) throws Stop {
        ScreenLogic.Snapshot before = look();
        return ScreenLogic.changedShare(before, scrollFrom(down, before));
    }

    /** One scroll from a screen already read, so a loop does not re-settle it. */
    private ScreenLogic.Snapshot scrollFrom(boolean down, ScreenLogic.Snapshot before) throws Stop {
        check();
        if (!service().scroll(down)) throw new Stop(AppState.isArmed() ? "inputFailed" : "cancelled");
        // A list keeps gliding after the finger lifts; the settle wait covers it.
        ScreenLogic.Snapshot after = afterAction(before);
        baseline = before;
        deed = ScreenLogic.Deed.stroke();
        return after;
    }

    /**
     * SCROLL UNTIL. The whole search runs on the phone: read, scroll, read,
     * up to {@link #MAX_SCROLL_UNTIL} scrolls, stopping early when a scroll
     * stops moving the page (its end) - one plan step instead of a
     * scroll-and-look model round trip per screenful. Visibility is the looser
     * direct-command match (the label inside a longer WebView line counts),
     * because nothing is clicked on it; a following TAP still has to spell its
     * label out exactly. The app policy is re-checked before every scroll, not
     * only at the step's start, so a page that wanders into a blocked app
     * stops the run instead of being read.
     */
    private void scrollUntil(boolean down, List<String> labels) throws Stop {
        ScreenLogic.Snapshot screen = look();
        if (showsAny(screen, labels)) return;
        for (int i = 0; i < MAX_SCROLL_UNTIL; i++) {
            checkPolicy(PilotPlan.Verb.SCROLL);
            ScreenLogic.Snapshot after = scrollFrom(down, screen);
            checkPolicy(PilotPlan.Verb.SCROLL);   // and on wherever it landed
            if (showsAny(after, labels)) return;
            if (ScreenLogic.changedShare(screen, after) <= ScreenLogic.STROKE_MOVED) break;
            screen = after;
        }
        throw new Stop("labelNotFound");
    }

    private static boolean showsAny(ScreenLogic.Snapshot screen, List<String> labels) {
        for (String label : labels) {
            for (ScreenLogic.Item hit : ScreenLogic.labelMatches(screen, label)) {
                if (screen.width <= 0 || screen.height <= 0
                        || (hit.x >= 0 && hit.x <= screen.width
                                && hit.y >= 0 && hit.y <= screen.height)) {
                    return true;
                }
            }
        }
        return false;
    }

    private ScreenLogic.Snapshot goHome() throws Stop {
        MuseDiveAccessibilityService service = service();
        String home = service.homePackage();
        ScreenLogic.Snapshot first = look();
        if (home != null && home.equals(first.packageName)) return first;
        check();
        if (!service.home()) throw new Stop(AppState.isArmed() ? "homeNotReached" : "cancelled");
        ScreenLogic.Snapshot arrived = comesToShow(3500,
                screen -> home == null
                        ? !java.util.Objects.equals(screen.packageName, first.packageName)
                        : home.equals(screen.packageName));
        if (arrived == null) throw new Stop("homeNotReached");
        return arrived;
    }

    private ScreenLogic.Snapshot open(List<String> names) throws Stop {
        MuseDiveAccessibilityService service = service();
        check();
        MuseDiveAccessibilityService.OpenResult result = service.openApp(names);
        if (!result.ok) {
            if (result.error != null && result.error.startsWith(AppPolicy.BLOCKED_CODE + ":")) {
                throw new Stop(result.error.split(" ")[0]);   // app_policy_blocked:<package>
            }
            throw new Stop(!AppState.isArmed() ? "cancelled"
                    : result.notFound ? "appNotFound" : "appNotOpened");
        }
        openedPackage = result.packageName;
        // The app itself in front is the proof; a splash screen with no text still counts,
        // and the next step waits for its label.
        ScreenLogic.Snapshot arrived = comesToShow(LAUNCH_TIMEOUT_MS,
                screen -> result.packageName != null && result.packageName.equals(screen.packageName));
        if (arrived == null) throw new Stop("appNotOpened");
        ScreenLogic.Snapshot rested = service
                .settle(null, MuseDiveAccessibilityService.SETTLE_CAP_MS, true).screen;
        return rested == null ? arrived : rested;
    }

    // ---------------------------------------------------------------- looking

    private MuseDiveAccessibilityService service() throws Stop {
        MuseDiveAccessibilityService service = MuseDiveAccessibilityService.instance();
        if (service == null) throw new Stop("captureLost");
        return service;
    }

    private void check() throws Stop {
        if (!AppState.isArmed()) throw new Stop("cancelled");
        if (System.currentTimeMillis() >= deadline) throw new Stop("deadline");
        if (MuseDiveAccessibilityService.instance() == null) throw new Stop("captureLost");
    }

    /** The screen at rest, or the latest one when it will not rest. */
    private ScreenLogic.Snapshot look() throws Stop {
        check();
        ScreenLogic.Snapshot screen = service()
                .settle(null, MuseDiveAccessibilityService.SETTLE_CAP_MS, true).screen;
        check();
        if (screen == null) throw new Stop("captureLost");
        return screen;
    }

    private ScreenLogic.Snapshot afterAction(ScreenLogic.Snapshot before) throws Stop {
        // Just enough for the action to land; settle's first-change grace does the rest.
        if (!Waits.sleep(60)) throw new Stop("cancelled");
        ScreenLogic.Snapshot screen = service().settle(before, 3500, false).screen;
        check();
        if (screen == null) throw new Stop("captureLost");
        return screen;
    }

    private interface Test { boolean shows(ScreenLogic.Snapshot screen); }

    /**
     * The screen once it shows what is looked for, confirmed on a second look: a passing
     * glimpse during a transition is not a result, and one look is not enough to say no.
     */
    private ScreenLogic.Snapshot comesToShow(long withinMs, Test test) throws Stop {
        long until = Math.min(deadline, System.currentTimeMillis() + withinMs);
        while (true) {
            check();
            ScreenLogic.Snapshot screen = service().snapshot();
            if (screen != null && test.shows(screen)) {
                if (!Waits.sleep(120)) throw new Stop("cancelled");
                ScreenLogic.Snapshot again = service().snapshot();
                if (again != null && test.shows(again)) return again;
                if (again == null) return screen;
            }
            if (System.currentTimeMillis() >= until) return null;
            if (!Waits.sleep(100)) throw new Stop("cancelled");
        }
    }
}
