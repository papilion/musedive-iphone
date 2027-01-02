package io.github.papilion.musedive.protocol;

import io.github.papilion.musedive.core.Json;
import java.util.LinkedHashMap;
import java.util.Map;

/** Registered gadget commands + guide. Names, parameters and timeout_ms are upstream's
 *  (MuseBridge.registeredCommands); wording is adapted: Android accessibility texts
 *  instead of OCR, physical display pixels instead of logical points, no ESP32 HID. */
public final class Commands {
    public static final String DISPLAY_NAME = "MuseDive Android", MODEL_ID = "musedive-android";
    /** Upstream registers platform "linux" for an iPhone; the server-side gadget family is
     *  the Linux SDK's, so we send the same value rather than inventing "android". */
    public static final String PLATFORM = "linux";
    private Commands() {}

    private static Map<String, Object> p(String type, String desc) { return Json.obj("type", type, "description", desc); }
    private static Map<String, Object> cmd(String desc, Map<String, Object> req,
                                           Map<String, Object> opt, int timeoutMs) {
        return Json.obj("description", desc, "required", req, "optional", opt, "timeout_ms", timeoutMs);
    }
    private static Map<String, Object> none() { return new LinkedHashMap<>(); }

    public static Map<String, Object> registered() {
        String result = " Waits for the screen to settle. Returns accessibility texts, settled and, when known, screen_changed.";
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("camera.capture", cmd("Get a JPEG of the screen for icons or images, without texts.", none(),
                Json.obj("quality", p("number", "JPEG quality 0.3-0.85 (default 0.65).")), 30000));
        m.put("phone.screen", cmd("Read display dimensions (physical pixels) and accessibility texts: x, y is each text's centre to tap, w, h its size. Use include_image=false, upload=false for text. Only request a JPEG for icons or images. If the JPEG is downscaled, the payload gives the scale; coordinates always stay in display pixels.", none(),
                Json.obj("include_image", p("boolean", "Include jpeg base64 (data_base64) in payload (default true)."),
                        "upload", p("boolean", "Also upload JPEG to gadget-data/android-screen.jpg (default true).")), 30000));
        m.put("phone.tap", cmd("Tap a display-pixel point (x, y) or an exact or partial visible-text label. A single tap clicks the nearest clickable ancestor first, then a gesture; if the settled screen shows no effect it retries alternating click/gesture (up to 3 attempts, reported as tap_attempts/tap_sequence)." + result, none(),
                Json.obj("x", p("number", "Horizontal coordinate in physical display pixels (0..width)."),
                        "y", p("number", "Vertical coordinate in physical display pixels (0..height)."),
                        "label", p("string", "Visible text label to locate and tap instead of x,y."),
                        "index", p("integer", "0-based match index when multiple labels match (default 0)."),
                        "double", p("boolean", "Double-tap instead of single tap (default false)."),
                        "long_press_ms", p("integer", "Long-press duration in ms (100..2000)."),
                        "wait_s", p("number", "Fixed delay in seconds (0.1-5); omit to wait until the screen settles (recommended).")), 45000));
        m.put("phone.type", cmd("Type in the focused field, or supply x,y or label with optional index to tap first. Uses Android accessibility text setting (clipboard paste fallback), so any language, emoji and newlines work directly. Use enter=true to tap, type and press Enter in one call. committed=true means the field was read back containing the text; false or missing is unconfirmed, not permission to retry blindly - check the field first.",
                Json.obj("text", p("string", "Exact UTF-8 text to enter (Korean, Japanese, English, spaces, emoji, newlines).")),
                Json.obj("x", p("number", "Field x in display pixels, paired with y."),
                        "y", p("number", "Field y in display pixels, paired with x."),
                        "label", p("string", "Tap this visible-text label before typing."),
                        "index", p("number", "Zero-based label match (default 0)."),
                        "enter", p("boolean", "Press Enter after entering text (default false)."),
                        "clear", p("boolean", "Replace existing text instead of appending (default false)."),
                        "refocus", p("boolean", "Kept for upstream compatibility; ignored on Android."),
                        "method", p("string", "auto (default). Other upstream values are accepted and treated as auto on Android.")), 60000));
        m.put("phone.key", cmd("Press a key (enter, backspace, delete, tab, space, arrows, home, back, recents, notifications, ...)." + result,
                Json.obj("key", p("string", "Key name.")), none(), 15000));
        m.put("phone.swipe", cmd("Swipe by direction or from (from_x, from_y) to (to_x, to_y)." + result, none(),
                Json.obj("direction", p("string", "Scroll/swipe direction: down, up, left, right."),
                        "from_x", p("number", "Start x in display pixels."),
                        "from_y", p("number", "Start y in display pixels."),
                        "to_x", p("number", "End x in display pixels."),
                        "to_y", p("number", "End y in display pixels."),
                        "speed", p("integer", "Gesture speed 1..40 (default 12).")), 30000));
        m.put("phone.open", cmd("Open an installed app by its displayed name." + result,
                Json.obj("name", p("string", "App name as shown on this Android phone, in the phone's language.")), none(), 45000));
        m.put("phone.home", cmd("Return to the Home Screen." + result, none(), none(), 30000));
        m.put("phone.back", cmd("Press the Android Back action." + result, none(), none(), 20000));
        m.put("phone.run", cmd("Start with ADVPILOT 1, then up to 16 steps, then END. Separate by newlines or semicolons. HOME, OPEN name, TAP exact text label only (clickable-ancestor click first, alternating gesture retry if no effect), SEE label, BACK, SCROLL UP or DOWN, WAIT 0.2-5, WAIT_UNTIL [1-60] TEXT label | PACKAGE com.example.app | UNLOCKED (holds the run open, e.g. while the user does fingerprint unlock, then later steps continue), TYPE text (printable Unicode, up to 200 characters), ENTER. Use | for alternate names or labels. Verify the last action with SEE. Returns final texts and settled.",
                Json.obj("plan", p("string", "ADVPILOT 1 plan text.")), none(), 120000));
        m.put("device.wait_for", cmd("Hold this call open until a condition appears, then return the settled texts. Exactly one of: text (exact visible label), package (dotted package name in front), unlocked=true (a biometric prompt is seen, then dismissed with an app in front). Use after tapping into a fingerprint/face lock so the same turn continues after the user authenticates instead of ending and finding the app re-locked. timeout_s 1-60, default 60. matched=false means it timed out; look with phone.screen.",
                none(),
                Json.obj("text", p("string", "Exact visible-text label to wait for (prefer one that exists only after unlock)."),
                        "package", p("string", "Dotted package name to wait to come to the front."),
                        "unlocked", p("boolean", "Wait for a biometric prompt to appear and be dismissed."),
                        "timeout_s", p("number", "Timeout in seconds, 1-60 (default 60).")), 90000));
        m.put("device.health", cmd("Report Android MuseDive status: armed, accessibility service, Muse connection, display dimensions, app version, last tap-indicator attempt (tap_indicator: window type, addView result, attach/draw) and last OPEN timing (last_open).", none(), none(), 15000));
        m.put("device.guide", cmd("Return the Markdown guide explaining how to see and operate any app on this Android phone.", none(), none(), 15000));
        return m;
    }

    public static Double timeoutSeconds(String command) {
        Object c = registered().get(command);
        if (!(c instanceof Map)) return null;
        Object t = Json.asObj(c).get("timeout_ms");
        return t instanceof Number ? ((Number) t).doubleValue() / 1000.0 : null;
    }

    /** Seconds a command may wait for its turn (upstream PhoneCommand.queueLimit, 1..20 s). */
    public static double queueLimit(Double timeout, String command) {
        if (timeout == null) return 20;
        Map<String, Double> longest = new LinkedHashMap<>();
        longest.put("phone.tap", 10.0); longest.put("phone.key", 4.0); longest.put("phone.swipe", 6.0);
        longest.put("phone.back", 6.0); longest.put("phone.screen", 12.0); longest.put("camera.capture", 4.0);
        longest.put("phone.type", 45.0); longest.put("phone.home", 23.0); longest.put("phone.open", 38.0);
        longest.put("phone.run", 60.0); longest.put("device.wait_for", 65.0);
        return Math.max(1, Math.min(20, timeout - longest.getOrDefault(command, 10.0) - 2));
    }

    public static final String GUIDE =
        "# MuseDive Android Controller\n\n"
        + "This gadget is the MuseDive app running directly on the user's Android phone. It reads the live screen through Android's accessibility service (real view texts and bounds, not OCR), takes screenshots on request, and operates any app with accessibility gestures and global actions. No extra hardware is involved.\n\n"
        + "## How to operate any app (Observe -> Act -> Verify)\n\n"
        + "1. **Observe:** `phone.tap`, `phone.key`, `phone.swipe`, `phone.back`, `phone.open` and `phone.home` return `texts` after waiting for the screen to settle, plus `settled` and, when known, `screen_changed`. A quiet screen alone does not prove success. For a fresh text read use `phone.screen` with `include_image=false, upload=false`.\n"
        + "2. **Open an app:** Call `phone.open` with the app name as shown on the phone and inspect its returned texts.\n"
        + "3. **Tap anything:**\n"
        + "   - Tap a `label`, or a text's `x, y` (its centre) from the latest texts. Omit `wait_s` to wait until the screen settles (recommended).\n"
        + "   - For icons without text, look at the screenshot from `phone.screen` / `camera.capture` and call `phone.tap` with display-pixel coordinates. If the image was downscaled, divide by the payload's scale first.\n"
        + "4. **Type any language or emoji:** Use `phone.type` with x,y or label to tap first, and enter=true to press Enter in the same call. Text is set through accessibility, not keystrokes. If `committed` is not true, inspect the field before retrying; never type the same text twice blindly.\n"
        + "5. **Verify the result:** The last action's texts usually suffice. Request an image only when you need to see icons or images.\n\n"
        + "## Notes\n"
        + "- Coordinates are physical display pixels with origin `(0, 0)` at top-left; `phone.screen` and `device.health` give width and height.\n"
        + "- Commands run only while the user has armed MuseDive on the phone; `device.health` and this guide always answer. If a command is refused as not armed, stop and tell the user - do not retry in a loop.\n"
        + "- Some apps hide their contents from accessibility (banking, DRM, games, WebViews without text). Then texts may be empty and a screenshot may be blank; say so instead of guessing.\n"
        + "- Never assume a previous screen layout is still open; apps reopen wherever they were left.\n"
        + "- **Biometric lock screens:** if a tap brings up a fingerprint/face prompt, do not end the turn. In a plan use `WAIT_UNTIL 60 TEXT <label that exists only after unlock>` (or `WAIT_UNTIL 60 UNLOCKED`) before the next TAP/SEE, or call `device.wait_for` with text/unlocked. The call stays open while the user authenticates and the following steps continue on the unlocked screen.\n";
}
