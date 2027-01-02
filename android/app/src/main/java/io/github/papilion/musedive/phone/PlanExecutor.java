package io.github.papilion.musedive.phone;

import android.content.Context;

import io.github.papilion.musedive.app.TapIndicator;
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
    // 90 s, not 110: the registered node timeout is 120 s, and a step
    // that overshoots its deadline inside a blocking accessibility call
    // plus the final settle used to be able to eat the whole margin
    // (v0.3.8: 120 s node_invoke_timeout, gadget then offline).
    public static final long DEFAULT_LIMIT_MS = 90_000;
    /** Hard cap for one step, whatever the plan limit. */
    public static final long STEP_LIMIT_MS = 25_000;
    public static final int MAX_BACKS = 3;
    public static final int MAX_SCROLLS_UP = 4;
    public static final int MAX_SCROLLS_DOWN = 4;
    public static final int SCROLLS_BELOW_FOLD = 1;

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
    private long stepDeadline;
    private volatile boolean cancelRequested;
    private final Progress progress = new Progress();
    private static volatile PlanExecutor active;
    private static volatile Progress lastProgress;

    /** Live/last plan state for device.health: where it is, since when. */
    static final class Progress {
        volatile boolean running;
        volatile boolean cancelRequested;
        volatile long startedAtMs;
        volatile long deadlineAtMs;
        volatile long stepStartedAtMs;
        volatile long stepDeadlineAtMs;
        volatile long heartbeatAtMs;
        volatile long finishedAtMs;
        volatile int stepIndex = -1;
        volatile int total;
        volatile String verb = "";
        volatile String phase = "idle";
        volatile int fallbackAttempts;
        volatile String outcome = "";
        volatile String reason = "";
        volatile Integer failedStep;
        volatile String exceptionClass = "";
    }

    public static boolean isRunning() {
        PlanExecutor a = active;
        return a != null && a.progress.running;
    }

    /** True while a timed-out plan worker has not actually stopped yet. */
    public static boolean isStopping() {
        PlanExecutor a = active;
        return a != null && a.progress.running && a.cancelRequested;
    }

    public static void requestCancelActive() {
        PlanExecutor a = active;
        if (a != null) {
            a.cancelRequested = true;
            a.progress.cancelRequested = true;
            a.progress.phase = "cancel requested (watchdog)";
            a.progress.heartbeatAtMs = System.currentTimeMillis();
        }
    }

    /** Structured last-plan diagnostics; no screen text, verbs/phases only. */
    public static Map<String, Object> diagnostics() {
        Progress pr = lastProgress;
        if (pr == null) return Json.obj("running", false, "phase", "never ran");
        long now = System.currentTimeMillis();
        Map<String, Object> m = Json.obj(
                "running", pr.running,
                "cancel_requested", pr.cancelRequested,
                "step_index", pr.stepIndex,
                "total", pr.total,
                "verb", pr.verb,
                "phase", pr.phase,
                "fallback_attempts", pr.fallbackAttempts,
                "outcome", pr.outcome,
                "reason", pr.reason,
                "failed_step", pr.failedStep,
                "exception_class", pr.exceptionClass,
                "step_limit_ms", STEP_LIMIT_MS,
                "plan_limit_ms", DEFAULT_LIMIT_MS);
        if (pr.startedAtMs > 0) {
            m.put("started_at_ms", pr.startedAtMs);
            m.put("elapsed_ms", (pr.running ? now : pr.finishedAtMs) - pr.startedAtMs);
            m.put("deadline_in_ms", pr.deadlineAtMs - now);
        }
        if (pr.stepStartedAtMs > 0) {
            m.put("step_elapsed_ms", (pr.running ? now : pr.finishedAtMs) - pr.stepStartedAtMs);
            m.put("step_deadline_in_ms", pr.stepDeadlineAtMs - now);
        }
        if (pr.heartbeatAtMs > 0) m.put("heartbeat_age_ms", now - pr.heartbeatAtMs);
        if (pr.finishedAtMs > 0) m.put("finished_age_ms", now - pr.finishedAtMs);
        return m;
    }

    private void phase(String phase) {
        progress.phase = phase;
        progress.heartbeatAtMs = System.currentTimeMillis();
    }

    private long remainingMs() {
        return stepDeadline - System.currentTimeMillis();
    }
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
        // deleting are the user's and their agent's decision, and the guide says so. Kept.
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
        long startedAt = System.currentTimeMillis();
        deadline = startedAt + Math.max(5000, Math.min(DEFAULT_LIMIT_MS, limitMs));
        stepDeadline = deadline;
        cancelRequested = false;
        progress.running = true;
        progress.cancelRequested = false;
        progress.startedAtMs = startedAt;
        progress.deadlineAtMs = deadline;
        progress.stepStartedAtMs = 0;
        progress.stepDeadlineAtMs = deadline;
        progress.heartbeatAtMs = startedAt;
        progress.finishedAtMs = 0;
        progress.stepIndex = -1;
        progress.total = plan.steps.size();
        progress.verb = "";
        progress.phase = "starting";
        progress.fallbackAttempts = 0;
        progress.outcome = "";
        progress.reason = "";
        progress.failedStep = null;
        progress.exceptionClass = "";
        active = this;
        lastProgress = progress;
        baseline = null;
        deed = null;
        unchecked = false;
        opened.clear();
        openedPackage = null;

        // Resolve OPEN targets behind the first steps (HOME transition):
        // parallel prewarm, no screen action. See service.prewarmOpenAsync.
        List<List<String>> openNames = new ArrayList<>();
        for (PilotPlan.Step s : plan.steps) {
            if (s.verb == PilotPlan.Verb.OPEN) openNames.add(s.labels);
        }
        MuseDiveAccessibilityService svc = MuseDiveAccessibilityService.instance();
        if (svc != null) svc.prewarmOpenAsync(openNames);
        List<Object> done = new ArrayList<>();
        try {
            for (int i = 0; i < plan.steps.size(); i++) {
                long started = System.currentTimeMillis();
                // WAIT_UNTIL is the one step allowed past STEP_LIMIT_MS:
                // holding the run open while the user authenticates is
                // its whole purpose. The plan deadline still bounds it.
                long stepCap = plan.steps.get(i).verb == PilotPlan.Verb.WAIT_UNTIL
                        ? Math.round(plan.steps.get(i).seconds * 1000) + 2000
                        : STEP_LIMIT_MS;
                stepDeadline = Math.min(deadline, started + Math.max(STEP_LIMIT_MS, stepCap));
                progress.stepIndex = i;
                progress.verb = plan.steps.get(i).verb.name();
                progress.stepStartedAtMs = started;
                progress.stepDeadlineAtMs = stepDeadline;
                phase("step " + (i + 1) + " " + progress.verb);
                String reason = "ok";
                try {
                    perform(plan.steps.get(i),
                            i + 1 < plan.steps.size() ? plan.steps.get(i + 1).verb : null);
                } catch (Stop stop) {
                    reason = stop.reason;
                } catch (Throwable e) {
                    // An Error (OOM, stack overflow in a tree walk) must
                    // not kill the invoke thread and take the gadget
                    // connection's reply with it.
                    reason = "inputFailed";
                    progress.exceptionClass = e.getClass().getSimpleName();
                }
                done.add(Json.obj("index", i, "reason", reason,
                        "seconds", (System.currentTimeMillis() - started) / 1000.0));
                if (!reason.equals("ok")) {
                    return finish("not_verified", reason, i, done, plan.steps.size(), startedAt);
                }
            }
            if (unchecked) {
                return finish("not_verified", "nothingChecked", null, done, plan.steps.size(), startedAt);
            }
            return finish("verified", "ok", null, done, plan.steps.size(), startedAt);
        } finally {
            progress.running = false;
            progress.finishedAtMs = System.currentTimeMillis();
            progress.heartbeatAtMs = progress.finishedAtMs;
            if (active == this) active = null;
        }
    }

    private static Map<String, Object> report(String outcome, String reason, Integer failedStep,
                                              List<Object> steps, int total) {
        return Json.obj("outcome", outcome, "reason", reason, "failed_step", failedStep,
                "steps", steps, "total", total);
    }

    private Map<String, Object> finish(String outcome, String reason, Integer failedStep,
                                       List<Object> steps, int total, long startedAt) {
        progress.outcome = outcome;
        progress.reason = reason;
        progress.failedStep = failedStep;
        phase("finished: " + outcome + "/" + reason);
        Map<String, Object> out = report(outcome, reason, failedStep, steps, total);
        out.put("elapsed_ms", System.currentTimeMillis() - startedAt);
        out.put("plan", diagnostics());
        return out;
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
        if (reason.equals("deadline") || reason.equals("stepTimeout") || reason.equals("planTimeout")) {
            return "plan not verified (" + reason + ")" + at
                    + ". The plan hit its time cap and was stopped; device.health last_plan"
                    + " says which step and phase. Look with phone.screen before retrying.";
        }
        if (reason.equals("waitTimeout")) {
            return "plan not verified (waitTimeout)" + at
                    + ". WAIT_UNTIL's condition never appeared (for UNLOCKED: no biometric "
                    + "prompt was seen and dismissed). The screen may have changed anyway: "
                    + "look with phone.screen before retrying; do not re-tap blindly.";
        }
        if (reason.equals("cancelled")) {
            return "plan not verified (cancelled)" + at + ". The user stopped MuseDive during the run. "
                    + "Do not run it again unless asked.";
        }
        return "plan not verified (" + reason + ")" + at
                + ". The screen may have changed anyway: look with phone.screen before retrying.";
    }

    // ------------------------------------------------------------------ steps

    private void perform(PilotPlan.Step step, PilotPlan.Verb nextVerb) throws Stop {
        check();
        switch (step.verb) {
            case HOME:
                // Baseline snapshot only when something will read it:
                // an immediately following OPEN overwrites baseline, and
                // the launcher tree walk was part of HOME's 650-670 ms.
                // HOME's own verification (home package in front) is
                // unchanged either way.
                baseline = goHome(nextVerb != PilotPlan.Verb.OPEN);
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
                if (scroll(step.direction == PilotPlan.Direction.DOWN) <= ScreenLogic.STROKE_MOVED) {
                    throw new Stop("noEffect");
                }
                unchecked = true;
                break;
            case WAIT_UNTIL:
                waitUntil(step);
                break;
            case WAIT:
                long wanted = Math.round(step.seconds * 1000);
                long left = stepDeadline - System.currentTimeMillis();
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

    /** Where the last TAP step's time went, for device.health. */
    private static volatile String lastTapDiag = "never tapped";
    public static String lastTapDiag() { return lastTapDiag; }

    private void tap(List<String> labels) throws Stop {
        long tapStart = System.currentTimeMillis();
        Found found = find(labels);
        long findMs = System.currentTimeMillis() - tapStart;
        check();
        MuseDiveAccessibilityService service = service();
        long entryStart = System.currentTimeMillis();
        MuseDiveAccessibilityService.Entry entry = found.entry != null
                ? found.entry : service.entryFor(found.item);
        long entryMs = System.currentTimeMillis() - entryStart;
        long clickStart = System.currentTimeMillis();
        // Alternating retries (v0.3.22, same rule as phone.tap): click
        // the nearest clickable ancestor first, gesture second, click
        // again — but only while the settled screen shows no effect
        // and the label is still at the same place. A tap that worked
        // (page changed, row state changed, screen still moving, label
        // moved/vanished) is never repeated, so a toggle cannot be
        // tapped back off and a slow transition cannot collect a
        // second tap on the new screen.
        MuseDiveAccessibilityService.TapResult result = null;
        List<String> sequence = new ArrayList<>();
        ScreenLogic.TapMethod firstMethod = null;
        boolean clickAvailable = true;
        java.util.Set<String> triedTargets = new java.util.HashSet<>();
        ScreenLogic.Item target = found.item;
        for (int attempt = 0; attempt < 3; attempt++) {
            check();
            ScreenLogic.TapMethod method = attempt == 0
                    ? ScreenLogic.TapMethod.CLICK
                    : ScreenLogic.tapMethodForAttempt(firstMethod, attempt, clickAvailable);
            MuseDiveAccessibilityService.TapResult clicked = null;
            if (method == ScreenLogic.TapMethod.CLICK) {
                clicked = entry != null ? service.clickEntry(entry, triedTargets)
                        : service.clickPoint(target.x, target.y, triedTargets);
                if (clicked == null) {
                    clickAvailable = false;
                    method = ScreenLogic.TapMethod.GESTURE;
                }
            }
            result = clicked != null ? clicked
                    : service.gesturePoint(target.x, target.y, false, 0);
            if (result.targetKey != null) triedTargets.add(result.targetKey);
            if (!result.ok) {
                // Cancelled gesture that still landed: verify, don't fail.
                MuseDiveAccessibilityService.Settled rested = service.settle(
                        found.screen, 900, false,
                        MuseDiveAccessibilityService.QUIET_MS, 300);
                if (rested.screen != null && ScreenLogic.tapEffectSeen(
                        found.screen, rested.screen, target)) {
                    sequence.add("gesture_cancelled_but_effect");
                    result = new MuseDiveAccessibilityService.TapResult(
                            true, target.x, target.y, "gesture_cancelled_but_effect", null);
                }
                break;
            }
            sequence.add(result.how);
            if (attempt == 0) {
                firstMethod = "click".equals(result.how)
                        ? ScreenLogic.TapMethod.CLICK : ScreenLogic.TapMethod.GESTURE;
            }
            if (attempt == 2) break;
            MuseDiveAccessibilityService.Settled rested = service.settle(
                    found.screen, 900, false,
                    MuseDiveAccessibilityService.QUIET_MS, 300);
            if (!rested.settled || rested.screen == null) break;
            if (ScreenLogic.tapEffectSeen(found.screen, rested.screen, target)) break;
            if (found.screen.packageName != null && rested.screen.packageName != null
                    && !found.screen.packageName.equals(rested.screen.packageName)) break;
            // Fresh entry for the next attempt; the label must still be
            // spelled out at the same place, or the tap is taking
            // effect and must not be repeated.
            List<ScreenLogic.Item> hits = ScreenLogic.exactMatches(rested.screen, labels);
            ScreenLogic.Item stillThere = null;
            for (ScreenLogic.Item hit : hits) {
                if (ScreenLogic.samePlace(target, hit,
                        rested.screen.width, rested.screen.height)) {
                    stillThere = hit;
                    break;
                }
            }
            if (stillThere == null) break;
            target = stillThere;
            entry = service.entryFor(stillThere);
        }
        // TAP measured 4,457 ms of a 5,837 ms plan (v0.3.10) with no
        // breakdown; this splits find (label wait + search/nudge
        // scrolls) from entry lookup from the click itself.
        lastTapDiag = "findMs=" + findMs + " entryMs=" + entryMs
                + " clickMs=" + (System.currentTimeMillis() - clickStart)
                + " edge=" + found.edge + " nudges=" + found.nudges
                + " how=" + String.join(">", sequence)
                + " attempts=" + sequence.size()
                + " ancestorDepth=" + (result == null ? -1 : result.ancestorDepth)
                + " ok=" + (result != null && result.ok)
                + " totalMs=" + (System.currentTimeMillis() - tapStart);
        if (result == null || !result.ok) {
            throw new Stop(AppState.isArmed() ? "inputFailed" : "cancelled");
        }
        baseline = found.screen;
        deed = ScreenLogic.Deed.click(found.item);
        unchecked = true;
    }

    private static final class Found {
        final ScreenLogic.Item item;
        final ScreenLogic.Snapshot screen;
        MuseDiveAccessibilityService.Entry entry;
        boolean edge;
        int nudges;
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
            if (ScreenLogic.comfortableTap(hit, screen)
                    && !ScreenLogic.isBanner(hit, screen, baseline)) {
                hits.add(hit);
            }
        }
        if (hits.isEmpty()) return null;
        if (hits.size() > 1) throw new Stop("labelAmbiguous");
        return new Found(hits.get(0), screen);
    }

    /** The label is visible but clipped by an edge (or in a bar): one place, or null. */
    private Found edgeTarget(List<String> labels, ScreenLogic.Snapshot screen) throws Stop {
        List<ScreenLogic.Item> hits = new ArrayList<>();
        for (ScreenLogic.Item hit : ScreenLogic.exactMatches(screen, labels)) {
            if (!ScreenLogic.comfortableTap(hit, screen)
                    && !ScreenLogic.isBanner(hit, screen, baseline)) {
                hits.add(hit);
            }
        }
        if (hits.isEmpty()) return null;
        if (hits.size() > 1) throw new Stop("labelAmbiguous");
        return new Found(hits.get(0), screen);
    }

    /**
     * The target on this screen, scrolling it toward the middle first when
     * it is clipped by an edge. Measured (v0.3.6): 배터리 at y=2303/2340
     * was outside the tap region, so TAP said labelNotFound and the search
     * scroll moved a full page past it. A short nudge (34% drag) centres
     * such a row; only when it cannot be centred (a fixed bar item) and is
     * still inside the tap region is it tapped where it sits.
     */
    private Found settleTarget(List<String> labels, ScreenLogic.Snapshot screen) throws Stop {
        for (int attempt = 0; attempt < 3; attempt++) {
            Found found = target(labels, screen);
            if (found != null) { found.nudges = attempt; return found; }
            Found edge = edgeTarget(labels, screen);
            if (edge == null) return null;
            edge.edge = true;
            edge.nudges = attempt;
            // A node click does not care where the row sits: only a
            // coordinate gesture needs the row centred. Nudging first
            // cost most of TAP's 4,457 ms (v0.3.10: failed drag +
            // node-action fallback + settles) to move a row whose
            // ACTION_CLICK would have worked at the edge. Click in
            // place when the entry takes it; nudge only for gestures.
            MuseDiveAccessibilityService.Entry entry = service().entryFor(edge.item);
            if (entry != null && service().entryClickable(entry)) {
                edge.entry = entry;
                return edge;
            }
            // A non-clickable label in the top band is a screen title,
            // not a row: the plan is already on the detail screen the
            // label names (v0.3.15: TAP clicked the 배터리 title,
            // baseline was the result screen, SEE said notSeen for
            // 6 s). Report not-found so find() backs out to the list
            // instead of tapping the title.
            if (screen.height > 0 && edge.item.y < screen.height * 0.12
                    && !edge.item.clickable) {
                return null;
            }
            if (attempt == 2) break;
            boolean down = edge.item.y > screen.height / 2;
            if (scroll(down, MuseDiveAccessibilityService.SCROLL_NUDGE_FRACTION)
                    <= ScreenLogic.STROKE_MOVED) break;
            screen = snapshotNow();
        }
        Found edge = edgeTarget(labels, screen);
        if (edge != null && ScreenLogic.inTapRegion(edge.item, screen)
                && (edge.item.clickable || screen.height <= 0
                        || edge.item.y >= screen.height * 0.12)) {
            edge.edge = true;
            return edge;
        }
        return target(labels, screen);
    }

    /** One snapshot, no settle: the caller just acted and re-checks. */
    private ScreenLogic.Snapshot snapshotNow() throws Stop {
        check();
        ScreenLogic.Snapshot screen = service().snapshot();
        // Tree briefly unreadable right after a fast OPEN/transition:
        // retry on the cheap root check instead of failing captureLost
        // (the v0.3.11 OPEN misjudgement, now paid only where needed).
        long until = Math.min(stepDeadline, System.currentTimeMillis() + 600);
        while (screen == null && System.currentTimeMillis() < until) {
            if (!Waits.sleep(10)) throw new Stop("cancelled");
            check();
            if (service().hasReadableRoot()) screen = service().snapshot();
        }
        if (screen == null) {
            String state = service().screenState();
            throw new Stop("off".equals(state) ? "screenOff"
                    : "locked".equals(state) ? "screenLocked" : "captureLost");
        }
        return screen;
    }

    private Found find(List<String> labels) throws Stop {
        phase("tap: waiting for label");
        // Already on screen is the common case after OPEN/SCROLL: one
        // snapshot and go. comesToShow's confirm-on-second-look plus
        // its 40 ms sleep is only for a label that has not appeared yet.
        ScreenLogic.Snapshot first = snapshotNow();
        if (ScreenLogic.exactMatches(first, labels).isEmpty()) {
            // 1 s, not LOAD_TIME_MS: after OPEN/SCROLL the screen is
            // already settled, and the full 2.5 s wait was pure loss in
            // every v0.3.13 labelNotFound (9.5-10.6 s TAP steps). The
            // search scrolls below also give a slow label time to load.
            ScreenLogic.Snapshot waited = comesToShow(700,
                    screen -> !ScreenLogic.exactMatches(screen, labels).isEmpty());
            if (waited != null) first = waited;
        }
        Found found = settleTarget(labels, first);
        if (found != null) return found;
        // Search budget: the old order (down 1, backs 3, up 4, down 4)
        // could burn 12 scrolls and walk out to the launcher before
        // failing. Recover an overshoot first (up), cap the whole
        // search at ~4.5 s, and stop the moment the foreground package
        // is no longer the app being searched.
        long searchDeadline = Math.min(stepDeadline, System.currentTimeMillis() + 4500);
        String searchPkg = first.packageName;
        found = scan(labels, true, SCROLLS_BELOW_FOLD, searchDeadline, searchPkg);
        if (found != null) return found;
        found = scan(labels, false, 2, searchDeadline, searchPkg);
        if (found != null) return found;
        if (backSafe()) {
            for (int i = 0; i < MAX_BACKS; i++) {
                if (System.currentTimeMillis() >= searchDeadline) break;
                ScreenLogic.Snapshot now = snapshotNow();
                if (searchPkg != null && now.packageName != null
                        && !searchPkg.equals(now.packageName)) break;
                if (goBack() <= ScreenLogic.PAGE_TURNED) break;
                ScreenLogic.Snapshot afterBack = snapshotNow();
                found = settleTarget(labels, afterBack);
                if (found != null) return found;
                if (searchPkg != null && afterBack.packageName != null
                        && !searchPkg.equals(afterBack.packageName)) break;
            }
        }
        found = scan(labels, true, 2, searchDeadline, searchPkg);
        if (found != null) return found;
        throw new Stop("labelNotFound");
    }

    private boolean backSafe() {
        for (String name : opened) if (BACK_SAFE_NAMES.contains(name)) return true;
        return openedPackage != null && openedPackage.toLowerCase(java.util.Locale.ROOT).contains("settings");
    }

    private Found scan(List<String> labels, boolean down, int pages,
                       long searchDeadline, String searchPkg) throws Stop {
        for (int i = 0; i < pages; i++) {
            if (System.currentTimeMillis() >= searchDeadline) return null;
            phase("tap: search scroll " + (down ? "down" : "up") + " " + (i + 1) + "/" + pages);
            check();
            if (scroll(down) <= ScreenLogic.STROKE_MOVED) return null;
            ScreenLogic.Snapshot screen = snapshotNow();
            // Left the app being searched (launcher after overshoot/
            // backs in v0.3.13): further scrolling only loses more time.
            if (searchPkg != null && screen.packageName != null
                    && !searchPkg.equals(screen.packageName)) return null;
            Found found = settleTarget(labels, screen);
            if (found != null) return found;
        }
        return null;
    }

    /** Where the last WAIT_UNTIL's time went, for device.health. */
    private static volatile String lastWaitDiag = "never waited";
    public static String lastWaitDiag() { return lastWaitDiag; }

    /**
     * Holds the run open until a condition appears — the biometric
     * hand-off. Before this, a plan that reached a fingerprint prompt
     * either failed its next step (labelNotFound on the lock screen) or
     * the agent's turn ended during a blind WAIT and the app re-locked
     * before the next turn. Here the same phone.run call polls
     * (event-woken, 100 ms fallback) while the user authenticates, and
     * the following steps continue on the unlocked screen.
     *
     * Accuracy rules, per condition:
     *  TEXT: an exact label match confirmed on a full snapshot (the fast
     *        text search only wakes the confirming read). The agent
     *        should name a label that exists only after unlock.
     *  PACKAGE: that package (or family) in front.
     *  UNLOCKED: a biometric prompt must actually be seen first, then
     *        gone with a real app in front. If no prompt ever appears
     *        this times out rather than guessing the app is unlocked —
     *        use TEXT when the post-unlock label is known.
     * A satisfied wait is not verification of the previous action, so
     * `unchecked` is left as it was: a plan still needs SEE to verify.
     */
    private void waitUntil(PilotPlan.Step step) throws Stop {
        long waitStart = System.currentTimeMillis();
        long until = Math.min(stepDeadline,
                waitStart + Math.round(step.seconds * 1000));
        String kind = step.condition == null ? "text"
                : step.condition.name().toLowerCase(java.util.Locale.ROOT);
        phase("wait_until: " + kind);
        boolean promptSeen = false;
        int polls = 0;
        long lastSnapshotAt = 0;
        while (true) {
            check();
            polls++;
            long eventMark = service().lastEventAt();
            long now = System.currentTimeMillis();
            boolean satisfied = false;
            switch (step.condition) {
                case TEXT: {
                    // Fast search wakes, full snapshot decides.
                    if (!service().findExactItems(step.labels).isEmpty()
                            || now - lastSnapshotAt >= 500) {
                        lastSnapshotAt = now;
                        ScreenLogic.Snapshot screen = service().snapshot();
                        satisfied = screen != null
                                && !ScreenLogic.exactMatches(screen, step.labels).isEmpty();
                        // Baseline deliberately untouched: it is the
                        // pre-action screen a following SEE compares
                        // against; overwriting it with the unlocked
                        // screen would make SEE <same label> notSeen.
                    }
                    break;
                }
                case PACKAGE:
                    satisfied = service().isPackageInFront(step.labels.get(0));
                    break;
                case UNLOCKED: {
                    boolean prompt = service().biometricPromptVisible();
                    if (prompt) {
                        promptSeen = true;
                        phase("wait_until: unlocked (prompt seen, waiting for user)");
                    } else if (promptSeen) {
                        String fg = service().foregroundPackage();
                        satisfied = ScreenLogic.isAppPackage(fg,
                                service().homePackage(), context == null ? null
                                        : context.getPackageName());
                        // Baseline untouched, same reason as TEXT.
                    }
                    break;
                }
                default:
                    throw new Stop("inputFailed");
            }
            now = System.currentTimeMillis();
            progress.heartbeatAtMs = now;
            if (satisfied) {
                lastWaitDiag = "condition=" + kind + " promptSeen=" + promptSeen
                        + " polls=" + polls + " totalMs=" + (now - waitStart)
                        + " outcome=satisfied";
                phase("wait_until: satisfied");
                return;
            }
            if (now >= until) {
                lastWaitDiag = "condition=" + kind + " promptSeen=" + promptSeen
                        + " polls=" + polls + " totalMs=" + (now - waitStart)
                        + " outcome=waitTimeout";
                throw new Stop("waitTimeout");
            }
            service().waitForEventSince(eventMark,
                    Math.min(100, Math.max(1, until - now)));
            if (!AppState.isArmed()) throw new Stop("cancelled");
        }
    }

    /** Where the last SEE's time went, for device.health. */
    private static volatile String lastSeeDiag = "never seen";
    public static String lastSeeDiag() { return lastSeeDiag; }

    private void see(List<String> labels) throws Stop {
        phase("see: waiting");
        // Fast path first on every wake: the system's text search finds
        // the label without a full tree walk, and seeFastSatisfied only
        // proves the decidable cases. The full-snapshot seeSatisfied
        // remains the deciding read, throttled to every 120 ms instead
        // of on every accessibility event through the transition
        // animation (SEE measured 480-856 ms, mostly polling walks
        // competing with the app being waited for). Same verdicts:
        // the fast path never disproves, and the full read still runs
        // at least as often as the label can settle.
        long seeStart = System.currentTimeMillis();
        long until = Math.min(stepDeadline, seeStart + SEE_TIMEOUT_MS);
        long lastFullAt = 0;
        int fastChecks = 0, fullSnapshots = 0;
        boolean fastHit = false;
        while (true) {
            check();
            long eventMark = service().lastEventAt();
            fastChecks++;
            List<ScreenLogic.Item> hits = service().findExactItems(labels);
            int height = baseline != null ? baseline.height : service().displaySize()[1];
            if (ScreenLogic.seeFastSatisfied(hits, height, baseline, deed)) {
                fastHit = true;
                break;
            }
            long now = System.currentTimeMillis();
            if (now - lastFullAt >= 120 || lastFullAt == 0) {
                lastFullAt = now;
                fullSnapshots++;
                ScreenLogic.Snapshot screen = service().snapshot();
                if (screen != null
                        && ScreenLogic.seeSatisfied(labels, screen, baseline, deed)) break;
                now = System.currentTimeMillis();
            }
            if (now >= until) {
                lastSeeDiag = "fastChecks=" + fastChecks + " fullSnapshots=" + fullSnapshots
                        + " fastHit=false totalMs=" + (now - seeStart) + " outcome=notSeen";
                throw new Stop("notSeen");
            }
            service().waitForEventSince(eventMark, Math.min(50, Math.max(1, until - now)));
            if (!AppState.isArmed()) throw new Stop("cancelled");
        }
        lastSeeDiag = "fastChecks=" + fastChecks + " fullSnapshots=" + fullSnapshots
                + " fastHit=" + fastHit
                + " totalMs=" + (System.currentTimeMillis() - seeStart);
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
        return scroll(down, MuseDiveAccessibilityService.SCROLL_DRAG_FRACTION);
    }

    private double scroll(boolean down, double dragFraction) throws Stop {
        // Live scroll status on the bubble for the whole step (gesture +
        // settle + movement verification), cleared on every exit path.
        // Posted to the main thread; the step itself pays ~0 ms.
        TapIndicator.showScroll(down);
        try {
            return scrollInner(down, dragFraction);
        } finally {
            TapIndicator.hideScroll();
        }
    }

    private double scrollInner(boolean down, double dragFraction) throws Stop {
        long start = System.currentTimeMillis();
        // No settle before: the previous step already left the screen at
        // rest, and look()'s quiet window was a visible slice of the
        // 1.18-2.48 s SCROLL steps measured on the S23+ (v0.3.6).
        ScreenLogic.Snapshot before = service().snapshot();
        if (before == null) before = look();
        check();
        // Attempt chain, each verified against the screen. A gesture can
        // complete (ok=true from dispatch) and move nothing — measured
        // v0.3.7 on Settings with its recommendation banner: dragPct=56,
        // movedPx=0, screen identical, yet last_scroll said ok=true and
        // the plan failed noEffect with no retry. So ok here means the
        // content measurably moved, and a no-move attempt falls through
        // to the next mechanism instead of failing the step:
        //   full scroll: drag -> node action -> alternate drag
        //   nudge:       drag -> alternate drag -> node action
        // (the node action's fixed ~64% page would overshoot a nudge's
        // purpose, so it is last there; for a full scroll it is the
        // most reliable second attempt).
        boolean full = dragFraction >= MuseDiveAccessibilityService.SCROLL_DRAG_FRACTION;
        // Mechanism that measurably moved this package last time goes
        // first: a failed drag attempt costs its gesture plus a settle
        // (~0.5-1.4 s measured) before the fallback that works runs.
        ScreenLogic.Snapshot origBefore = before;
        String scrollPkg = before.packageName;
        boolean nodeFirst = full && scrollPkg != null
                && "node".equals(service().scrollMechanismFor(scrollPkg));
        StringBuilder attempts = new StringBuilder();
        String lastMechanism = null;
        ScreenLogic.Snapshot after = null;
        double changed = 0;
        Integer moved = null;
        boolean movedOk = false;
        boolean verified = false;
        boolean leftApp = false;
        for (int attempt = 0; attempt < 3 && !movedOk; attempt++) {
            check();
            if (attempt > 0 && remainingMs() < 1500) break;
            progress.fallbackAttempts++;
            phase("scroll attempt " + (attempt + 1) + "/3");
            boolean dispatched;
            String mechanism;
            if (attempt == 0 && nodeFirst) {
                dispatched = service().scrollNodeAction(down);
                mechanism = "node";
            } else if (attempt == 0 || (attempt == 1 && nodeFirst)) {
                dispatched = service().scroll(down, dragFraction);
                mechanism = "drag";
            } else if (attempt == 1 && full) {
                dispatched = service().scrollNodeAction(down);
                mechanism = "node";
            } else if (attempt == 1) {
                dispatched = service().scrollAlternateDrag(down, dragFraction);
                mechanism = "drag";
            } else if (full) {
                dispatched = service().scrollAlternateDrag(down, dragFraction);
                mechanism = "drag";
            } else {
                dispatched = service().scrollNodeAction(down);
                mechanism = "node";
            }
            if (dispatched) lastMechanism = mechanism;
            if (attempts.length() > 0) attempts.append(" | ");
            attempts.append(MuseDiveAccessibilityService.lastScrollDiag());
            if (!dispatched && attempt == 0 && !AppState.isArmed()) {
                throw new Stop("cancelled");
            }
            // Short settle: the drag ends at zero velocity, so the list
            // rests quickly; 40 ms quiet (the general QUIET_MS, down
            // from 60 in v0.3.18 — the badge stays up through settle,
            // so quiet time is perceived scroll time) / 120 ms
            // first-change / 700 ms cap bounds the step without waiting
            // out a long glide. The final verification snapshot inside
            // settle is unchanged, so movement is still measured on a
            // rested screen.
            after = service().settle(before, Math.max(80, Math.min(700, remainingMs() - 100)), false, 40, 120).screen;
            check();
            if (after == null) throw new Stop("captureLost");
            changed = ScreenLogic.changedShare(before, after);
            // Actual content movement: median displacement of items
            // visible on both sides. Unknown (not zero) when a
            // near-full-page move leaves too few common items, and
            // unknown rather than a small number when the page plainly
            // turned over — a movedPx that contradicts changedShare is
            // the v0.3.6 movedPx=0 misrecord.
            moved = ScreenLogic.medianVerticalDisplacement(before, after);
            if (moved != null && changed > ScreenLogic.PAGE_TURNED
                    && Math.abs(moved) < before.height * 0.1) {
                moved = null;
            }
            movedOk = ScreenLogic.scrollMoved(changed, moved, before.height);
            verified = ScreenLogic.scrollVerified(moved, before.height);
            if (before.packageName != null && after.packageName != null
                    && !before.packageName.equals(after.packageName)) {
                // Scrolled out of the app (position lost): stop the
                // chain, report not-ok, and fail the step fast instead
                // of letting TAP search the launcher for ~10 s.
                leftApp = true;
                movedOk = true; // stop chain; verified stays false
                break;
            }
            if (verified && scrollPkg != null && lastMechanism != null) {
                service().rememberScrollMechanism(scrollPkg, lastMechanism);
            }
            if (!movedOk && attempt < 2) {
                // Measure the next attempt from where the screen is now.
                before = after;
            }
        }
        // Top up a short full scroll toward ~64%: node-first moved
        // only 39% on the S23+ (v0.3.11) where the node action had
        // moved 64% before, leaving the target row below the fold for
        // the next TAP to search for. One short drag for the deficit,
        // measured cumulatively from the original screen; if it moves
        // nothing (end of list) the original result stands.
        double topUp = full && verified
                ? ScreenLogic.scrollTopUpFraction(moved, origBefore.height) : 0;
        if (topUp > 0 && remainingMs() > 1500) {
            check();
            progress.fallbackAttempts++;
            phase("scroll top-up");
            boolean dispatched = service().scroll(down, topUp);
            attempts.append(" | topup ").append(MuseDiveAccessibilityService.lastScrollDiag());
            ScreenLogic.Snapshot topped = service().settle(after,
                    Math.max(80, Math.min(700, remainingMs() - 100)), false, 40, 120).screen;
            if (dispatched && topped != null) {
                Integer cumulative = ScreenLogic.medianVerticalDisplacement(origBefore, topped);
                if (cumulative != null && Math.abs(cumulative) > Math.abs(moved)) {
                    moved = cumulative;
                    changed = ScreenLogic.changedShare(origBefore, topped);
                    after = topped;
                }
            }
        }
        MuseDiveAccessibilityService.recordScrollDiag(
                attempts
                        + " movedPx=" + (moved == null ? "unknown" : moved)
                        + (moved != null && before.height > 0
                                ? " movedPct=" + Math.round(100.0 * Math.abs(moved) / before.height)
                                : "")
                        + " changed=" + Math.round(changed * 100) / 100.0
                        // ok means measured movement, never unknown:
                        // v0.3.13 recorded movedPx=unknown ok=true.
                        + " ok=" + verified
                        + (leftApp ? " leftApp=true" : "")
                        + " stepMs=" + (System.currentTimeMillis() - start));
        baseline = origBefore;
        deed = ScreenLogic.Deed.stroke();
        return leftApp ? 0 : changed;
    }

    private ScreenLogic.Snapshot goHome(boolean needBaseline) throws Stop {
        MuseDiveAccessibilityService service = service();
        String home = service.homePackage();
        // Cheap package check first: a full-tree snapshot (~15-30 ms)
        // just to learn we are not home yet was part of HOME's
        // 650-670 ms. The snapshot is taken once, on arrival, where it
        // becomes the baseline.
        if (home != null && service.isPackageInFront(home)) {
            return needBaseline ? snapshotNow() : emptyBaseline(home);
        }
        String firstPackage = service.foregroundPackage();
        check();
        long homeStart = System.currentTimeMillis();
        if (!service.home()) {
            Waits.sleep(200);
            if (!service.home()) {
                throw new Stop(AppState.isArmed() ? "homeNotReached" : "cancelled");
            }
        }
        // Event-woken foreground poll instead of full-tree snapshot
        // polling through the launcher transition, same as OPEN. The
        // 25 ms timeout is only the fallback for an arrival that
        // produces no window event; the arrival check itself is
        // unchanged, so nothing is verified less.
        long until = Math.min(stepDeadline, homeStart + 3500);
        long lastFrontCheck = 0;
        while (true) {
            check();
            long now = System.currentTimeMillis();
            String frontNow = now - lastFrontCheck >= 25
                    ? service.foregroundPackage() : null;
            boolean arrived = home == null
                    ? !java.util.Objects.equals(service.foregroundPackage(), firstPackage)
                    : service.windowEventArrived(home, homeStart - 250)
                            || (frontNow != null && (service.isPackageInFront(home)
                                    // Secure-folder/other launcher than the
                                    // resolved home package still is home.
                                    || frontNow.contains("launcher")));
            if (now - lastFrontCheck >= 25) lastFrontCheck = now;
            if (arrived) break;
            if (now >= until) throw new Stop("homeNotReached");
            long mark = service.lastEventAt();
            service.waitForEventSince(mark, Math.min(25, Math.max(1, until - now)));
            if (!AppState.isArmed()) throw new Stop("cancelled");
        }
        return needBaseline ? snapshotNow() : emptyBaseline(home);
    }

    private ScreenLogic.Snapshot emptyBaseline(String pkg) {
        int[] size = serviceUncheckedSize();
        return new ScreenLogic.Snapshot(new ArrayList<>(), size[0], size[1],
                pkg, System.currentTimeMillis());
    }

    private int[] serviceUncheckedSize() {
        MuseDiveAccessibilityService s = MuseDiveAccessibilityService.instance();
        return s == null ? new int[]{0, 0} : s.displaySize();
    }

    private ScreenLogic.Snapshot open(List<String> names) throws Stop {
        MuseDiveAccessibilityService service = service();
        check();
        long openStart = System.currentTimeMillis();
        phase("open: resolving");
        MuseDiveAccessibilityService.OpenResult result = service.openApp(names);
        check();
        phase("open: polling foreground");
        if (!result.ok) {
            throw new Stop(!AppState.isArmed() ? "cancelled"
                    : result.notFound ? "appNotFound" : "appNotOpened");
        }
        openedPackage = result.packageName;
        long pollStart = System.currentTimeMillis();
        int polls = 0;
        // The app itself in front is the proof; a splash screen with no text
        // still counts, and the next step waits for its label. Poll the
        // foreground package (cheap) instead of snapshotting the whole
        // tree every 200 ms, and accept the topmost application window as
        // well as the active window: during a launch transition the
        // active window can still name SystemUI or the launcher, which
        // used to burn the whole launch timeout and then report
        // appNotOpened for an app that had arrived (the 8.32 s OPEN).
        long until = Math.min(stepDeadline, System.currentTimeMillis() + LAUNCH_TIMEOUT_MS);
        long lastFrontCheck = 0;
        while (true) {
            check();
            polls++;
            long now = System.currentTimeMillis();
            // One sighting is proof: the target package in front cannot
            // be a passing glimpse of something else, and the old
            // second-look confirmation cost 25 ms plus a poll on every
            // OPEN (pollMs measured 617-1,439 ms, v0.3.7). Wake on the
            // window event instead of sleeping 8 ms between IPC polls;
            // isPackageInFront (a getWindows pass in the lagging case)
            // is throttled to 25 ms, the event check is a volatile read.
            boolean frontCheckDue = now - lastFrontCheck >= 25;
            if (frontCheckDue) lastFrontCheck = now;
            if (service.windowEventArrived(result.packageName, pollStart - 250)
                    || (frontCheckDue && service.isPackageInFront(result.packageName))) break;
            if (now >= until) {
                MuseDiveAccessibilityService.recordOpenDiag(openDiag(result, polls,
                        pollStart, 0, openStart) + " " + service.frontDiag()
                        + " outcome=appNotOpened");
                throw new Stop("appNotOpened");
            }
            long mark = service.lastEventAt();
            service.waitForEventSince(mark, Math.min(25, Math.max(1, until - now)));
            if (!AppState.isArmed()) throw new Stop("cancelled");
        }
        // Arrival by window event alone (v0.3.15, OPEN 289 ms) let the
        // next SCROLL/TAP run on a still-transitioning list: scroll
        // fallbacks repeated, TAP find wandered 4.9 s through search
        // scrolls/backs and landed on the battery detail screen, where
        // it "found" the 배터리 title at the edge and clicked it, so
        // SEE's baseline already was the result screen (notSeen, plan
        // 14.3 s). Wait for readable content first — cheap root poll,
        // one snapshot, 600 ms cap — and only then fall back to an
        // empty baseline. captureRetries counts the root polls.
        long captureStart = System.currentTimeMillis();
        int captureRetries = 0;
        ScreenLogic.Snapshot baselineSnap = null;
        long captureUntil = Math.min(stepDeadline, captureStart + 600);
        while (true) {
            check();
            if (service.hasReadableRoot()) {
                baselineSnap = service.snapshot();
                if (baselineSnap != null && !baselineSnap.items.isEmpty()
                        && service.packageInFamily(baselineSnap.packageName, result.packageName)) {
                    break;
                }
                baselineSnap = null;
            }
            long now = System.currentTimeMillis();
            if (now >= captureUntil) break;
            captureRetries++;
            // Event-woken, not 10 ms sleep + full snapshot storm: the
            // app is still launching, and competing tree walks on this
            // thread slow the very transition being waited for. The
            // acceptance criteria above are unchanged (readable root,
            // non-empty items, package family), so accuracy is not
            // traded for the speed.
            long mark = service.lastEventAt();
            service.waitForEventSince(mark, Math.min(50, Math.max(1, captureUntil - now)));
            if (!AppState.isArmed()) throw new Stop("cancelled");
        }
        MuseDiveAccessibilityService.recordOpenDiag(openDiag(result, polls,
                pollStart, System.currentTimeMillis() - captureStart, openStart)
                + " " + service.frontDiag() + " captureRetries=" + captureRetries);
        if (baselineSnap != null) return baselineSnap;
        int[] size = service.displaySize();
        return new ScreenLogic.Snapshot(new ArrayList<>(), size[0], size[1],
                result.packageName, System.currentTimeMillis());
    }

    /**
     * Where an OPEN's seconds went, for device.health. The 0.993 s vs
     * 9.855 s variance on the S23+ is resolve (cold launcher scan) plus
     * poll (cold app start) plus settle; this says which, per run.
     */
    private static String openDiag(MuseDiveAccessibilityService.OpenResult r, int polls,
                                   long pollStart, long settleMs, long openStart) {
        return "pkg=" + r.packageName
                + " fast=" + r.fastPath
                + " resolveMs=" + r.resolveMs
                + " scanCached=" + r.scanCached
                + " pollMs=" + (System.currentTimeMillis() - pollStart - settleMs)
                + " polls=" + polls
                + " settleMs=" + settleMs
                + " totalMs=" + (System.currentTimeMillis() - openStart);
    }

    // ---------------------------------------------------------------- looking

    private MuseDiveAccessibilityService service() throws Stop {
        MuseDiveAccessibilityService service = MuseDiveAccessibilityService.instance();
        if (service == null) throw new Stop("captureLost");
        return service;
    }

    private void check() throws Stop {
        progress.heartbeatAtMs = System.currentTimeMillis();
        if (cancelRequested) throw new Stop("planTimeout");
        if (!AppState.isArmed()) throw new Stop("cancelled");
        long now = System.currentTimeMillis();
        if (now >= deadline) throw new Stop("deadline");
        if (now >= stepDeadline) throw new Stop("stepTimeout");
        if (MuseDiveAccessibilityService.instance() == null) throw new Stop("captureLost");
    }

    /** The screen at rest, or the latest one when it will not rest. */
    private ScreenLogic.Snapshot look() throws Stop {
        check();
        phase("look: settling");
        ScreenLogic.Snapshot screen = service()
                .settle(null, Math.max(100, Math.min(
                        MuseDiveAccessibilityService.SETTLE_CAP_MS, remainingMs())), true).screen;
        check();
        if (screen == null) throw new Stop("captureLost");
        return screen;
    }

    private ScreenLogic.Snapshot afterAction(ScreenLogic.Snapshot before) throws Stop {
        ScreenLogic.Snapshot screen = service().settle(before,
                Math.max(100, Math.min(1500, remainingMs())), false).screen;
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
        return comesToShow(withinMs, test, true);
    }

    private ScreenLogic.Snapshot comesToShow(long withinMs, Test test, boolean confirm)
            throws Stop {
        long until = Math.min(stepDeadline, System.currentTimeMillis() + withinMs);
        while (true) {
            check();
            long eventMark = service().lastEventAt();
            ScreenLogic.Snapshot screen = service().snapshot();
            if (screen != null && test.shows(screen)) {
                if (!confirm) return screen;
                ScreenLogic.Snapshot again = service().snapshot();
                if (again != null && test.shows(again)) return again;
                if (again == null) return screen;
            }
            if (System.currentTimeMillis() >= until) return null;
            // Wake on the accessibility event that changes the screen
            // instead of sleeping a fixed 15 ms between tree walks;
            // 50 ms timeout bounds a screen that changes silently.
            service().waitForEventSince(eventMark, 50);
            if (!AppState.isArmed()) throw new Stop("cancelled");
        }
    }
}
