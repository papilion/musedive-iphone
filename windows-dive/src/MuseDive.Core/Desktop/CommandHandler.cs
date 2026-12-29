using System.Diagnostics;
using System.Text.Json.Nodes;

namespace MuseDive.Core;

/// <summary>
/// Dispatches the 12 gadget commands against an <see cref="IDesktop"/>.
/// Every action returns the settled screen brief in the same payload (no
/// extra round trip to look), plus elapsed_ms and per-phase timings so slow
/// steps are visible. Policy and armed checks live here and in the bridge,
/// mirroring Android: health/guide always answer, everything else needs the
/// user's arm switch, blocked windows refuse reads and actions alike.
/// </summary>
public sealed class CommandHandler
{
    private readonly IDesktop _desktop;
    private readonly IAppState _state;
    private readonly Func<byte[], string, string, bool>? _upload;

    /// <param name="upload">Optional screenshot uploader (data, path, mime) -> ok.</param>
    public CommandHandler(IDesktop desktop, IAppState state,
        Func<byte[], string, string, bool>? upload = null)
    {
        _desktop = desktop;
        _state = state;
        _upload = upload;
    }

    public JsonObject Handle(string command, JsonObject? parameters)
    {
        JsonObject p = parameters ?? new JsonObject();
        var watch = Stopwatch.StartNew();
        JsonObject result = command switch
        {
            "device.health" => Health(),
            "device.guide" => Ok(new JsonObject
            {
                ["format"] = "markdown",
                ["guide"] = Commands.Guide,
            }),
            "camera.capture" => Capture(p),
            "phone.screen" => Screen(p),
            "phone.tap" => Tap(p),
            "phone.type" => Type(p),
            "phone.key" => Key(p),
            "phone.swipe" => Swipe(p),
            "phone.open" => Open(p),
            "phone.home" => Simple(p, "phone.home", () => _desktop.Home()),
            "phone.back" => Simple(p, "phone.back", () => _desktop.Back()),
            "phone.run" => Run(p),
            // Aliases, not registered (12-name gadget parity): the registered
            // shapes are phone.tap hover=true and phone.swipe slider=true.
            "phone.hover" => Hover(p),
            "phone.slider" => Slider(p),
            _ => Error("unknown command: " + command),
        };
        watch.Stop();
        if (result["payload"] is JsonObject payload)
            payload["elapsed_ms"] = watch.ElapsedMilliseconds;
        return result;
    }

    // ------------------------------------------------------------------ helpers

    private static JsonObject Ok(JsonObject payload) =>
        new() { ["ok"] = true, ["payload"] = payload };

    private static JsonObject Error(string error, JsonObject? payload = null)
    {
        var o = new JsonObject { ["ok"] = false, ["error"] = error };
        if (payload != null) o["payload"] = payload;
        return o;
    }

    private static bool WantsFull(JsonObject p) =>
        JsonUtil.Str(p, "detail", "brief") == "full";

    private static bool Bool(JsonObject p, string key, bool fallback)
    {
        if (p[key] is JsonValue v && v.TryGetValue(out bool b)) return b;
        return fallback;
    }

    private static double? Num(JsonObject p, string key) =>
        JsonUtil.TryGetNumber(p[key], out double n) ? n : null;

    private static int Int(JsonObject p, string key, int fallback) =>
        Num(p, key) is double n ? (int)n : fallback;

    /// <summary>Policy refusal for the current foreground, or null when allowed.</summary>
    private string? PolicyRefusal(string action) =>
        _state.Policy.RefusalCode(action, _desktop.Foreground());

    private JsonObject Blocked(string code, bool full) =>
        Error(WindowPolicy.RefusalMessage(code), ScreenPayload(null, full, settled: false));

    private Snapshot SettledCapture(out long settleMs, out long captureMs)
    {
        var w = Stopwatch.StartNew();
        bool settled = _desktop.WaitQuiet(120, 1200, _state.CancelToken);
        settleMs = w.ElapsedMilliseconds;
        w.Restart();
        Snapshot s = _desktop.Capture();
        captureMs = w.ElapsedMilliseconds;
        return s with { Settled = settled, SettleMs = settleMs, CaptureMs = captureMs };
    }

    private JsonObject ScreenPayload(Snapshot? s, bool full, bool settled,
        string? beforePrint = null)
    {
        var payload = new JsonObject();
        if (s == null)
        {
            payload["texts"] = new JsonArray();
            payload["texts_detail"] = full ? "full" : "brief";
            payload["texts_omitted"] = 0;
            payload["settled"] = settled;
            return payload;
        }
        // A capture that landed on a blocked window (final plan snapshot,
        // post-action read, drift during OCR) must not serialize its texts.
        bool blockedFg = _state.Policy.IsBlocked(s.Foreground);
        ScreenBrief.Result brief = ScreenBrief.Filter(
            blockedFg ? Array.Empty<TextItem>() : s.Items, full);
        var texts = new JsonArray();
        foreach (TextItem item in brief.Rows)
        {
            var row = new JsonObject
            {
                ["text"] = item.Text,
                ["x"] = item.X,
                ["y"] = item.Y,
                ["w"] = item.W,
                ["h"] = item.H,
            };
            if (item.Clickable) row["clickable"] = true;
            if (item.Editable) row["editable"] = true;
            if (item.Focused) row["focused"] = true;
            if (!item.Enabled) row["enabled"] = false;
            if (item.Checkable) row["checked"] = item.Checked;
            if (item.Selected) row["selected"] = true;
            if (item.Scrollable) row["scrollable"] = true;
            if (item.Description) row["description"] = true;
            if (item.Source == "ocr") row["source"] = "ocr";
            if (full && !string.IsNullOrEmpty(item.Id)) row["id"] = item.Id;
            texts.Add(row);
        }
        payload["texts"] = texts;
        payload["texts_detail"] = full ? "full" : "brief";
        payload["texts_omitted"] = brief.Omitted;
        payload["settled"] = s.Settled;
        payload["width"] = s.Width;
        payload["height"] = s.Height;
        payload["coordinate_unit"] = "screen_pixels";
        payload["foreground"] = WindowJson(s.Foreground);
        var windows = new JsonArray();
        foreach (WindowInfo win in s.Windows) windows.Add(WindowJson(win));
        if (blockedFg) payload["policy_blocked"] = true;
        payload["windows"] = windows;
        if (s.OcrStatus != null) payload["ocr_status"] = s.OcrStatus;
        payload["timings"] = new JsonObject
        {
            ["settle_ms"] = s.SettleMs,
            ["capture_ms"] = s.CaptureMs,
            ["ocr_ms"] = s.OcrMs,
        };
        if (beforePrint != null)
            payload["screen_changed"] = ScreenBrief.Fingerprint(s) != beforePrint;
        return payload;
    }

    private JsonObject? WindowJson(WindowInfo? w) => w == null ? null : new JsonObject
    {
        // Blocked window titles can carry account/auth detail; never emit.
        ["title"] = _state.Policy.IsBlocked(w) ? "(blocked)" : w.Title,
        ["process"] = w.Process,
        ["active"] = w.Active,
        ["x"] = w.X,
        ["y"] = w.Y,
        ["w"] = w.W,
        ["h"] = w.H,
    };

    /// <summary>Action result: run, settle, return the new screen in the same payload.</summary>
    private JsonObject ActionResult(string action, JsonObject p, Action act,
        JsonObject? fields = null, double? waitSeconds = null)
    {
        bool full = WantsFull(p);
        if (PolicyRefusal(action) is string code) return Blocked(code, full);
        string before = ScreenBrief.Fingerprint(_desktop.Capture());
        var actWatch = Stopwatch.StartNew();
        act();
        long actMs = actWatch.ElapsedMilliseconds;
        Snapshot after;
        if (waitSeconds is double ws)
        {
            Thread.Sleep((int)(Math.Clamp(ws, 0.1, 5) * 1000));
            after = _desktop.Capture() with { Settled = false };
        }
        else
        {
            after = SettledCapture(out _, out _);
        }
        JsonObject payload = ScreenPayload(after, full, after.Settled, before);
        if (fields != null)
            foreach (KeyValuePair<string, JsonNode?> kv in fields)
                payload[kv.Key] = kv.Value?.DeepClone();
        if (payload["timings"] is JsonObject timings) timings["action_ms"] = actMs;
        return Ok(payload);
    }

    // ------------------------------------------------------------------ commands

    private JsonObject Health()
    {
        Snapshot? s = null;
        try { s = _desktop.Capture(); } catch (Exception) { /* health must answer */ }
        var payload = new JsonObject
        {
            ["armed"] = _state.Armed,
            ["connected"] = _state.Connected,
            ["status"] = _state.Status,
            ["version"] = Commands.Version,
            ["platform"] = "windows",
            ["finance_block"] = _state.Policy.BlockFinanceAuth,
        };
        if (s != null)
        {
            payload["screen_width"] = s.Width;
            payload["screen_height"] = s.Height;
            payload["coordinate_unit"] = "screen_pixels";
            if (_state.Armed)
            {
                payload["foreground"] = WindowJson(s.Foreground);
                var windows = new JsonArray();
                foreach (WindowInfo w in s.Windows) windows.Add(WindowJson(w));
                payload["windows"] = windows;
            }
        }
        return Ok(payload);
    }

    private JsonObject Capture(JsonObject p)
    {
        if (PolicyRefusal("camera.capture") is string code) return Blocked(code, false);
        double quality = Math.Clamp(Num(p, "quality") ?? 0.65, 0.3, 0.85);
        ScreenshotResult shot = _desktop.Screenshot(quality);
        return Ok(new JsonObject
        {
            ["format"] = "jpeg-base64",
            ["data_base64"] = Convert.ToBase64String(shot.Jpeg),
            ["width"] = shot.Width,
            ["height"] = shot.Height,
            ["image_width"] = shot.ImageWidth,
            ["image_height"] = shot.ImageHeight,
            ["scale"] = shot.Scale,
            ["coordinate_unit"] = "screen_pixels",
        });
    }

    private JsonObject Screen(JsonObject p)
    {
        bool full = WantsFull(p);
        if (PolicyRefusal("phone.screen") is string code) return Blocked(code, full);
        Snapshot s = SettledCapture(out _, out _);
        JsonObject payload = ScreenPayload(s, full, s.Settled);
        bool includeImage = Bool(p, "include_image", true);
        bool upload = Bool(p, "upload", true);
        if (includeImage || upload)
        {
            try
            {
                ScreenshotResult shot = _desktop.Screenshot(0.65);
                payload["image_width"] = shot.ImageWidth;
                payload["image_height"] = shot.ImageHeight;
                payload["scale"] = shot.Scale;
                if (includeImage)
                {
                    payload["format"] = "jpeg-base64";
                    payload["data_base64"] = Convert.ToBase64String(shot.Jpeg);
                }
                if (upload && _upload != null &&
                    _upload(shot.Jpeg, "gadget-data/windows-screen.jpg", "image/jpeg"))
                    payload["vm_image_path"] = "gadget-data/windows-screen.jpg";
            }
            catch (Exception e)
            {
                payload["image_error"] = e.Message;
            }
        }
        return Ok(payload);
    }

    private JsonObject Tap(JsonObject p)
    {
        bool full = WantsFull(p);
        if (PolicyRefusal("phone.tap") is string code) return Blocked(code, full);
        int x, y;
        string? label = JsonUtil.GetString(p, "label");
        if (!string.IsNullOrEmpty(label))
        {
            Snapshot s = _desktop.Capture();
            List<TextItem> matches = ScreenBrief.LabelMatches(s.Items, label);
            int index = Int(p, "index", 0);
            if (matches.Count == 0)
                return Error("label not found: " + label,
                    ScreenPayload(s, full, s.Settled));
            if (index < 0 || index >= matches.Count)
                return Error("label index out of range: " + index + " of " + matches.Count,
                    ScreenPayload(s, full, s.Settled));
            x = matches[index].X;
            y = matches[index].Y;
        }
        else if (Num(p, "x") is double nx && Num(p, "y") is double ny)
        {
            x = (int)nx;
            y = (int)ny;
        }
        else
        {
            return Error("phone.tap needs x,y or label");
        }
        if (Bool(p, "hover", false))
        {
            int hoverMs = Math.Clamp(Int(p, "hover_ms", 700), 100, 5000);
            var hoverFields = new JsonObject
            {
                ["hover_x"] = x, ["hover_y"] = y, ["hover_ms"] = hoverMs,
            };
            return ActionResult("phone.tap", p,
                () => _desktop.Hover(x, y, hoverMs), hoverFields, Num(p, "wait_s"));
        }
        string button = JsonUtil.Str(p, "button", "left").ToLowerInvariant();
        if (button is not ("left" or "right" or "middle"))
            return Error("button must be left, right or middle");
        bool dbl = Bool(p, "double", false);
        int hold = Math.Clamp(Int(p, "long_press_ms", 0), 0, 2000);
        var fields = new JsonObject { ["tapped_x"] = x, ["tapped_y"] = y };
        return ActionResult("phone.tap", p,
            () => _desktop.Click(x, y, button, dbl, hold), fields, Num(p, "wait_s"));
    }

    private JsonObject Type(JsonObject p)
    {
        bool full = WantsFull(p);
        if (PolicyRefusal("phone.type") is string code) return Blocked(code, full);
        string? text = JsonUtil.GetString(p, "text");
        if (text == null) return Error("phone.type needs text");
        bool enter = Bool(p, "enter", false);
        bool clear = Bool(p, "clear", false);
        var fields = new JsonObject();
        JsonObject result = ActionResult("phone.type", p, () =>
        {
            string? label = JsonUtil.GetString(p, "label");
            if (!string.IsNullOrEmpty(label))
            {
                Snapshot s = _desktop.Capture();
                List<TextItem> matches = ScreenBrief.LabelMatches(s.Items, label);
                int index = Int(p, "index", 0);
                if (matches.Count == 0 || index < 0 || index >= matches.Count)
                    throw new InvalidOperationException("label not found: " + label);
                _desktop.Click(matches[index].X, matches[index].Y, "left", false, 0);
                fields["tapped_x"] = matches[index].X;
                fields["tapped_y"] = matches[index].Y;
                _desktop.WaitQuiet(150, 1500, _state.CancelToken);
            }
            else if (Num(p, "x") is double nx && Num(p, "y") is double ny)
            {
                _desktop.Click((int)nx, (int)ny, "left", false, 0);
                fields["tapped_x"] = (int)nx;
                fields["tapped_y"] = (int)ny;
                _desktop.WaitQuiet(150, 1500, _state.CancelToken);
            }
            if (clear) _desktop.Key("ctrl+a");
            _desktop.TypeText(text);
            if (enter) _desktop.Key("enter");
            fields["enter_sent"] = enter;
        }, fields);
        if (result["payload"] is JsonObject payload)
        {
            // Read-back: committed only when the settled screen shows the text
            // (or its first line) in some element. Absent is unconfirmed, not failed.
            string probe = text.Split('\n')[0].Trim();
            bool committed = probe.Length > 0 && payload["texts"] is JsonArray texts &&
                texts.Any(t => t is JsonObject row &&
                    JsonUtil.Str(row, "text", "").Contains(probe, StringComparison.Ordinal));
            payload["committed"] = committed;
        }
        return result;
    }

    private JsonObject Key(JsonObject p)
    {
        string? key = JsonUtil.GetString(p, "key");
        if (string.IsNullOrEmpty(key)) return Error("phone.key needs key");
        return ActionResult("phone.key", p, () => _desktop.Key(key),
            new JsonObject { ["key"] = key });
    }

    private JsonObject Swipe(JsonObject p)
    {
        if (Bool(p, "slider", false)) return Slider(p);
        string? direction = JsonUtil.GetString(p, "direction");
        if (!string.IsNullOrEmpty(direction))
        {
            Snapshot s = _desktop.Capture();
            int cx = s.Foreground is { W: > 0 } fg ? fg.X + fg.W / 2 : s.Width / 2;
            int cy = s.Foreground is { H: > 0 } fg2 ? fg2.Y + fg2.H / 2 : s.Height / 2;
            (int dx, int dy) = direction.ToLowerInvariant() switch
            {
                "down" => (0, -600),
                "up" => (0, 600),
                "right" => (600, 0),
                "left" => (-600, 0),
                _ => (0, 0),
            };
            if (dx == 0 && dy == 0) return Error("direction must be down, up, left or right");
            return ActionResult("phone.swipe", p, () => _desktop.Scroll(cx, cy, dx, dy));
        }
        if (Num(p, "from_x") is double fx && Num(p, "from_y") is double fy &&
            Num(p, "to_x") is double tx && Num(p, "to_y") is double ty)
        {
            return ActionResult("phone.swipe", p,
                () => _desktop.Drag((int)fx, (int)fy, (int)tx, (int)ty));
        }
        return Error("phone.swipe needs direction or from_x/from_y/to_x/to_y");
    }

    private JsonObject Hover(JsonObject p)
    {
        var q = new JsonObject();
        foreach (KeyValuePair<string, JsonNode?> kv in p)
            q[kv.Key] = kv.Value?.DeepClone();
        q["hover"] = true;
        return Tap(q);
    }

    /// <summary>phone.swipe slider=true: image-detected slider drag to
    /// fraction (0..1) of the track, handle verified after. Optional
    /// near_label / region_* narrows the search; expect_label (e.g. "1.5x")
    /// verifies when the menu closes over the slider. No detection or an
    /// ambiguous pair means no input at all.</summary>
    private JsonObject Slider(JsonObject p)
    {
        bool full = WantsFull(p);
        if (PolicyRefusal("phone.swipe") is string code) return Blocked(code, full);
        if (Num(p, "fraction") is not double fraction || fraction < 0 || fraction > 1)
            return Error("phone.swipe slider=true needs fraction 0..1");
        (int X, int Y, int W, int H)? region = null;
        (int X, int Y)? anchor = null;
        string? nearLabel = JsonUtil.GetString(p, "near_label");
        if (Num(p, "near_x") is double nx && Num(p, "near_y") is double ny)
        {
            // Coordinates from the previous read: no fresh text capture
            // (seconds of OCR) while an opened panel auto-hides.
            anchor = ((int)nx, (int)ny);
            region = SliderControl.RegionNear((int)nx, (int)ny);
        }
        else if (!string.IsNullOrEmpty(nearLabel))
        {
            Snapshot s = _desktop.Capture();
            List<TextItem> matches = ScreenBrief.LabelMatches(s.Items, nearLabel);
            int index = Int(p, "index", 0);
            if (matches.Count == 0 || index < 0 || index >= matches.Count)
                return Error("label not found: " + nearLabel,
                    ScreenPayload(s, full, s.Settled));
            TextItem near = matches[index];
            anchor = (near.X, near.Y);
            region = SliderControl.RegionNear(near.X, near.Y);
        }
        else if (Num(p, "region_x") is double rx && Num(p, "region_y") is double ry
            && Num(p, "region_w") is double rw && Num(p, "region_h") is double rh)
        {
            region = ((int)rx, (int)ry, (int)rw, (int)rh);
        }
        string? expect = JsonUtil.GetString(p, "expect_label");
        var fields = new JsonObject();
        SliderControl.Outcome? outcome = null;
        JsonObject result = ActionResult("phone.swipe", p, () =>
        {
            outcome = SliderControl.Execute(_desktop, _state, fraction, region,
                string.IsNullOrEmpty(expect) ? null : new[] { expect }, anchor);
            fields["slider_verified"] = outcome.Verified;
            fields["slider_reason"] = outcome.Reason;
            fields["slider_detail"] = outcome.Detail;
            fields["slider_attempts"] = outcome.Attempts;
            fields["slider_candidates"] = outcome.Candidates;
            if (outcome.Before != null)
            {
                fields["handle_from"] = outcome.Before.Fraction;
                fields["track"] = new JsonObject
                {
                    ["x1"] = outcome.Before.StartX, ["y1"] = outcome.Before.StartY,
                    ["x2"] = outcome.Before.EndX, ["y2"] = outcome.Before.EndY,
                    ["handle_x"] = outcome.Before.HandleX,
                    ["handle_y"] = outcome.Before.HandleY,
                    ["vertical"] = outcome.Before.Vertical,
                    ["score"] = outcome.Before.Score,
                };
            }
            if (outcome.After != null)
                fields["handle_to"] = outcome.After.Fraction;
        }, fields);
        if (outcome is { Ok: false } && result["payload"] is JsonObject payload)
            return Error(outcome.Reason + ": " + outcome.Detail,
                (JsonObject)payload.DeepClone());
        return result;
    }

    private JsonObject Open(JsonObject p)
    {
        bool full = WantsFull(p);
        string? name = JsonUtil.GetString(p, "name");
        if (string.IsNullOrEmpty(name)) return Error("phone.open needs name");
        if (_state.Policy.IsBlockedName(name))
            return Blocked(WindowPolicy.BlockedCode + ":" + name, full);
        string? then = JsonUtil.GetString(p, "then");
        if (string.IsNullOrEmpty(then))
        {
            string opened = "", error = "";
            JsonObject result = ActionResult("phone.open", p, () =>
            {
                if (!_desktop.OpenApp(name, out opened, out error))
                    throw new InvalidOperationException(error.Length > 0 ? error
                        : "app not found: " + name);
            });
            if (result["payload"] is JsonObject payload) payload["opened"] = opened;
            return result;
        }
        // open + one tap (+ optional scroll/see) as a mini plan, one call.
        var steps = new List<PilotPlan.Step>
        {
            PilotPlan.Step.Labelled(PilotPlan.Verb.Open, new[] { name }),
        };
        if (Bool(p, "then_scroll", false))
            steps.Add(PilotPlan.Step.ScrollUntil(PilotPlan.Direction.Down, new[] { then }));
        steps.Add(PilotPlan.Step.Labelled(PilotPlan.Verb.Tap, new[] { then }));
        string? thenSee = JsonUtil.GetString(p, "then_see");
        if (!string.IsNullOrEmpty(thenSee))
            steps.Add(PilotPlan.Step.Labelled(PilotPlan.Verb.See, new[] { thenSee }));
        return RunPlan(new PilotPlan(steps), full);
    }

    private JsonObject Simple(JsonObject p, string action, Action act) =>
        // home is an escape action (never policy-blocked), back is not.
        ActionResult(action, p, act);

    private JsonObject Run(JsonObject p)
    {
        string? planText = JsonUtil.GetString(p, "plan");
        if (string.IsNullOrEmpty(planText)) return Error("phone.run needs plan");
        bool full = WantsFull(p);
        var executor = new PlanExecutor(_desktop, _state);
        JsonObject report = executor.Run(planText);
        return PlanResult(report, full);
    }

    private JsonObject RunPlan(PilotPlan plan, bool full)
    {
        var executor = new PlanExecutor(_desktop, _state);
        JsonObject report = executor.Run(plan);
        return PlanResult(report, full);
    }

    private JsonObject PlanResult(JsonObject report, bool full)
    {
        Snapshot after = SettledCapture(out _, out _);
        JsonObject payload = ScreenPayload(after, full, after.Settled);
        foreach (KeyValuePair<string, JsonNode?> kv in report)
            payload[kv.Key] = kv.Value?.DeepClone();
        string? failure = PlanExecutor.FailureText(report);
        return failure == null ? Ok(payload) : Error(failure, payload);
    }
}
