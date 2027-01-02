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
        String result = " Waits for the screen to settle (a loading overlay such as 잠시만 기다려주세요 is waited out, within a bound). Returns compact accessibility texts (duplicates, off-screen and zero-size items removed; same fields), settled and, when known, screen_changed. Trust the returned texts instead of reading the screen again.";
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("camera.capture", cmd("Get a JPEG of the screen for icons or images, without texts.", none(),
                Json.obj("quality", p("number", "JPEG quality 0.3-0.85 (default 0.65).")), 30000));
        m.put("phone.screen", cmd("Read display dimensions (physical pixels) and compact accessibility texts (duplicates, off-screen and zero-size items removed): x, y is each text's centre to tap, w, h its size. Use include_image=false, upload=false for text. Only request a JPEG for icons or images. If the JPEG is downscaled, the payload gives the scale; coordinates always stay in display pixels.", none(),
                Json.obj("include_image", p("boolean", "Include jpeg base64 (data_base64) in payload (default true)."),
                        "upload", p("boolean", "Also upload JPEG to gadget-data/android-screen.jpg (default true).")), 30000));
        m.put("phone.tap", cmd("Tap a display-pixel point (x, y) or an exact or partial visible-text label." + result, none(),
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
        m.put("phone.run", cmd("Start with ADVPILOT 1, then up to 16 steps, then END. Separate by newlines or semicolons. HOME, OPEN name, TAP exact text label only, SEE label, BACK, SCROLL UP or DOWN, SCROLL UNTIL label (Android extension: scrolls on the phone, up to 10 screenfuls, until the label - or a line containing it - is visible; SCROLL UP UNTIL goes the other way; prefer this over repeated phone.swipe + phone.screen), WAIT 0.2-5, TYPE text (printable Unicode, up to 200 characters), ENTER. Use | for alternate names or labels. Verify the last action with SEE (a found SCROLL UNTIL also counts). Prefer one plan over many single commands whenever the steps are known in advance: each command costs a model round trip, a plan runs them all on the phone. Returns final texts and settled.",
                Json.obj("plan", p("string", "ADVPILOT 1 plan text.")), none(), 120000));
        m.put("device.health", cmd("Report Android MuseDive status: armed, accessibility service, Muse connection, and display dimensions.", none(), none(), 15000));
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
        longest.put("phone.run", 60.0);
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
        + "## Fast use (read this first)\n"
        + "- **One `phone.run` plan beats many commands.** Every single command costs a full model round trip plus a settle; a plan runs its steps on the phone and returns once. When the next steps are known (open an app, tap a label, scroll to a row, check a result), send them as one ADVPILOT 1 plan.\n"
        + "- **Do not scroll-and-look.** `SCROLL UNTIL <label>` inside a plan scrolls on the phone (up to 10 screenfuls, stopping at the page end) until the label, or a line containing it, is visible; `SCROLL UP UNTIL <label>` goes the other way. A plan TAP also searches below and above the fold by itself, so TAP the exact label directly instead of scrolling to it first.\n"
        + "- **Trust returned texts.** Actions already wait for the screen to settle - a loading overlay (잠시만 기다려주세요, Please wait, ...) is waited out within a bound - and return the new texts. Do not call `phone.screen` again just to confirm; read again only when `settled` is false or the texts do not answer the question.\n"
        + "- **Text first, image rarely.** Use `phone.screen` with `include_image=false, upload=false`. Request a JPEG only for icons, images, or a screen with no accessibility text. Texts are compact (duplicates and off-screen items removed) but never truncated by count.\n"
        + "- **Tap by label or by the returned centre.** A label tap and an x,y tap from the latest texts are equally fast; coordinates are the way for icons and for a row whose label repeats (or use label plus index). Omit `wait_s`: a fixed delay is slower than settling and guesses wrong both ways.\n"
        + "- **Batch typing.** `phone.type` with a label or x,y plus `enter=true` is tap + type + Enter in one call.\n"
        + "- If a plan stops (`labelNotFound`, `notSeen`, `noEffect`), its returned texts show where it stopped; adjust the label or the step instead of re-running the same plan or falling back to one swipe at a time.\n\n"
        + "## Notes\n"
        + "- Coordinates are physical display pixels with origin `(0, 0)` at top-left; `phone.screen` and `device.health` give width and height.\n"
        + "- Commands run only while the user has armed MuseDive on the phone; `device.health` and this guide always answer. If a command is refused as not armed, stop and tell the user - do not retry in a loop.\n"
        + "- Some apps hide their contents from accessibility (banking, DRM, games, WebViews without text). Then texts may be empty and a screenshot may be blank; say so instead of guessing.\n"
        + "- Never assume a previous screen layout is still open; apps reopen wherever they were left.\n"
        + "- `app_policy_blocked:<package>` means the user has blocked that app in MuseDive's app operation policy on the phone (the KakaoTalk and finance/auth allowances are both off by default, so both are blocked): screen reading as well as taps and typing. It is a user setting, not an error - do not retry, do not work around it through another command or app, and do not try to change the setting; tell the user. `phone.home`, `device.health` and this guide still work.\n";
}
