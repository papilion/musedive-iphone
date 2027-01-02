package io.github.papilion.musedive.phone;

import android.content.Context;
import android.os.Build;
import android.util.Base64;

import io.github.papilion.musedive.core.AppPolicy;
import io.github.papilion.musedive.core.AppPolicyStore;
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
 * refuses earlier, and this refuses again so no other caller can skip it. The user's
 * app operation policy ({@link AppPolicy}) is checked here too, on the foreground
 * package before a command reads or touches the screen, on the target package for
 * phone.open (in the accessibility service, where the name is resolved), and per
 * step inside a plan. A screen that turns out to be a blocked app's is never handed
 * back, even when the action that landed there was allowed. Commands are
 * serialised here too. Blocking: call off the UI thread.
 */
public final class PhoneController implements CommandHandler {

    /** Where phone.screen uploads its JPEG. The device guide must name the same path. */
    public static final String SCREEN_IMAGE_PATH = "gadget-data/android-screen.jpg";
    private static final int MAX_IMAGE_DIMENSION = 768;

    private final Context context;
    private final Supplier<MuseBridge> bridge;
    private final Object lock = new Object();

    public PhoneController(Context context, Supplier<MuseBridge> bridge) {
        this.context = context == null ? null : context.getApplicationContext();
        this.bridge = bridge;
    }

    @Override
    public Map<String, Object> handle(String command, Map<String, Object> params) {
        Map<String, Object> p = params == null ? Json.obj() : params;
        if ("device.health".equals(command)) return health();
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
            // App operation policy, on what is in front right now. phone.home is the
            // escape, phone.open is judged by the app it would open, and phone.run is
            // judged step by step - a plan that starts with HOME must work from inside
            // a blocked app, and one that taps there must not.
            switch (command == null ? "" : command) {
                case "camera.capture": case "phone.screen": case "phone.tap":
                case "phone.type": case "phone.key": case "phone.swipe": case "phone.back":
                    String refused = AppPolicyStore.refusalCode(
                            context, command, service.foregroundPackage());
                    if (refused != null) return fail(AppPolicy.refusalMessage(refused));
                    break;
                default: break;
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
                    default: return fail("unknown command: " + command);
                }
            } catch (RuntimeException e) {
                // The class only: a message from deep in the tree could carry screen text.
                return fail(command + " failed (" + e.getClass().getSimpleName()
                        + "). The screen may have changed anyway: look with phone.screen before retrying.");
            }
        }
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
                "model", Build.MODEL);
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
        // The app in front can change while the shot is taken; a blocked app's
        // picture is discarded, not returned.
        String refused = AppPolicyStore.refusalCode(
                context, "camera.capture", service.foregroundPackage());
        if (refused != null) return fail(AppPolicy.refusalMessage(refused));
        Map<String, Object> payload = Json.obj(
                "format", "jpeg-base64",
                "data_base64", Base64.encodeToString(shot.jpeg, Base64.NO_WRAP));
        imageFields(payload, shot);
        return Json.obj("ok", true, "payload", payload);
    }

    private Map<String, Object> captureScreen(MuseDiveAccessibilityService service, Map<String, Object> p) {
        boolean includeImage = Json.bool(p, "include_image", true);
        boolean upload = Json.bool(p, "upload", true);
        MuseDiveAccessibilityService.Settled rested = service.settle(null, 1500, true);
        ScreenLogic.Snapshot screen = rested.screen;
        if (screen == null) return fail("there is no window to read right now; try again");
        String refused = AppPolicyStore.refusalCode(context, "phone.screen", screen.packageName);
        if (refused != null) return fail(AppPolicy.refusalMessage(refused));
        Map<String, Object> payload = Json.obj(
                "width", screen.width,
                "height", screen.height,
                "coordinate_unit", "display_pixels",
                "foreground_package", screen.packageName,
                "keyboard_visible", service.imeVisible(),
                "settled", rested.settled,
                "texts", formatTexts(screen));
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
     * The rows are {@link ScreenLogic#compactItems}: duplicates (a row and its text, a
     * WebView container and its child), off-screen and zero-size items never reach the
     * model, which pays for this list on every step. Same fields as before, fewer rows.
     */
    static List<Object> formatTexts(ScreenLogic.Snapshot screen) {
        List<Object> out = new ArrayList<>();
        if (screen == null) return out;
        for (ScreenLogic.Item item : ScreenLogic.compactItems(screen)) {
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

    /** The policy code for a screen that must not be handed back, or null. */
    private String blockedScreen(ScreenLogic.Snapshot screen) {
        return screen == null ? null
                : AppPolicyStore.refusalCode(context, "phone.screen", screen.packageName);
    }

    /** Texts for a result, empty when the screen is a blocked app's. */
    private List<Object> visibleTexts(ScreenLogic.Snapshot screen) {
        return blockedScreen(screen) == null ? formatTexts(screen) : new ArrayList<>();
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
        boolean settled;
        ScreenLogic.Snapshot screen;
        if (fixedWaitS != null) {
            Waits.sleep(Math.round(Math.max(0.1, Math.min(5.0, fixedWaitS)) * 1000));
            MuseDiveAccessibilityService.Settled rested = service.settle(null, 400, true);
            screen = rested.screen;
            settled = rested.settled;
        } else {
            MuseDiveAccessibilityService.Settled rested = service.settle(before,
                    MuseDiveAccessibilityService.SETTLE_CAP_MS, alreadyWaited);
            screen = rested.screen;
            settled = rested.settled;
        }
        Map<String, Object> payload = fields == null ? Json.obj() : fields;
        // An allowed action can still land in a blocked app (a tap on its icon, a
        // redirect). The action may have happened; its screen does not come back.
        String refused = blockedScreen(screen);
        payload.put("texts", refused == null ? formatTexts(screen) : new ArrayList<>());
        if (refused != null) {
            payload.put(AppPolicy.BLOCKED_CODE, screen.packageName);
            if (error == null) {
                error = AppPolicy.refusalMessage(refused)
                        + " The action itself may already have happened.";
            }
        }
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

    private Map<String, Object> tap(MuseDiveAccessibilityService service, Map<String, Object> p, boolean focus) {
        String label = Json.str(p, "label", "").trim();
        boolean doubleTap = Json.bool(p, "double", false);
        long longPressMs = Json.has(p, "long_press_ms") ? Json.integer(p, "long_press_ms", 0) : 0;
        ScreenLogic.Snapshot before = focus ? null : service.snapshot();
        MuseDiveAccessibilityService.TapResult result;
        if (!label.isEmpty()) {
            int index = Math.max(0, Json.integer(p, "index", 0));
            List<MuseDiveAccessibilityService.Entry> found = service.findLabel(label);
            if (index >= found.size()) {
                return fail(found.isEmpty()
                        ? "label not found on screen: " + label
                        : "label " + label + " matches " + found.size() + " places; there is no index " + index);
            }
            result = service.tapEntry(found.get(index), doubleTap, longPressMs);
        } else if (Json.has(p, "x") && Json.has(p, "y")) {
            result = service.tapPoint(Json.num(p, "x", 0), Json.num(p, "y", 0), doubleTap, longPressMs);
        } else {
            return fail("phone.tap requires x and y, or label");
        }
        if (!result.ok) return fail("tap failed: " + result.error);
        int[] size = service.displaySize();
        Map<String, Object> fields = Json.obj("tapped_x", result.x, "tapped_y", result.y,
                "tapped_how", result.how, "width", size[0], "height", size[1]);
        if (focus) {
            service.settle(null, 1200, true);
            return Json.obj("ok", true, "payload", fields);
        }
        Double waitS = Json.has(p, "wait_s") ? Json.num(p, "wait_s", 0) : null;
        return actionResult(service, before, waitS, false, fields, null);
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
            Waits.sleep(100);   // the tap already settled; the keyboard may still be rising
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
            payload.put("texts", visibleTexts(service.snapshot()));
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
                    payload.put("texts", visibleTexts(service.settle(null, 1200, true).screen));
                    return Json.obj("ok", false, "error", "text inserted but Enter failed: " + failure
                            + ". Do not type the text again.", "payload", payload);
                }
            }
        }
        MuseDiveAccessibilityService.Settled rested = service.settle(null, 1500, true);
        payload.put("texts", visibleTexts(rested.screen));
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
        if (!service.swipe(fromX, fromY, toX, toY, duration)) {
            return fail(AppState.isArmed() ? "the system refused the swipe gesture" : Waits.STOPPED);
        }
        return actionResult(service, before, null, false, Json.obj(), null);
    }

    private Map<String, Object> home(MuseDiveAccessibilityService service) {
        ScreenLogic.Snapshot before = readableSnapshot(service);
        Map<String, Object> report = new PlanExecutor(context)
                .run(new PilotPlan(Collections.singletonList(PilotPlan.Step.of(PilotPlan.Verb.HOME))), 20_000);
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
        ScreenLogic.Snapshot before = readableSnapshot(service);
        MuseDiveAccessibilityService.OpenResult opened =
                service.openApp(Collections.singletonList(name));
        if (!opened.ok) {
            // A policy refusal keeps its code at the front, where an agent reads it.
            if (opened.error != null && opened.error.startsWith(AppPolicy.BLOCKED_CODE + ":")) {
                return fail(opened.error);
            }
            String error = "could not open " + name + ": " + opened.error;
            if (opened.notFound) {
                error += ". Use the name shown under the app's icon on this phone; the phone's own apps "
                        + "follow its language (설정 for Settings, 메모 for Notes).";
            }
            return fail(error);
        }
        // Wait for that package, not merely for quiet: a launcher is quiet too.
        long until = System.currentTimeMillis() + PlanExecutor.LAUNCH_TIMEOUT_MS;
        while (System.currentTimeMillis() < until
                && !opened.packageName.equals(service.foregroundPackage())) {
            if (!Waits.sleep(100)) break;
        }
        boolean arrived = opened.packageName.equals(service.foregroundPackage());
        Map<String, Object> fields = Json.obj("opened", opened.label, "package", opened.packageName);
        return actionResult(service, before, null, arrived, fields,
                arrived ? null : "could not open " + name + ": appNotOpened (it did not come to the front)");
    }

    private Map<String, Object> run(MuseDiveAccessibilityService service, Map<String, Object> p) {
        if (!(p.get("plan") instanceof String)) return fail("phone.run requires plan");
        String planText = (String) p.get("plan");
        // 120 s is the registered timeout; 10 s of it stay for the final settle, the read
        // and the result's way back.
        long limit = Math.max(5000, Math.min(PlanExecutor.DEFAULT_LIMIT_MS,
                Json.integer(p, "timeout_ms", 120_000) - 10_000L));
        Map<String, Object> report = new PlanExecutor(context).run(planText, limit);
        if ("invalid_plan".equals(report.get("reason"))) {
            return Json.obj("ok", false, "error", report.get("error"), "payload", report);
        }
        Map<String, Object> fields = Json.obj(
                "outcome", report.get("outcome"),
                "reason", report.get("reason"),
                "failed_step", report.get("failed_step"),
                "steps", report.get("steps"),
                "total", report.get("total"));
        return actionResult(service, null, null, "verified".equals(report.get("outcome")),
                fields, PlanExecutor.failureText(report));
    }

    /** A before-snapshot only when the screen in front may be read at all. */
    private ScreenLogic.Snapshot readableSnapshot(MuseDiveAccessibilityService service) {
        return AppPolicyStore.refusalCode(context, "phone.screen", service.foregroundPackage())
                == null ? service.snapshot() : null;
    }

    private static Map<String, Object> fail(String message) {
        return Json.obj("ok", false, "error", message);
    }
}
