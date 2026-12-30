using System.Text.Json.Nodes;

namespace MuseDive.Core;

/// <summary>
/// Registered gadget commands + guide. Same 12 command names, parameter names
/// and timeout_ms as the Android gadget (upstream's), wording adapted to a
/// Windows desktop: UI Automation texts instead of accessibility texts,
/// physical screen pixels, window list included. Keeping the names identical
/// means an agent that knows the phone gadget already knows this one.
/// </summary>
public static class Commands
{
    public const string DisplayName = "MuseDive Windows";
    public const string ModelId = "musedive-windows";
    /// <summary>Same server-side gadget family value the Android gadget sends.</summary>
    public const string Platform = "linux";
    public const string Version = "0.1.17";

    public const string PlanRule =
        "RULE - before anything else: if the job needs 2 or more steps and you know them, "
        + "or can name the labels they need, send ONE phone.run plan. Never one command per "
        + "step, and never read the screen between steps you already know. Split into single "
        + "commands ONLY when the next step truly depends on what the screen turns out to "
        + "show (an unknown menu, a choice the user must make, a value you must read first). "
        + "Every extra command is a full model round trip of several seconds; a plan runs "
        + "all its steps on the PC and returns once, with the final screen brief and "
        + "per-step ms. When in doubt, plan: if a label is missing the plan stops safely "
        + "and returns the screen it stopped on.";
    public const string SingleStep =
        "Single step only - 2+ known steps must go in ONE phone.run plan, never separate calls. ";
    public const string ExampleHomeOpen =
        "ADVPILOT 1; HOME; OPEN 메모장 | Notepad; SEE 파일 | File; END";
    public const string ExampleOpenScrollTap =
        "ADVPILOT 1; OPEN 설정 | Settings; SCROLL UNTIL 개인 설정 | Personalization; "
        + "TAP 개인 설정 | Personalization; SEE 배경 | Background | 테마 | Themes; END";

    private static JsonObject P(string type, string desc) =>
        new() { ["type"] = type, ["description"] = desc };

    private static JsonObject Cmd(string desc, JsonObject req, JsonObject opt, int timeoutMs) =>
        new()
        {
            ["description"] = desc,
            ["required"] = req,
            ["optional"] = opt,
            ["timeout_ms"] = timeoutMs,
        };

    private static JsonObject DetailParam() => P("string",
        "brief (default): interactive/stateful items, loading words and short text "
        + "(headings, prices, dates) only - long non-interactive prose and scroll "
        + "containers are left out (texts_omitted counts them). full: the whole compact "
        + "screen; use it when the job is to read content, or brief left out what you need.");

    public static JsonObject Registered()
    {
        const string result =
            " Waits for the screen to settle (event-driven quiet wait, bounded). Returns "
            + "brief UI Automation texts by default (detail=full for everything), the "
            + "foreground window, the top-level window list, texts_omitted, settled, "
            + "screen_changed when known, and elapsed_ms with per-phase timings. "
            + "Trust the returned texts instead of reading the screen again.";
        var m = new JsonObject();
        m["camera.capture"] = Cmd(
            "Get a JPEG of the screen for icons or images, without texts.",
            new JsonObject(),
            new JsonObject
            {
                ["quality"] = P("number", "JPEG quality 0.3-0.85 (default 0.65)."),
            }, 30000);
        m["phone.screen"] = Cmd(
            "Do not read between steps you already know - those go in ONE phone.run plan. "
            + "Read display dimensions (physical pixels), the foreground window, the "
            + "top-level window list, and brief UI Automation texts by default "
            + "(detail=full for the whole compact screen): x, y is each text's centre to "
            + "click, w, h its size. Use include_image=false, upload=false for text. Only "
            + "request a JPEG for icons or images. If the JPEG is downscaled, the payload "
            + "gives the scale; coordinates always stay in screen pixels.",
            new JsonObject(),
            new JsonObject
            {
                ["include_image"] = P("boolean", "Include jpeg base64 (data_base64) in payload (default true)."),
                ["upload"] = P("boolean", "Also upload JPEG to gadget-data/windows-screen.jpg (default true)."),
                ["detail"] = DetailParam(),
            }, 30000);
        m["phone.tap"] = Cmd(SingleStep
            + "Click a screen-pixel point (x, y) or a visible-text label (exact first, then "
            + "partial; index picks among matches). button=right for context menus, "
            + "double=true for double-click, long_press_ms to hold. hover=true glides "
            + "the cursor onto the point/label and dwells (hover_ms, default 700) "
            + "WITHOUT clicking, so hover menus/tooltips appear and stay up; the "
            + "returned texts show the opened menu." + result,
            new JsonObject(),
            new JsonObject
            {
                ["x"] = P("number", "Horizontal coordinate in physical screen pixels."),
                ["y"] = P("number", "Vertical coordinate in physical screen pixels."),
                ["label"] = P("string", "Visible text label to locate and click instead of x,y."),
                ["index"] = P("integer", "0-based match index when multiple labels match (default 0)."),
                ["button"] = P("string", "left (default), right or middle."),
                ["double"] = P("boolean", "Double-click instead of single click (default false)."),
                ["long_press_ms"] = P("integer", "Hold duration in ms (100..2000)."),
                ["hover"] = P("boolean", "Hover instead of click: glide onto x,y/label and dwell, no buttons (default false)."),
                ["hover_ms"] = P("integer", "Hover dwell in ms (100..5000, default 700)."),
                ["wait_s"] = P("number", "Fixed delay in seconds (0.1-5); omit to wait until the screen settles (recommended)."),
                ["detail"] = DetailParam(),
            }, 45000);
        m["phone.type"] = Cmd(SingleStep
            + "Type in the focused field, or supply x,y or label with optional index to "
            + "click first. Text is sent as Unicode key events, so Korean, emoji and "
            + "newlines work directly without IME composition. Use enter=true to click, "
            + "type and press Enter in one call. clear=true selects all (Ctrl+A) and "
            + "replaces. committed=true means the field was read back containing the text.",
            new JsonObject
            {
                ["text"] = P("string", "Exact UTF-8 text to enter (Korean, English, spaces, emoji, newlines)."),
            },
            new JsonObject
            {
                ["x"] = P("number", "Field x in screen pixels, paired with y."),
                ["y"] = P("number", "Field y in screen pixels, paired with x."),
                ["label"] = P("string", "Click this visible-text label before typing."),
                ["index"] = P("number", "Zero-based label match (default 0)."),
                ["enter"] = P("boolean", "Press Enter after entering text (default false)."),
                ["clear"] = P("boolean", "Replace existing text instead of appending (default false)."),
                ["detail"] = DetailParam(),
            }, 60000);
        m["phone.key"] = Cmd(SingleStep
            + "Press a key or combo (enter, backspace, delete, tab, space, esc, arrows, "
            + "home, end, pageup, pagedown, f1-f12, ctrl+s, alt+tab, win+d, shift+tab, ...)."
            + result,
            new JsonObject { ["key"] = P("string", "Key name or +-joined combo.") },
            new JsonObject { ["detail"] = DetailParam() }, 15000);
        m["phone.swipe"] = Cmd(SingleStep
            + "Scroll with the mouse wheel by direction, or drag from (from_x, from_y) to "
            + "(to_x, to_y) with drag=true (plain from/to without drag also drags, as a "
            + "swipe). direction=down scrolls content down (wheel down). "
            + "slider=true + fraction=0..1 drags an image-detected slider handle "
            + "(track+handle found in the screenshot, e.g. playback-speed or volume) "
            + "to that fraction of its track (1 = right end = fastest/loudest) and "
            + "verifies the handle afterwards; near_label or region_* narrows the "
            + "search, expect_label (e.g. 1.5x) verifies when the menu closes. "
            + "Nothing is pressed when two alike are found; when none is found "
            + "but near_label + expect_label (e.g. 1.5x) are given and a track "
            + "line is visible left of the label, one click lands on the "
            + "estimated track point for that speed and expect_label must "
            + "verify it - never an unverified guess on a video surface." + result,
            new JsonObject(),
            new JsonObject
            {
                ["direction"] = P("string", "Scroll direction: down, up, left, right."),
                ["from_x"] = P("number", "Start x in screen pixels."),
                ["from_y"] = P("number", "Start y in screen pixels."),
                ["to_x"] = P("number", "End x in screen pixels."),
                ["to_y"] = P("number", "End y in screen pixels."),
                ["drag"] = P("boolean", "Drag with the left button held (default true when from/to are given)."),
                ["slider"] = P("boolean", "Image-detected slider drag mode (default false)."),
                ["fraction"] = P("number", "With slider: target handle position 0..1 along the track."),
                ["near_label"] = P("string", "With slider: visible label near the slider; search around it (panel above the label included)."),
                ["near_x"] = P("number", "With slider: anchor x from the previous read (with near_y); skips a fresh text capture so an opened panel does not auto-hide."),
                ["near_y"] = P("number", "With slider: anchor y from the previous read (with near_x)."),
                ["region_x"] = P("number", "With slider: search box left (screen pixels, with region_y/w/h)."),
                ["region_y"] = P("number", "With slider: search box top."),
                ["region_w"] = P("number", "With slider: search box width."),
                ["region_h"] = P("number", "With slider: search box height."),
                ["expect_label"] = P("string", "With slider: label that must show after (e.g. 1.5x)."),
                ["detail"] = DetailParam(),
            }, 30000);
        m["phone.open"] = Cmd(SingleStep
            + "Open an app by name: activates a matching running window, else launches the "
            + "Start-menu shortcut. Shortcut for the commonest pair: then=<exact visible "
            + "label> also clicks that label in the same call (then_scroll=true scrolls to "
            + "it first, then_see=<label> verifies). Anything longer is a phone.run plan."
            + result,
            new JsonObject
            {
                ["name"] = P("string", "App or window name as shown on this PC, in the PC's language."),
            },
            new JsonObject
            {
                ["then"] = P("string", "Exact visible-text label to click after the app opens (at most 40 characters)."),
                ["then_scroll"] = P("boolean", "With then: SCROLL UNTIL the label first (default false)."),
                ["then_see"] = P("string", "With then: exact label that must be showing after the click."),
                ["detail"] = DetailParam(),
            }, 90000);
        m["phone.home"] = Cmd(SingleStep + "Show the desktop (Win+D)." + result,
            new JsonObject(), new JsonObject { ["detail"] = DetailParam() }, 30000);
        m["phone.back"] = Cmd(SingleStep + "Back navigation (Alt+Left)." + result,
            new JsonObject(), new JsonObject { ["detail"] = DetailParam() }, 20000);
        m["phone.run"] = Cmd(PlanRule
            + " Examples (adapt the labels): home+open: " + ExampleHomeOpen
            + "  |  open+scroll-to+tap: " + ExampleOpenScrollTap
            + "  Grammar: start with ADVPILOT 1, then up to 16 steps, then END. Separate "
            + "by newlines or semicolons. HOME (show desktop), OPEN name, TAP exact text "
            + "label only, SEE label, BACK (Alt+Left), SCROLL UP or DOWN, SCROLL UNTIL "
            + "label (wheel-scrolls on the PC, up to 10 screenfuls, until that exact label "
            + "is visibly on screen; SCROLL UP UNTIL goes the other way), WAIT 0.2-5, "
            + "TYPE text (printable Unicode, up to 200 characters), ENTER, "
            + "HOVER label (glide + dwell, no click; opens hover menus), "
            + "SLIDE 0..1 [NEAR label] [EXPECT label] (image-detected slider drag "
            + "to that fraction, handle or EXPECT label verified; stops without "
            + "pressing when none/ambiguous). "
            + "Labels at most "
            + "40 characters; use | for alternate names or labels. Verify the last action "
            + "with SEE (a found SCROLL UNTIL also counts). A plan TAP searches below the "
            + "fold by itself. A TAP on a pay/delete/send label stops the plan with "
            + "confirmRequired - ask the user, then use one phone.tap. Returns final brief "
            + "texts (detail=full for everything), settled, per-step ms; a stopped plan "
            + "returns the screen it stopped on.",
            new JsonObject { ["plan"] = P("string", "ADVPILOT 1 plan text.") },
            new JsonObject { ["detail"] = DetailParam() }, 120000);
        m["device.health"] = Cmd(
            "Report MuseDive Windows status: armed, Muse connection, foreground window, "
            + "window list and display dimensions.",
            new JsonObject(), new JsonObject(), 15000);
        m["device.guide"] = Cmd(
            "Return the Markdown guide explaining how to see and operate this Windows PC.",
            new JsonObject(), new JsonObject(), 15000);
        return m;
    }

    public static double? TimeoutSeconds(string command)
    {
        if (Registered()[command] is not JsonObject c) return null;
        return c["timeout_ms"] is JsonValue v && v.TryGetValue(out int ms) ? ms / 1000.0 : null;
    }

    /// <summary>Seconds a command may wait for its turn (same table as Android).</summary>
    public static double QueueLimit(double? timeout, string command)
    {
        if (timeout == null) return 20;
        var longest = new Dictionary<string, double>
        {
            ["phone.tap"] = 10, ["phone.key"] = 4, ["phone.swipe"] = 6,
            ["phone.back"] = 6, ["phone.screen"] = 12, ["camera.capture"] = 4,
            ["phone.type"] = 45, ["phone.home"] = 23, ["phone.open"] = 78,
            ["phone.run"] = 60,
        };
        double l = longest.TryGetValue(command, out double v) ? v : 10;
        return Math.Max(1, Math.Min(20, timeout.Value - l - 2));
    }

    public static readonly string Guide =
        "# MuseDive Windows Controller\n\n"
        + "## " + PlanRule + "\n\n"
        + "Copy these shapes and adapt the labels - do not decompose them into single commands:\n\n"
        + "- Show desktop, then open an app: `" + ExampleHomeOpen + "`\n"
        + "- Open an app, scroll to a row, click it, verify: `" + ExampleOpenScrollTap + "`\n"
        + "- The same plan can carry `TYPE <text>` and `ENTER` after a TAP, and `BACK` "
        + "between screens: up to 16 steps, one call. Labels are exact visible text, at "
        + "most 40 characters, `|` for alternatives (Korean and English names both work "
        + "as alternatives).\n"
        + "- Playback-speed slider to the right end (1.5x), e.g. Netflix: "
        + "`ADVPILOT 1; TAP 1.0x; SLIDE 1 NEAR 1.0x EXPECT 1.5x; SEE 1.5x; END` - "
        + "TAP the speed button first (hover alone does not open that panel, and "
        + "player controls auto-hide); SLIDE reuses the tapped point, drags a "
        + "detected handle and verifies it; if detection finds nothing but the "
        + "track line shows left of the label, it clicks the estimated 1.5x "
        + "track point once and EXPECT must verify - no unverified guess-click "
        + "on the video (which would pause it).\n"
        + "- Only open-and-click-one-label? `phone.open` with `then=<exact label>` does it "
        + "in one call (`then_scroll=true` to scroll to it first, `then_see=<label>` to "
        + "verify). Longer than that is a plan.\n"
        + "- Guessing a label in a plan is safe and cheap: a missing or ambiguous label "
        + "stops the plan without clicking anything else and returns that screen.\n"
        + "- A plan TAP on a pay/delete/send label (결제, 삭제, 보내기, delete, send, ...) "
        + "stops with `confirmRequired`. Ask the user first; after approval, one "
        + "`phone.tap` does it.\n\n"
        + "### What the returned texts leave out (brief, the default)\n"
        + "Every command returns **brief** texts unless you pass `detail=full`: everything "
        + "clickable, editable, checkable, focused or selected, loading words, and short "
        + "plain text (headings, prices, dates, values, up to 40 characters). Left out: "
        + "long non-interactive prose, scrollable containers whose children are listed "
        + "anyway, and duplicates. `texts_omitted` counts the rows left out and "
        + "`texts_detail` says which cut you got. **When the job is to read content**, "
        + "ask once with `detail=full`. Plan steps themselves (TAP, SEE, SCROLL UNTIL) "
        + "always search the full screen.\n\n"
        + "This gadget is the MuseDive app running directly on the user's Windows PC. It "
        + "reads the foreground window through UI Automation (real element texts and "
        + "bounds, not OCR), lists top-level windows, takes screenshots on request, and "
        + "operates apps with synthetic mouse/keyboard input. A ring marks each click on "
        + "the user's screen; the tray icon is always visible while it runs.\n\n"
        + "## How to operate any app (Observe -> Act -> Verify)\n"
        + "1. **Observe:** action commands return `texts`, `foreground` and `windows` after "
        + "waiting for the screen to settle, plus `settled`, `screen_changed` and "
        + "`elapsed_ms`. For a fresh text read use `phone.screen` with "
        + "`include_image=false, upload=false`.\n"
        + "2. **Open an app:** `phone.open` with the app/window name; it activates a "
        + "running window or launches the Start-menu shortcut.\n"
        + "3. **Click anything:** a `label`, or a text's `x, y` centre. `button=right` "
        + "opens context menus, `double=true` double-clicks. For icons without text, "
        + "look at the screenshot and click screen-pixel coordinates (divide by `scale` "
        + "first if the image was downscaled).\n"
        + "4. **Type any language:** `phone.type` with a label or x,y plus `enter=true` "
        + "is click + type + Enter in one call. Korean is typed directly, no IME needed.\n"
        + "5. **Hover menus:** `phone.tap` with `hover=true` (or plan `HOVER <label>`) "
        + "glides onto the point and dwells without clicking; the menu stays up. "
        + "**Sliders:** `phone.swipe` with `slider=true, fraction=0..1` (or plan "
        + "`SLIDE 1 NEAR <label> EXPECT <label>`) finds the track+handle in the "
        + "image, drags the handle and verifies it; `expect_label=1.5x` verifies "
        + "a closing menu. Some panels (Netflix speed) open on TAP, not hover.\n"
        + "6. **Keys and combos:** `phone.key` takes `ctrl+s`, `alt+tab`, `win+d`, `f5`, "
        + "arrows, etc. `phone.home` shows the desktop, `phone.back` is Alt+Left.\n"
        + "7. **Verify:** the last action's texts usually suffice. Request an image only "
        + "when you need icons or images.\n\n"
        + "## Fast use (read this first)\n"
        + "- **The plan rule at the top is the whole game.**\n"
        + "- **Do not scroll-and-look.** `SCROLL UNTIL <label>` inside a plan scrolls on "
        + "the PC until that exact label is on screen; a plan TAP also searches below "
        + "the fold by itself.\n"
        + "- **Trust returned texts.** Actions already wait for the screen to settle "
        + "(event-driven, not a fixed delay) and return the new texts with timings. Do "
        + "not call `phone.screen` again just to confirm.\n"
        + "- **Text first, image rarely.**\n"
        + "- If a plan stops (`labelNotFound`, `notSeen`, `ambiguousLabel`, "
        + "`confirmRequired`), its returned texts show where it stopped; adjust instead "
        + "of re-running the same plan.\n\n"
        + "## Notes\n"
        + "- Coordinates are physical screen pixels; multi-monitor coordinates may be "
        + "negative. `phone.screen` and `device.health` give width and height.\n"
        + "- Commands run only while the user has armed MuseDive on the PC; "
        + "`device.health` and this guide always answer. If a command is refused as not "
        + "armed, stop and tell the user - do not retry in a loop.\n"
        + "- Some apps expose little UI Automation text (games, canvas apps, some "
        + "Electron/web content). Then texts may be sparse; use a screenshot and "
        + "coordinates, and say so instead of guessing.\n"
        + "- `app_policy_blocked:<process>` means the user has blocked that window in "
        + "MuseDive's window policy on the PC (finance/auth windows are blocked by "
        + "default, and MuseDive's own window always is): screen reading as well as "
        + "clicks and typing. It is a user setting, not an error - do not retry, do not "
        + "work around it, and do not try to change the setting; tell the user. "
        + "`phone.home`, `device.health` and this guide still work.\n";
}
