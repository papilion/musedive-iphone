package io.github.papilion.musedive.phone;

import android.content.Context;
import android.os.Build;
import android.util.Base64;

import io.github.papilion.musedive.app.PilotService;
import io.github.papilion.musedive.app.TapIndicator;
import io.github.papilion.musedive.core.AppState;
import io.github.papilion.musedive.core.CommandHandler;
import io.github.papilion.musedive.core.Json;
import io.github.papilion.musedive.protocol.MuseBridge;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.function.Supplier;

/**
 * The gadget commands Muse calls: camera.capture, phone.screen / tap / type / key /
 * swipe / open / home / back / run, and device.health. device.guide is the bridge's.
 *
 * <p>Result shapes follow the iPhone version so an agent that knows one knows the other:
 * an action waits for the screen to settle and answers with {@code texts}, {@code settled}
 * and, when it can be told, {@code screen_changed}; a tap adds tapped_x / tapped_y and the
 * display size; typing adds method, committed and length; a plan adds outcome, reason and
 * failed_step. Android adds what the tree knows and OCR did not (clickable, editable,
 * checked, the foreground package) and drops what only a pointer had
 * (confirmed_pointer, top_hidden, the keyboard-bridge fields). See notes-B.
 *
 * <p>Coordinates are <b>display pixels</b>, origin top left — not the iPhone's logical
 * points, and not image pixels. A screenshot is downscaled and says so in {@code scale}
 * (image pixels per display pixel), with image_width / image_height beside width / height.
 *
 * <p>Nothing runs unless the user armed the app, device.health excepted; the bridge
 * refuses earlier, and this refuses again so no other caller can skip it. Commands are
 * serialised here too. Blocking: call off the UI thread.
 */
public final class PhoneController implements CommandHandler {

    /** Where phone.screen uploads its JPEG. The device guide must name the same path. */
    public static final String SCREEN_IMAGE_PATH = "gadget-data/android-screen.jpg";
    private static final int MAX_IMAGE_DIMENSION = 768;

    private final Context context;
    private final Supplier<MuseBridge> bridge;
    private final Object lock = new Object();

    /**
     * Hard wall-clock caps per command, all well inside the registered
     * node timeouts (Commands: open/tap 45 s, run 120 s, ...). v0.3.8's
     * OPEN died inside the handler (a self-recursive launchIntent threw
     * StackOverflowError) and no reply ever went out, so the node waited
     * its full 45 s and the gadget read as offline; the plan path had the
     * same shape at 120 s. Every command now runs on a worker under a cap:
     * whatever blocks inside — tree IPC, a gesture callback, a label scan,
     * an Error — the caller answers by cap + 1 s with a partial result,
     * and device.health keeps answering throughout. phone.open's cap is
     * 10 s: resolve is cached/direct, arrival poll is 6 s, settle 150 ms,
     * so a healthy OPEN is ~1 s and 10 s is already a failure worth
     * reporting instead of waiting out.
     */
    static long commandCapMs(String command) {
        switch (command == null ? "" : command) {
            case "phone.open": return 10_000;
            case "phone.key": return 10_000;
            case "phone.back": return 12_000;
            case "phone.swipe": return 15_000;
            case "camera.capture": return 20_000;
            case "phone.screen": return 20_000;
            case "phone.tap": return 20_000;
            case "phone.home": return 27_000;
            case "phone.type": return 40_000;
            case "phone.run": return 100_000;
            case "device.wait_for": return 75_000;
            default: return 15_000;
        }
    }

    /** True while a capped-out command worker has not actually stopped. */
    private static volatile boolean workerStopping;

    public static boolean isWorkerStopping() { return workerStopping; }

    public PhoneController(Context context, Supplier<MuseBridge> bridge) {
        this.context = context == null ? null : context.getApplicationContext();
        this.bridge = bridge;
    }

    @Override
    public Map<String, Object> handle(String command, Map<String, Object> params) {
        Map<String, Object> p = params == null ? Json.obj() : params;
        if ("device.health".equals(command)) return health();
        if (PlanExecutor.isStopping() || workerStopping) {
            return fail("the previous command hit its time cap and is still stopping; "
                    + "device.health last_plan/last_open say where. Try again in a few seconds.");
        }
        // Worker + hard cap around the whole dispatch (see commandCapMs):
        // the reply must go out even if a blocking accessibility call or
        // an Error inside never comes back. Health above bypasses this.
        return runWithCap(command, () -> dispatchLocked(command, p));
    }

    private Map<String, Object> dispatchLocked(String command, Map<String, Object> p) {
        synchronized (lock) {
            if (!AppState.isArmed()) {
                return fail("MuseDive is not armed on this phone. The user has to open MuseDive and "
                        + "arm it; device.health says where things stand.");
            }
            MuseDiveAccessibilityService service = MuseDiveAccessibilityService.instance();
            if (service == null) {
                return fail("the MuseDive accessibility service is not enabled. The user has to turn it on "
                        + "in Android Settings > Accessibility > MuseDive.");
            }
            try {
                switch (command == null ? "" : command) {
                    case "camera.capture": return captureCamera(service, p);
                    case "phone.screen": return captureScreen(service, p);
                    case "phone.tap": return tap(service, p, false);
                    case "phone.type": return type(service, p);
                    case "phone.key": return key(service, p);
                    case "phone.swipe": return swipe(service, p);
                    case "phone.home": return home(service);
                    case "phone.back": return back(service);
                    case "phone.open": return open(service, p);
                    case "phone.run": return run(service, p);
                    case "device.wait_for": return waitFor(service, p);
                    default: return fail("unknown command: " + command);
                }
            } catch (Throwable e) {
                // The class only: a message from deep in the tree could carry screen text.
                // Throwable, not RuntimeException: an Error must not kill the
                // invoke thread and lose the reply (gadget then looks offline).
                return fail(command + " failed (" + e.getClass().getSimpleName()
                        + "). The screen may have changed anyway: look with phone.screen before retrying.");
            }
        }
    }

    /**
     * Runs one command on a worker under its hard cap. On timeout the
     * worker is interrupted (every wait in the phone package notices:
     * Waits.sleep, gesture/screenshot latches, plan deadlines) and given
     * 1 s to stop; if it still has not, the partial result below goes out
     * anyway and new commands are refused until it stops, rather than
     * acting concurrently with a stuck worker. The lock is held by the
     * worker, not the caller, so a stuck worker cannot wedge the caller
     * past the cap — only later commands, which the stopping check above
     * turns away with an explanation. device.health never takes the lock.
     */
    private Map<String, Object> runWithCap(String command,
                                           Supplier<Map<String, Object>> body) {
        long capMs = commandCapMs(command);
        java.util.concurrent.atomic.AtomicReference<Map<String, Object>> result =
                new java.util.concurrent.atomic.AtomicReference<>();
        Thread worker = new Thread(() -> {
            try {
                result.set(body.get());
            } catch (Throwable e) {
                result.set(fail(command + " failed (" + e.getClass().getSimpleName()
                        + "). The screen may have changed anyway: look with phone.screen before retrying."));
            } finally {
                workerStopping = false;
            }
        }, "musedive-command");
        worker.setDaemon(true);
        long start = System.currentTimeMillis();
        worker.start();
        try {
            worker.join(capMs);
            if (worker.isAlive()) {
                workerStopping = true;
                PlanExecutor.requestCancelActive();
                worker.interrupt();
                worker.join(1000);
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            workerStopping = true;
            PlanExecutor.requestCancelActive();
            worker.interrupt();
        }
        Map<String, Object> out = result.get();
        if (out != null) return out;
        // Partial result: what is known, honestly labelled. last_open /
        // last_plan in the payload say where it stopped; the screen may
        // have changed anyway, so this is not a safe blind retry.
        Map<String, Object> payload = Json.obj(
                "command", command,
                "cap_ms", capMs,
                "elapsed_ms", System.currentTimeMillis() - start,
                "worker_stopping", worker.isAlive(),
                "last_open", MuseDiveAccessibilityService.lastOpenDiag(),
                "last_scroll", MuseDiveAccessibilityService.lastScrollDiag(),
                "last_plan", PlanExecutor.diagnostics(),
                "last_tap", PlanExecutor.lastTapDiag(),
                "last_see", PlanExecutor.lastSeeDiag(),
                "last_wait", PlanExecutor.lastWaitDiag(),
                "snapshot_cache", MuseDiveAccessibilityService.snapshotCacheDiag(),
                "command_worker_stopping", workerStopping);
        return Json.obj("ok", false,
                "error", command + " hit its " + (capMs / 1000) + " s time cap and was cancelled; "
                        + "the screen may have changed anyway. Look with phone.screen / "
                        + "device.health before retrying.",
                "payload", payload);
    }

    // ----------------------------------------------------------------- health

    private Map<String, Object> health() {
        MuseDiveAccessibilityService service = MuseDiveAccessibilityService.instance();
        MuseBridge muse = bridge == null ? null : bridge.get();
        Map<String, Object> payload = Json.obj(
                "ready", service != null && AppState.isArmed(),
                "armed", AppState.isArmed(),
                "accessibility_connected", service != null,
                "muse_connected", muse != null && muse.isConnected(),
                "platform", "android",
                "android_sdk", Build.VERSION.SDK_INT,
                "model", Build.MODEL,
                // Diagnostics without adb: what the last tap ring attempt
                // did (mechanism, canDrawOverlays at attempt and now,
                // window type, addView result, attach/draw, actual hold),
                // whether the bubble window is really up, and where the
                // last OPEN's time went (resolve/poll/settle).
                "tap_indicator", TapIndicator.diagnostics(context),
                "bubble", PilotService.bubbleDiagnostics(context),
                "last_open", MuseDiveAccessibilityService.lastOpenDiag(),
                "last_scroll", MuseDiveAccessibilityService.lastScrollDiag(),
                "last_plan", PlanExecutor.diagnostics(),
                "last_tap", PlanExecutor.lastTapDiag(),
                "last_see", PlanExecutor.lastSeeDiag(),
                "last_wait", PlanExecutor.lastWaitDiag(),
                "snapshot_cache", MuseDiveAccessibilityService.snapshotCacheDiag(),
                "command_worker_stopping", workerStopping);
        if (context != null) {
            try {
                android.content.pm.PackageInfo info = context.getPackageManager()
                        .getPackageInfo(context.getPackageName(), 0);
                payload.put("app_version", info.versionName);
                payload.put("app_version_code", info.getLongVersionCode());
            } catch (RuntimeException | android.content.pm.PackageManager.NameNotFoundException ignored) {
                // Version is a nicety; health still answers without it.
            }
        }
        if (service != null) {
            int[] size = service.displaySize();
            payload.put("screen_width", size[0]);
            payload.put("screen_height", size[1]);
            payload.put("coordinate_unit", "display_pixels");
            // Which app is in front is screen content of a sort: only while armed.
            if (AppState.isArmed()) payload.put("foreground_package", service.foregroundPackage());
        }
        return Json.obj("ok", true, "payload", payload);
    }

    // -------------------------------------------------------------- observing

    private Map<String, Object> captureCamera(MuseDiveAccessibilityService service, Map<String, Object> p) {
        MuseDiveAccessibilityService.Shot shot = service.screenshot(
                Json.integer(p, "max_dimension", MAX_IMAGE_DIMENSION), Json.num(p, "quality", 0.65));
        if (shot.jpeg == null) return fail(shot.error);
        Map<String, Object> payload = Json.obj(
                "format", "jpeg-base64",
                "data_base64", Base64.encodeToString(shot.jpeg, Base64.NO_WRAP));
        imageFields(payload, shot);
        return Json.obj("ok", true, "payload", payload);
    }

    private Map<String, Object> captureScreen(MuseDiveAccessibilityService service, Map<String, Object> p) {
        boolean includeImage = Json.bool(p, "include_image", true);
        boolean upload = Json.bool(p, "upload", true);
        // A longer quiet window for a read whose coordinates the
        // caller will tap: 40 ms called a still-drifting list
        // settled and its y moved between calls (2027-01-01).
        MuseDiveAccessibilityService.Settled rested = service.settle(null, 1500, true, 120, 300);
        ScreenLogic.Snapshot screen = rested.screen;
        if (screen == null) {
            String state = service.screenState();
            Map<String, Object> payload = Json.obj("screen_state", state);
            return Json.obj("ok", false, "payload", payload, "error",
                    "off".equals(state) ? "the screen is off"
                    : "locked".equals(state) ? "the screen is locked"
                    : "there is no window to read right now; try again");
        }
        Map<String, Object> payload = Json.obj(
                "width", screen.width,
                "height", screen.height,
                "coordinate_unit", "display_pixels",
                "foreground_package", screen.packageName,
                "screen_state", service.screenState(),
                "keyboard_visible", service.imeVisible(),
                "settled", rested.settled,
                "texts", formatTexts(screen));
        if (rested.movedPx != null) payload.put("settle_moved_px", rested.movedPx);
        if (includeImage || upload) {
            MuseDiveAccessibilityService.Shot shot = service.screenshot(
                    Json.integer(p, "max_dimension", MAX_IMAGE_DIMENSION), Json.num(p, "quality", 0.62));
            if (shot.jpeg == null) {
                // The texts are the point of this command; a secure screen still has a tree.
                payload.put("image_error", shot.error);
            } else {
                imageFields(payload, shot);
                if (includeImage) {
                    payload.put("format", "jpeg-base64");
                    payload.put("data_base64", Base64.encodeToString(shot.jpeg, Base64.NO_WRAP));
                }
                if (upload) {
                    MuseBridge muse = bridge == null ? null : bridge.get();
                    if (muse != null && muse.uploadFile(SCREEN_IMAGE_PATH, shot.jpeg,
                            "android-screen.jpg", "image/jpeg")) {
                        payload.put("vm_image_path", SCREEN_IMAGE_PATH);
                    }
                }
            }
        }
        return Json.obj("ok", true, "payload", payload);
    }

    private static void imageFields(Map<String, Object> payload, MuseDiveAccessibilityService.Shot shot) {
        payload.put("width", shot.displayWidth);
        payload.put("height", shot.displayHeight);
        payload.put("image_width", shot.imageWidth);
        payload.put("image_height", shot.imageHeight);
        payload.put("scale", shot.scale);
        payload.put("coordinate_unit", "display_pixels");
    }

    /**
     * x, y is each item's centre to tap, w, h its size, in display pixels. Flags are only
     * present when they say something, so a plain label stays the five fields it always was.
     */
    static List<Object> formatTexts(ScreenLogic.Snapshot screen) {
        List<Object> out = new ArrayList<>();
        if (screen == null) return out;
        for (ScreenLogic.Item item : screen.items) {
            Map<String, Object> row = Json.obj("text", item.text, "x", item.x, "y", item.y,
                    "w", item.w, "h", item.h);
            if (item.clickable) row.put("clickable", true);
            if (item.editable) row.put("editable", true);
            if (item.focused) row.put("focused", true);
            if (!item.enabled) row.put("enabled", false);
            if (item.checkable) row.put("checked", item.checked);
            if (item.selected) row.put("selected", true);
            if (item.scrollable) row.put("scrollable", true);
            if (item.description) row.put("description", true);
            if (item.viewId != null && !item.viewId.isEmpty()) row.put("id", item.viewId);
            out.add(row);
        }
        return out;
    }

    /**
     * What an action answers: the screen once it has come to rest, whether it rested, and
     * whether it changed. A quiet screen alone does not prove success, and a screen still
     * moving gets no screen_changed at all rather than a guess.
     */
    private Map<String, Object> actionResult(MuseDiveAccessibilityService service,
                                             ScreenLogic.Snapshot before, Double fixedWaitS,
                                             boolean alreadyWaited, Map<String, Object> fields,
                                             String error) {
        return actionResult(service, before, fixedWaitS, alreadyWaited, fields, error,
                MuseDiveAccessibilityService.SETTLE_CAP_MS);
    }

    private Map<String, Object> actionResult(MuseDiveAccessibilityService service,
                                             ScreenLogic.Snapshot before, Double fixedWaitS,
                                             boolean alreadyWaited, Map<String, Object> fields,
                                             String error, long settleCapMs) {
        return actionResult(service, before, fixedWaitS, alreadyWaited, fields, error,
                settleCapMs, MuseDiveAccessibilityService.QUIET_MS);
    }

    private Map<String, Object> actionResult(MuseDiveAccessibilityService service,
                                             ScreenLogic.Snapshot before, Double fixedWaitS,
                                             boolean alreadyWaited, Map<String, Object> fields,
                                             String error, long settleCapMs, long quietMs) {
        boolean settled;
        ScreenLogic.Snapshot screen;
        if (fixedWaitS != null) {
            Waits.sleep(Math.round(Math.max(0.1, Math.min(5.0, fixedWaitS)) * 1000));
            MuseDiveAccessibilityService.Settled rested = service.settle(null, 400, true);
            screen = rested.screen;
            settled = rested.settled;
        } else {
            MuseDiveAccessibilityService.Settled rested = service.settle(before,
                    settleCapMs, alreadyWaited, quietMs,
                    MuseDiveAccessibilityService.FIRST_CHANGE_MS);
            screen = rested.screen;
            settled = rested.settled;
        }
        Map<String, Object> payload = fields == null ? Json.obj() : fields;
        payload.put("texts", formatTexts(screen));
        payload.put("settled", settled);
        if (screen != null) {
            payload.put("foreground_package", screen.packageName);
            payload.put("keyboard_visible", service.imeVisible());
            if (!payload.containsKey("width")) payload.put("width", screen.width);
            if (!payload.containsKey("height")) payload.put("height", screen.height);
            if (settled && before != null) {
                payload.put("screen_changed", ScreenLogic.screenChanged(before, screen));
            }
        }
        if (error == null) return Json.obj("ok", true, "payload", payload);
        return Json.obj("ok", false, "error", error, "payload", payload);
    }

    // ---------------------------------------------------------------- actions

    /**
     * phone.tap. A single tap first tries ACTION_CLICK on the target
     * (or its nearest clickable ancestor, for a label or a point
     * alike), then the gesture. If the settled screen shows no effect
     * at all (screen_changed=false and the tapped row unchanged), it
     * retries alternating click/gesture, up to 3 attempts total —
     * v0.3.22: some rows answer only ACTION_CLICK and ignore the
     * gesture, others the reverse, and one silent no-op used to end
     * the turn. Accuracy guards: no retry while the screen is still
     * moving, none when the label moved/vanished or the foreground
     * package changed (the tap may be taking effect), none for
     * double/long/focus taps, and a row state change counts as an
     * effect so a toggle is never tapped back off.
     */
    private Map<String, Object> tap(MuseDiveAccessibilityService service, Map<String, Object> p, boolean focus) {
        String label = Json.str(p, "label", "").trim();
        boolean doubleTap = Json.bool(p, "double", false);
        long longPressMs = Json.has(p, "long_press_ms") ? Json.integer(p, "long_press_ms", 0) : 0;
        ScreenLogic.Snapshot before = focus ? null : service.snapshot();
        boolean snappedToRow = false;
        boolean keyboardBefore = service.imeVisible();
        MuseDiveAccessibilityService.Entry entry = null;
        ScreenLogic.Item targetItem = null;
        double pointX = 0, pointY = 0;
        boolean byLabel = !label.isEmpty();
        int index = Math.max(0, Json.integer(p, "index", 0));
        if (byLabel) {
            List<MuseDiveAccessibilityService.Entry> found = service.findLabel(label);
            if (index >= found.size()) {
                return fail(found.isEmpty()
                        ? "label not found on screen: " + label
                        : "label " + label + " matches " + found.size() + " places; there is no index " + index);
            }
            // A row clipped by the bottom/top edge is scrolled toward the
            // middle first (same rule as a plan TAP): tapping the clipped
            // centre is how edge rows were missed (배터리 y=2303/2340).
            ScreenLogic.Snapshot screenNow = service.snapshot();
            entry = found.get(index);
            if (screenNow != null && !ScreenLogic.comfortableTap(entry.item, screenNow)) {
                boolean nudgeDown = entry.item.y > screenNow.height / 2;
                TapIndicator.showScroll(nudgeDown);
                try {
                    if (service.scroll(nudgeDown,
                            MuseDiveAccessibilityService.SCROLL_NUDGE_FRACTION)) {
                        service.settle(null, 900, true, 100, 300);
                        List<MuseDiveAccessibilityService.Entry> again = service.findLabel(label);
                        if (index < again.size()) entry = again.get(index);
                    }
                } finally {
                    TapIndicator.hideScroll();
                }
            }
            targetItem = entry.item;
            pointX = entry.item.x;
            pointY = entry.item.y;
            // The nudge may have moved the screen; the effect baseline
            // is the screen the tap actually lands on.
            if (!focus) before = service.snapshot();
        } else if (Json.has(p, "x") && Json.has(p, "y")) {
            pointX = Json.num(p, "x", 0);
            pointY = Json.num(p, "y", 0);
            if (!focus && !doubleTap) {
                // Let a drifting list come to rest, then snap the
                // screenshot coordinate to the row it now falls in
                // and tap that row's node: a stale point on a
                // shifted switch row gestured at nothing the tree
                // could click (2027-01-01).
                MuseDiveAccessibilityService.Settled rested =
                        service.settle(null, 1200, true, 100, 300);
                if (rested.screen != null) {
                    before = rested.screen;
                    ScreenLogic.Item row = ScreenLogic.snapPointToRow(
                            (int) Math.round(pointX), (int) Math.round(pointY),
                            rested.screen.items, rested.screen.height);
                    if (row != null) {
                        entry = service.entryFor(row);
                        targetItem = row;
                        pointX = row.x;
                        pointY = row.y;
                        snappedToRow = true;
                    }
                }
            }
        } else {
            return fail("phone.tap requires x and y, or label");
        }

        boolean retryable = !focus && !doubleTap && before != null;
        java.util.Set<String> triedTargets = new java.util.HashSet<>();
        Double waitS = Json.has(p, "wait_s") ? Json.num(p, "wait_s", 0) : null;
        MuseDiveAccessibilityService.TapResult result = null;
        List<String> sequence = new ArrayList<>();
        ScreenLogic.TapMethod firstMethod = null;
        boolean clickAvailable = true;
        int maxAttempts = retryable ? 3 : 1;
        for (int attempt = 0; attempt < maxAttempts; attempt++) {
            if (!retryable) {
                result = byLabel ? service.tapEntry(entry, doubleTap, longPressMs)
                        : service.tapPoint(pointX, pointY, doubleTap, longPressMs);
            } else {
                ScreenLogic.TapMethod method = attempt == 0
                        ? ScreenLogic.TapMethod.CLICK
                        : ScreenLogic.tapMethodForAttempt(firstMethod, attempt, clickAvailable);
                MuseDiveAccessibilityService.TapResult clicked = null;
                if (method == ScreenLogic.TapMethod.CLICK) {
                    // Exclude targets that already took an action with
                    // no effect: retrying the same container is how a
                    // coordinate tap stayed dead for 3 attempts while
                    // the label tap (different node) worked.
                    clicked = longPressMs >= 100
                            ? (entry != null ? service.longClickEntry(entry, triedTargets)
                                    : service.longClickPoint(pointX, pointY, triedTargets))
                            : (entry != null ? service.clickEntry(entry, triedTargets)
                                    : service.clickPoint(pointX, pointY, triedTargets));
                    if (clicked == null) {
                        clickAvailable = false;
                        method = ScreenLogic.TapMethod.GESTURE;
                    }
                }
                result = clicked != null ? clicked
                        : service.gesturePoint(pointX, pointY, false, longPressMs);
                if (result != null && result.targetKey != null) {
                    triedTargets.add(result.targetKey);
                }
                if (attempt == 0) {
                    firstMethod = result.how != null && result.how.contains("click")
                            ? ScreenLogic.TapMethod.CLICK : ScreenLogic.TapMethod.GESTURE;
                }
            }
            if (result == null || !result.ok) break;
            sequence.add(result.how);
            if (!retryable || attempt == maxAttempts - 1) break;
            // Did it do anything? A longer first-change grace than the
            // plain settle: retrying into a slow transition could land
            // the second tap on the new screen.
            MuseDiveAccessibilityService.Settled rested;
            if (attempt == 0 && waitS != null) {
                Waits.sleep(Math.round(Math.max(0.1, Math.min(5.0, waitS)) * 1000));
                rested = service.settle(null, 400, true);
            } else {
                rested = service.settle(before, 900, false,
                        MuseDiveAccessibilityService.QUIET_MS, 300);
            }
            if (!rested.settled || rested.screen == null) break;
            if (ScreenLogic.tapEffectSeen(before, rested.screen, targetItem)) break;
            if (service.imeVisible() != keyboardBefore) break;
            if (before.packageName != null && rested.screen.packageName != null
                    && !before.packageName.equals(rested.screen.packageName)) break;
            if (!AppState.isArmed()) break;
            if (byLabel) {
                // Re-resolve fresh: a stale node refuses the click, and
                // a label that moved or vanished means the first tap is
                // taking effect after all — do not tap again.
                List<MuseDiveAccessibilityService.Entry> again = service.findLabel(label);
                if (index >= again.size()) break;
                MuseDiveAccessibilityService.Entry fresh = again.get(index);
                int[] size = service.displaySize();
                if (!ScreenLogic.samePlace(targetItem, fresh.item, size[0], size[1])) break;
                entry = fresh;
                targetItem = fresh.item;
                pointX = fresh.item.x;
                pointY = fresh.item.y;
            }
        }
        if (result == null || !result.ok) {
            // A cancelled/timed-out gesture may still have landed (app
            // opened while reporting refused, 2026-12-30): verify on
            // the settled screen before declaring failure. No effect
            // seen stays a failure — never a false success.
            if (result != null && before != null && AppState.isArmed()) {
                MuseDiveAccessibilityService.Settled rested = service.settle(
                        before, 900, false, MuseDiveAccessibilityService.QUIET_MS, 300);
                if (rested.screen != null
                        && (ScreenLogic.tapEffectSeen(before, rested.screen, targetItem)
                        || (before.packageName != null && rested.screen.packageName != null
                                && !before.packageName.equals(rested.screen.packageName)))) {
                    Map<String, Object> fields = Json.obj(
                            "tapped_x", (int) Math.round(pointX),
                            "tapped_y", (int) Math.round(pointY),
                            "tapped_how", "gesture_cancelled_but_effect",
                            "gesture_outcome", result.error,
                            "tap_attempts", sequence.size() + 1,
                            "tap_sequence", String.join(">", sequence));
                    return actionResult(service, before, null, true, fields, null);
                }
            }
            return fail("tap failed: " + (result == null ? "no attempt" : result.error)
                    + " (screen_state=" + service.screenState() + ")");
        }
        int[] size = service.displaySize();
        Map<String, Object> fields = Json.obj("tapped_x", result.x, "tapped_y", result.y,
                "tapped_how", result.how, "width", size[0], "height", size[1],
                "tap_attempts", sequence.size(),
                "tap_sequence", String.join(">", sequence));
        if (result.ancestorDepth >= 0) fields.put("ancestor_depth", result.ancestorDepth);
        if (snappedToRow) fields.put("snapped_to_row", true);
        fields.put("tap_diag", MuseDiveAccessibilityService.lastPointDiag());
        if (focus) {
            service.settle(null, 1200, true);
            return Json.obj("ok", true, "payload", fields);
        }
        // wait_s was already honoured before the retry check.
        return actionResult(service, before, null, false, fields, null);
    }

    private Map<String, Object> type(MuseDiveAccessibilityService service, Map<String, Object> p) {
        String text = Json.str(p, "text", "");
        if (text.isEmpty()) return fail("phone.type requires non-empty text");

        Map<String, Object> tapped = null;
        String label = Json.str(p, "label", "").trim();
        if (!label.isEmpty() || Json.has(p, "x") || Json.has(p, "y")) {
            if (label.isEmpty() && !(Json.has(p, "x") && Json.has(p, "y"))) {
                return fail("phone.type needs both x and y, or a label, to tap first");
            }
            Map<String, Object> target = Json.obj();
            for (String field : new String[]{"x", "y", "label", "index"}) {
                if (p.get(field) != null) target.put(field, p.get(field));
            }
            Map<String, Object> focus = tap(service, target, true);
            if (!Boolean.TRUE.equals(focus.get("ok"))) return focus;
            tapped = Json.asObj(focus.get("payload"));
            Waits.sleep(250);   // the keyboard and the focus arrive after the tap
        }

        boolean clear = Json.bool(p, "clear", false);
        boolean enter = Json.bool(p, "enter", false);
        String method = Json.str(p, "method", "auto").toLowerCase(Locale.ROOT);
        MuseDiveAccessibilityService.TypeResult result = service.typeText(text, clear);

        Map<String, Object> payload = Json.obj(
                "method", result.method,
                "committed", result.committed,
                "cleared", result.cleared,
                "length", PilotPlan.characterCount(text));
        if (result.pasteboardChanged) payload.put("pasteboard_changed", true);
        if (result.verify != null) payload.put("verify", result.verify);
        if (!method.equals("auto") && !method.equals(result.method)) {
            // hid / keyboard_ext / clipboard_hop / romaji are iPhone routes. Android inserts
            // the text itself, so the request is answered, not obeyed, and says so.
            payload.put("method_requested", method);
        }
        if (tapped != null) {
            payload.put("tapped_x", tapped.get("tapped_x"));
            payload.put("tapped_y", tapped.get("tapped_y"));
        }
        if (!result.ok) {
            payload.put("stage", result.stage);
            if (enter) payload.put("enter_sent", false);
            payload.put("texts", formatTexts(service.snapshot()));
            return Json.obj("ok", false, "error", result.error
                    + ". Check the field before retrying.", "payload", payload);
        }
        if (enter) {
            if (!result.committed && result.verify == null) {
                payload.put("enter_sent", false);
            } else if (!result.committed && !"password_field_unreadable".equals(result.verify)) {
                // Unconfirmed text and an Enter on top of it is how a message goes out twice.
                payload.put("enter_sent", false);
            } else {
                String failure = service.pressKey("enter");
                payload.put("enter_sent", failure == null);
                if (failure != null) {
                    payload.put("stage", "enter");
                    payload.put("texts", formatTexts(service.settle(null, 1200, true).screen));
                    return Json.obj("ok", false, "error", "text inserted but Enter failed: " + failure
                            + ". Do not type the text again.", "payload", payload);
                }
            }
        }
        MuseDiveAccessibilityService.Settled rested = service.settle(null, 1500, true);
        payload.put("texts", formatTexts(rested.screen));
        payload.put("settled", rested.settled);
        return Json.obj("ok", true, "payload", payload);
    }

    private Map<String, Object> key(MuseDiveAccessibilityService service, Map<String, Object> p) {
        String key = Json.str(p, "key", "");
        if (key.trim().isEmpty() || key.codePoints().anyMatch(cp -> cp < 0x21 || cp == 0x7F)) {
            return fail("phone.key requires a valid key name (e.g. enter, backspace, ctrl+v)");
        }
        ScreenLogic.Snapshot before = service.snapshot();
        String failure = service.pressKey(key);
        if (failure != null) return fail(failure);
        return actionResult(service, before, null, false, Json.obj("key", key), null);
    }

    private Map<String, Object> swipe(MuseDiveAccessibilityService service, Map<String, Object> p) {
        int[] size = service.displaySize();
        int speed = Math.max(1, Math.min(40, Json.integer(p, "speed", 12)));
        long duration = Math.max(100, Math.min(800, Math.round(3600.0 / speed)));
        double fromX, fromY, toX, toY;
        String direction = Json.str(p, "direction", "").toLowerCase(Locale.ROOT);
        if (!direction.isEmpty()) {
            switch (direction) {
                case "down":   // the list goes down, the finger goes up
                    fromX = toX = size[0] * 0.5; fromY = size[1] * 0.68; toY = size[1] * 0.32; break;
                case "up":
                    fromX = toX = size[0] * 0.5; fromY = size[1] * 0.32; toY = size[1] * 0.68; break;
                case "left":
                    fromY = toY = size[1] * 0.5; fromX = size[0] * 0.8; toX = size[0] * 0.2; break;
                case "right":
                    fromY = toY = size[1] * 0.5; fromX = size[0] * 0.2; toX = size[0] * 0.8; break;
                default:
                    return fail("unknown direction: " + direction + " (use down, up, left, right)");
            }
        } else if (Json.has(p, "from_x") && Json.has(p, "from_y") && Json.has(p, "to_x") && Json.has(p, "to_y")) {
            fromX = Json.num(p, "from_x", 0); fromY = Json.num(p, "from_y", 0);
            toX = Json.num(p, "to_x", 0); toY = Json.num(p, "to_y", 0);
        } else {
            return fail("phone.swipe requires direction or from_x/from_y/to_x/to_y");
        }
        ScreenLogic.Snapshot before = service.snapshot();
        // Live scroll status for a vertical swipe (finger up = content
        // down), cleared on every exit; horizontal swipes get none.
        boolean vertical = Math.abs(toY - fromY) > Math.abs(toX - fromX);
        if (vertical) TapIndicator.showScroll(toY < fromY);
        try {
            if (!service.swipe(fromX, fromY, toX, toY, duration)) {
                return fail(AppState.isArmed() ? "the system refused the swipe gesture" : Waits.STOPPED);
            }
            return actionResult(service, before, null, false, Json.obj(), null);
        } finally {
            if (vertical) TapIndicator.hideScroll();
        }
    }

    private Map<String, Object> home(MuseDiveAccessibilityService service) {
        ScreenLogic.Snapshot before = service.snapshot();
        Map<String, Object> report = runPlanWatchdog(
                new PilotPlan(Collections.singletonList(PilotPlan.Step.of(PilotPlan.Verb.HOME))),
                null, 20_000);
        return actionResult(service, before, null, "verified".equals(report.get("outcome")),
                Json.obj("outcome", report.get("outcome"), "reason", report.get("reason")),
                PlanExecutor.failureText(report));
    }

    private Map<String, Object> back(MuseDiveAccessibilityService service) {
        ScreenLogic.Snapshot before = service.snapshot();
        boolean keyboardWasUp = service.imeVisible();
        if (!service.back()) {
            return fail(AppState.isArmed() ? "the system refused the back action" : Waits.STOPPED);
        }
        Map<String, Object> result = actionResult(service, before, null, false, Json.obj(), null);
        Map<String, Object> payload = Json.asObj(result.get("payload"));
        if (keyboardWasUp && !service.imeVisible()) {
            payload.put("keyboard_closed", true);
            payload.put("screen_changed", true);
        }
        return result;
    }

    private Map<String, Object> open(MuseDiveAccessibilityService service, Map<String, Object> p) {
        String name = Json.str(p, "name", "").trim();
        if (name.isEmpty()) return fail("phone.open requires app name");
        long openStart = System.currentTimeMillis();
        ScreenLogic.Snapshot before = service.snapshot();
        MuseDiveAccessibilityService.OpenResult opened =
                service.openApp(Collections.singletonList(name));
        if (!opened.ok) {
            String error = "could not open " + name + ": " + opened.error;
            if (opened.notFound) {
                error += ". Use the name shown under the app's icon on this phone; the phone's own apps "
                        + "follow its language (설정 for Settings, 메모 for Notes).";
            }
            return fail(error);
        }
        // Wait for that package, not merely for quiet: a launcher is quiet too.
        long pollStart = System.currentTimeMillis();
        int polls = 0;
        long until = pollStart + PlanExecutor.LAUNCH_TIMEOUT_MS;
        while (System.currentTimeMillis() < until
                && !service.windowEventArrived(opened.packageName, pollStart - 250)
                && !service.isPackageInFront(opened.packageName)) {
            polls++;
            // Wake on the window event, as the plan OPEN does, instead
            // of an 8 ms sleep between IPC polls.
            long mark = service.lastEventAt();
            service.waitForEventSince(mark, 25);
            if (!AppState.isArmed()) break;
        }
        boolean arrived = service.isPackageInFront(opened.packageName);
        MuseDiveAccessibilityService.recordOpenDiag("pkg=" + opened.packageName
                + " fast=" + opened.fastPath
                + " resolveMs=" + opened.resolveMs
                + " scanCached=" + opened.scanCached
                + " pollMs=" + (System.currentTimeMillis() - pollStart)
                + " polls=" + polls
                + " totalMs=" + (System.currentTimeMillis() - openStart)
                + " " + service.frontDiag()
                + (arrived ? "" : " outcome=appNotOpened"));
        Map<String, Object> fields = Json.obj("opened", opened.label, "package", opened.packageName);
        // 150 ms settle cap / 40 ms quiet: arrival is already proven by
        // the package check, and a still-loading app screen should not
        // hold the answer hostage (OPEN 1 s budget; pollMs measured
        // 617-1,439 ms on the plan path, v0.3.7).
        return actionResult(service, before, null, arrived, fields,
                arrived ? null : "could not open " + name + ": appNotOpened (it did not come to the front)",
                150, 40);
    }

    private Map<String, Object> run(MuseDiveAccessibilityService service, Map<String, Object> p) {
        if (!(p.get("plan") instanceof String)) return fail("phone.run requires plan");
        String planText = (String) p.get("plan");
        // 120 s is the registered node timeout. The plan itself is capped
        // at 90 s and the watchdog below returns by limit+5 s even if a
        // blocking accessibility call never comes back, so the reply
        // always beats the node timeout with margin for the final settle.
        long limit = Math.max(5000, Math.min(PlanExecutor.DEFAULT_LIMIT_MS,
                Json.integer(p, "timeout_ms", 120_000) - 20_000L));
        Map<String, Object> report = runPlanWatchdog(null, planText, limit);
        if ("invalid_plan".equals(report.get("reason"))) {
            return Json.obj("ok", false, "error", report.get("error"), "payload", report);
        }
        Map<String, Object> fields = Json.obj(
                "outcome", report.get("outcome"),
                "reason", report.get("reason"),
                "failed_step", report.get("failed_step"),
                "steps", report.get("steps"),
                "total", report.get("total"),
                "elapsed_ms", report.get("elapsed_ms"),
                "last_plan", PlanExecutor.diagnostics());
        // Short final settle: the plan already waited for its effects.
        // This settle is reporting (texts/settled), not verification —
        // the plan's own SEE already verified — but it is on the
        // caller's clock, so a verified plan answers after 250 ms cap /
        // 20 ms quiet instead of 600/40. Unverified keeps the longer
        // read so the reported screen is the rested one.
        boolean verified = "verified".equals(report.get("outcome"));
        return actionResult(service, null, null, verified,
                fields, PlanExecutor.failureText(report),
                verified ? 250 : 600, verified ? 20 : MuseDiveAccessibilityService.QUIET_MS);
    }

    /**
     * device.wait_for: hold this one call open until a condition appears
     * (text / package / biometric unlock), so an agent that tapped into a
     * fingerprint prompt can wait in the same turn instead of ending it
     * and finding the app re-locked next turn. Implemented as a one-step
     * WAIT_UNTIL plan so the polling, accuracy rules and diagnostics are
     * exactly the plan path's. timeout_s 1..60 (default 60); the command
     * cap is 75 s inside the registered 90 s node timeout.
     */
    private Map<String, Object> waitFor(MuseDiveAccessibilityService service, Map<String, Object> p) {
        String text = Json.str(p, "text", "").trim();
        String pkg = Json.str(p, "package", "").trim();
        boolean unlocked = Json.bool(p, "unlocked", false);
        int chosen = (text.isEmpty() ? 0 : 1) + (pkg.isEmpty() ? 0 : 1) + (unlocked ? 1 : 0);
        if (chosen != 1) {
            return fail("device.wait_for requires exactly one of text, package, unlocked=true");
        }
        double timeoutS = Json.has(p, "timeout_s") ? Json.num(p, "timeout_s", 60) : 60;
        if (!(timeoutS >= 1 && timeoutS <= 60)) {
            return fail("device.wait_for timeout_s must be 1..60");
        }
        PilotPlan.Step step;
        String condition;
        if (!text.isEmpty()) {
            if (text.length() > PilotPlan.MAX_LABEL_LENGTH) {
                return fail("device.wait_for text is too long (max "
                        + PilotPlan.MAX_LABEL_LENGTH + " characters)");
            }
            step = PilotPlan.Step.waitUntil(PilotPlan.WaitCondition.TEXT,
                    Collections.singletonList(text), timeoutS);
            condition = "text";
        } else if (!pkg.isEmpty()) {
            if (!PilotPlan.isPackageName(pkg)) {
                return fail("device.wait_for package must be a dotted package name");
            }
            step = PilotPlan.Step.waitUntil(PilotPlan.WaitCondition.PACKAGE,
                    Collections.singletonList(pkg), timeoutS);
            condition = "package";
        } else {
            step = PilotPlan.Step.waitUntil(PilotPlan.WaitCondition.UNLOCKED, null, timeoutS);
            condition = "unlocked";
        }
        long start = System.currentTimeMillis();
        Map<String, Object> report = runPlanWatchdog(
                new PilotPlan(Collections.singletonList(step)), null,
                Math.round(timeoutS * 1000) + 5000);
        boolean satisfied = "verified".equals(report.get("outcome"))
                || "nothingChecked".equals(report.get("reason"));
        // waitTimeout is the honest miss; matched only says the condition
        // appeared, not that any earlier action succeeded.
        Map<String, Object> fields = Json.obj(
                "condition", condition,
                "matched", satisfied,
                "reason", report.get("reason"),
                "elapsed_ms", System.currentTimeMillis() - start,
                "last_wait", PlanExecutor.lastWaitDiag());
        return actionResult(service, null, null, satisfied, fields,
                satisfied ? null
                        : "device.wait_for timed out waiting for " + condition
                                + "; the screen may have changed anyway. Look with phone.screen.");
    }

    /**
     * Runs a plan on a worker thread with a hard wall-clock cap. The
     * executor's own deadlines only fire between blocking accessibility
     * calls; if one of those never returns (tree IPC, gesture callback,
     * label scan), the old code held the command lock until the node's
     * 120 s timeout and the gadget then read as offline (v0.3.8). Here
     * the caller always gets an answer by limit+5 s: on timeout the plan
     * is cancel-requested and interrupted, given a short grace to stop
     * cleanly, and otherwise reported from its live progress. A worker
     * that still has not stopped blocks new commands (isStopping) rather
     * than acting concurrently with them; device.health keeps answering.
     */
    private Map<String, Object> runPlanWatchdog(PilotPlan plan, String planText, long limitMs) {
        PlanExecutor executor = new PlanExecutor(context);
        java.util.concurrent.atomic.AtomicReference<Map<String, Object>> result =
                new java.util.concurrent.atomic.AtomicReference<>();
        Thread worker = new Thread(() -> {
            try {
                result.set(planText != null
                        ? executor.run(planText, limitMs)
                        : executor.run(plan, limitMs));
            } catch (Throwable e) {
                result.set(Json.obj("outcome", "not_verified", "reason", "inputFailed",
                        "failed_step", null, "steps", new ArrayList<>(),
                        "total", plan == null ? 0 : plan.steps.size(),
                        "elapsed_ms", 0));
            }
        }, "musedive-plan");
        worker.setDaemon(true);
        long start = System.currentTimeMillis();
        worker.start();
        try {
            worker.join(limitMs + 3000);
            if (worker.isAlive()) {
                PlanExecutor.requestCancelActive();
                worker.interrupt();
                worker.join(2000);
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            PlanExecutor.requestCancelActive();
            worker.interrupt();
        }
        Map<String, Object> report = result.get();
        if (report != null) return report;
        Map<String, Object> diag = PlanExecutor.diagnostics();
        Object step = diag.get("step_index");
        return Json.obj("outcome", "not_verified", "reason", "planTimeout",
                "failed_step", step instanceof Number && ((Number) step).intValue() >= 0
                        ? ((Number) step).intValue() : null,
                "steps", new ArrayList<>(),
                "total", diag.get("total"),
                "elapsed_ms", System.currentTimeMillis() - start,
                "plan", diag);
    }

    private static Map<String, Object> fail(String message) {
        return Json.obj("ok", false, "error", message);
    }
}
