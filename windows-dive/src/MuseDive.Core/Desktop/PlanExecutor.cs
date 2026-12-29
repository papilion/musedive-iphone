using System.Diagnostics;
using System.Text.Json.Nodes;

namespace MuseDive.Core;

/// <summary>
/// Runs an ADVPILOT plan on the desktop in one call — the speed core: every
/// step executes locally, waits are event-driven quiet waits, and the result
/// carries the final screen brief plus per-step milliseconds, so the agent
/// needs no read between known steps. Anything it cannot confirm stops the
/// run; nothing is clicked or typed on a guess. Report shape matches Android
/// PlanExecutor (outcome/reason/failed_step/steps/total) with ms added.
/// </summary>
public sealed class PlanExecutor
{
    public const int DefaultLimitMs = 110_000;
    private const int MaxScrollSearch = 10;

    private readonly IDesktop _desktop;
    private readonly IAppState _state;
    private long _deadlineMs;
    private bool _unchecked = true;
    private JsonObject? _stepDetail;
    // Last TAP/HOVER target: a following SLIDE NEAR the same label reuses
    // these coordinates instead of a fresh text capture. That capture can
    // take seconds (OCR) while a just-opened player panel auto-hides.
    private (IReadOnlyList<string> Labels, int X, int Y, long Tick)? _lastPoint;

    public PlanExecutor(IDesktop desktop, IAppState state)
    {
        _desktop = desktop;
        _state = state;
    }

    private sealed class Stop : Exception
    {
        public string Reason { get; }
        public Stop(string reason) : base(reason) => Reason = reason;
    }

    public JsonObject Run(string planText, int limitMs = DefaultLimitMs)
    {
        PilotPlan plan;
        try { plan = PilotPlan.Parse(planText); }
        catch (PilotPlan.ParseError e)
        {
            return new JsonObject
            {
                ["outcome"] = "blocked",
                ["reason"] = "invalid_plan",
                ["failed_step"] = null,
                ["steps"] = new JsonArray(),
                ["total"] = 0,
                ["error"] = "invalid plan: " + PilotPlan.ParseError.Camel(e.ReasonCode)
                    + (e.Line > 0 ? " at line " + e.Line : ""),
                ["line"] = e.Line,
            };
        }
        return Run(plan, limitMs);
    }

    public JsonObject Run(PilotPlan plan, int limitMs = DefaultLimitMs)
    {
        var totalWatch = Stopwatch.StartNew();
        if (plan.Steps.Count == 0)
            return Report("blocked", "policy", null, new JsonArray(), 0, totalWatch);
        if (!_state.Armed)
        {
            JsonObject outObj = Report("blocked", "cancelled", null, new JsonArray(),
                plan.Steps.Count, totalWatch);
            outObj["error"] = "MuseDive is not armed. Nothing was done.";
            return outObj;
        }
        _deadlineMs = Environment.TickCount64 + Math.Max(5000, limitMs);
        _unchecked = true;

        var done = new JsonArray();
        for (int i = 0; i < plan.Steps.Count; i++)
        {
            var watch = Stopwatch.StartNew();
            _stepDetail = null;
            string reason = "ok";
            try { Perform(plan.Steps[i]); }
            catch (Stop stop) { reason = stop.Reason; }
            catch (OperationCanceledException) { reason = "cancelled"; }
            catch (Exception) { reason = "inputFailed"; }
            watch.Stop();
            var row = new JsonObject
            {
                ["index"] = i,
                ["verb"] = plan.Steps[i].Verb.ToString().ToUpperInvariant(),
                ["reason"] = reason,
                ["ms"] = watch.ElapsedMilliseconds,
                ["seconds"] = watch.ElapsedMilliseconds / 1000.0,
            };
            if (_stepDetail != null)
                foreach (KeyValuePair<string, JsonNode?> kv in _stepDetail)
                    row[kv.Key] = kv.Value?.DeepClone();
            done.Add(row);
            if (reason != "ok")
                return Report("not_verified", reason, i, done, plan.Steps.Count, totalWatch);
        }
        if (_unchecked)
            return Report("not_verified", "nothingChecked", null, done,
                plan.Steps.Count, totalWatch);
        return Report("verified", "ok", null, done, plan.Steps.Count, totalWatch);
    }

    private static JsonObject Report(string outcome, string reason, int? failedStep,
        JsonArray steps, int total, Stopwatch watch) => new()
    {
        ["outcome"] = outcome,
        ["reason"] = reason,
        ["failed_step"] = failedStep.HasValue ? JsonValue.Create(failedStep.Value) : null,
        ["steps"] = steps,
        ["total"] = total,
        ["elapsed_ms"] = watch.ElapsedMilliseconds,
    };

    /// <summary>The error an agent should see for a run that was not verified; null when verified.</summary>
    public static string? FailureText(JsonObject report)
    {
        string outcome = JsonUtil.Str(report, "outcome", "");
        string reason = JsonUtil.Str(report, "reason", "");
        int total = report["total"] is JsonValue tv && tv.TryGetValue(out int t) ? t : 0;
        int? failed = report["failed_step"] is JsonValue fv && fv.TryGetValue(out int f) ? f : null;
        string at = failed.HasValue ? " at step " + (failed.Value + 1) + " of " + total : "";
        if (outcome == "verified") return null;
        if (outcome == "blocked")
        {
            string error = JsonUtil.Str(report, "error", "");
            return error.Length > 0 ? error
                : "plan blocked (" + reason + "). Nothing was done.";
        }
        if (reason == "nothingChecked")
            return "plan not verified (nothingChecked): every step ran (" + total
                + " in all), but the last action was not checked with SEE. "
                + "Look with phone.screen before running any of them again.";
        if (reason == "confirmRequired")
            return "plan stopped" + at + " (confirmRequired): the next tap pays, deletes or "
                + "sends. Ask the user to confirm first; after approval use a single "
                + "phone.tap for that label. Earlier steps may already have happened.";
        if (reason.StartsWith(WindowPolicy.BlockedCode + ":", StringComparison.Ordinal))
            return WindowPolicy.RefusalMessage(reason) + " The plan stopped" + at
                + "; earlier steps may already have happened.";
        if (reason == "cancelled")
            return "plan not verified (cancelled)" + at
                + ". The user stopped MuseDive during the run. Do not run it again unless asked.";
        return "plan not verified (" + reason + ")" + at
            + ". The screen may have changed anyway: look with phone.screen before retrying.";
    }

    // ------------------------------------------------------------------ steps

    private void Check()
    {
        if (!_state.Armed || _state.CancelToken.IsCancellationRequested)
            throw new Stop("cancelled");
        if (Environment.TickCount64 > _deadlineMs) throw new Stop("timeout");
    }

    private void CheckPolicy(PilotPlan.Verb verb)
    {
        if (verb is PilotPlan.Verb.Home or PilotPlan.Verb.Wait) return;
        string? code = _state.Policy.RefusalCode(
            verb.ToString().ToUpperInvariant(), _desktop.Foreground());
        if (code != null) throw new Stop(code);
    }

    private Snapshot SettledCapture()
    {
        bool settled = _desktop.WaitQuiet(quietMs: 120, timeoutMs: 1200, _state.CancelToken);
        Snapshot s = _desktop.Capture();
        return s with { Settled = settled };
    }

    private void Perform(PilotPlan.Step step)
    {
        Check();
        if (step.Verb != PilotPlan.Verb.Open) CheckPolicy(step.Verb);
        switch (step.Verb)
        {
            case PilotPlan.Verb.Home:
                _desktop.Home();
                _desktop.WaitQuiet(120, 1000, _state.CancelToken);
                _unchecked = true;
                break;
            case PilotPlan.Verb.Back:
                _desktop.Back();
                _desktop.WaitQuiet(120, 1000, _state.CancelToken);
                _unchecked = true;
                break;
            case PilotPlan.Verb.Enter:
                _desktop.Key("enter");
                _desktop.WaitQuiet(120, 1200, _state.CancelToken);
                _unchecked = true;
                break;
            case PilotPlan.Verb.Wait:
                WaitSeconds(step.Seconds);
                break;
            case PilotPlan.Verb.Type:
                _desktop.TypeText(step.Text!);
                _unchecked = true;
                break;
            case PilotPlan.Verb.Open:
                Open(step);
                break;
            case PilotPlan.Verb.Tap:
                Tap(step);
                break;
            case PilotPlan.Verb.See:
                See(step);
                break;
            case PilotPlan.Verb.Scroll:
                Scroll(step);
                break;
            case PilotPlan.Verb.Hover:
                Hover(step);
                break;
            case PilotPlan.Verb.Slide:
                Slide(step);
                break;
        }
    }

    private void WaitSeconds(double seconds)
    {
        long end = Environment.TickCount64 + (long)(seconds * 1000);
        while (Environment.TickCount64 < end)
        {
            Check();
            Thread.Sleep(20);
        }
    }

    private void Open(PilotPlan.Step step)
    {
        foreach (string name in step.Labels)
        {
            Check();
            if (_state.Policy.IsBlockedName(name))
                throw new Stop(WindowPolicy.BlockedCode + ":" + name);
            if (_desktop.OpenApp(name, out string opened, out _))
            {
                _desktop.WaitQuiet(200, 4000, _state.CancelToken);
                CheckPolicy(PilotPlan.Verb.Open);   // judge where we landed, too
                _stepDetail = new JsonObject { ["opened"] = opened };
                _unchecked = true;
                return;
            }
        }
        throw new Stop("appNotFound");
    }

    private void Tap(PilotPlan.Step step)
    {
        foreach (string label in step.Labels)
            if (WindowPolicy.NeedsConfirm(label))
                throw new Stop("confirmRequired");
        TextItem? target = FindWithScrollSearch(step.Labels, out int scrolls);
        if (target == null) throw new Stop("labelNotFound");
        Check();   // disarm during the label search must stop the click
        CheckPolicy(PilotPlan.Verb.Tap);
        _desktop.Click(target.X, target.Y, "left", false, 0);
        _lastPoint = (step.Labels, target.X, target.Y, Environment.TickCount64);
        _stepDetail = new JsonObject
        {
            ["tapped_x"] = target.X,
            ["tapped_y"] = target.Y,
            ["scrolls"] = scrolls,
        };
        _desktop.WaitQuiet(120, 1200, _state.CancelToken);
        _unchecked = true;
    }

    private void Hover(PilotPlan.Step step)
    {
        TextItem? target = FindWithScrollSearch(step.Labels, out int scrolls);
        if (target == null) throw new Stop("labelNotFound");
        Check();   // disarm during the search must stop the move
        CheckPolicy(PilotPlan.Verb.Hover);
        _desktop.Hover(target.X, target.Y, 900);
        _lastPoint = (step.Labels, target.X, target.Y, Environment.TickCount64);
        _stepDetail = new JsonObject
        {
            ["hover_x"] = target.X,
            ["hover_y"] = target.Y,
            ["scrolls"] = scrolls,
        };
        // Short: a long settle wait lets auto-hiding player controls
        // (and the panel the hover opened) disappear before the next step.
        _desktop.WaitQuiet(80, 400, _state.CancelToken);
        _unchecked = true;   // menu is up; a following SEE/TAP checks it
    }

    private void Slide(PilotPlan.Step step)
    {
        (int X, int Y, int W, int H)? region = null;
        (int X, int Y)? anchor = null;
        if (step.Labels.Count > 0)
        {
            int nearX, nearY;
            if (_lastPoint is { } cached
                && Environment.TickCount64 - cached.Tick <= 15000
                && step.Labels.Any(l => cached.Labels.Contains(l)))
            {
                // Just tapped/hovered this label (e.g. TAP 1.0x opened the
                // speed panel): go straight to image detection before the
                // panel auto-hides, no seconds-long text capture between.
                nearX = cached.X;
                nearY = cached.Y;
            }
            else
            {
                Snapshot s = _desktop.Capture();
                TextItem? near = FirstMatch(s, step.Labels)
                    ?? step.Labels
                        .SelectMany(l => ScreenBrief.LabelMatches(s.Items, l))
                        .FirstOrDefault();
                if (near == null) throw new Stop("labelNotFound");
                nearX = near.X;
                nearY = near.Y;
            }
            anchor = (nearX, nearY);
            region = SliderControl.RegionNear(nearX, nearY);
        }
        Check();
        CheckPolicy(PilotPlan.Verb.Slide);
        SliderControl.Outcome outcome = SliderControl.Execute(
            _desktop, _state, step.Fraction, region, step.ExpectLabels, anchor);
        _stepDetail = new JsonObject
        {
            ["slider_reason"] = outcome.Reason,
            ["slider_detail"] = outcome.Detail,
            ["slider_verified"] = outcome.Verified,
            ["slider_attempts"] = outcome.Attempts,
            ["slider_candidates"] = outcome.Candidates,
        };
        if (outcome.Before != null)
        {
            _stepDetail["handle_from"] = outcome.Before.Fraction;
            _stepDetail["handle_to"] = outcome.After?.Fraction;
            _stepDetail["track"] = new JsonObject
            {
                ["x1"] = outcome.Before.StartX, ["y1"] = outcome.Before.StartY,
                ["x2"] = outcome.Before.EndX, ["y2"] = outcome.Before.EndY,
                ["handle_x"] = outcome.Before.HandleX,
                ["handle_y"] = outcome.Before.HandleY,
                ["vertical"] = outcome.Before.Vertical,
                ["score"] = outcome.Before.Score,
            };
        }
        if (!outcome.Ok) throw new Stop(outcome.Reason);
        _unchecked = false;   // handle position (or EXPECT label) verified
    }

    private void See(PilotPlan.Step step)
    {
        // Event-driven first look, then quiet-wait rechecks within a bound.
        // A capture can itself take seconds (OCR fallback), so the bound is
        // checked between captures and a foreground drift mid-SEE extends it
        // once: the window we were watching left, wait for the new one to
        // settle and look again instead of failing on the wrong window.
        long end = Environment.TickCount64 + 2500;
        bool extended = false;
        int captures = 0;
        WindowInfo? firstFg = null;
        Snapshot? last = null;
        while (true)
        {
            Check();
            Snapshot s = _desktop.Capture();
            captures++;
            last = s;
            firstFg ??= s.Foreground;
            if (_state.Policy.IsBlocked(s.Foreground))
                throw new Stop(WindowPolicy.BlockedCode + ":"
                    + (s.Foreground!.Process.Length > 0
                        ? s.Foreground.Process : s.Foreground.Title));
            foreach (string label in step.Labels)
                if (ScreenBrief.ExactMatches(s.Items, label).Count > 0)
                {
                    _unchecked = false;
                    if (captures > 1)
                        _stepDetail = new JsonObject
                        {
                            ["see_captures"] = captures,
                            ["foreground_changed"] = Drifted(firstFg, s.Foreground),
                        };
                    return;
                }
            bool drifted = Drifted(firstFg, s.Foreground);
            if (drifted && !extended)
            {
                extended = true;
                end = Math.Max(end, Environment.TickCount64 + 3000);
            }
            if (Environment.TickCount64 >= end)
            {
                // Fail with the cause, not just notSeen: which window was
                // actually in front, whether it drifted, and OCR state.
                _stepDetail = new JsonObject
                {
                    ["see_captures"] = captures,
                    ["foreground_changed"] = drifted,
                    ["foreground_title"] = last.Foreground?.Title ?? "",
                    ["foreground_process"] = last.Foreground?.Process ?? "",
                    ["ocr_status"] = last.OcrStatus ?? "",
                };
                throw new Stop(drifted ? "notSeenForegroundChanged" : "notSeen");
            }
            _desktop.WaitQuiet(100, 400, _state.CancelToken);
        }
    }

    private static bool Drifted(WindowInfo? a, WindowInfo? b) =>
        a != null && b != null &&
        ((a.Handle != 0 && b.Handle != 0 && a.Handle != b.Handle)
            || a.Title != b.Title || a.Process != b.Process);

    private void Scroll(PilotPlan.Step step)
    {
        if (!step.IsScrollUntil)
        {
            Snapshot s = _desktop.Capture();
            (int x, int y) = ScrollPoint(s);
            int delta = step.Direction == PilotPlan.Direction.Up ? 600 : -600;
            Check();
            _desktop.Scroll(x, y, 0, delta);
            _desktop.WaitQuiet(120, 1000, _state.CancelToken);
            _unchecked = true;
            return;
        }
        TextItem? found = ScrollUntil(step.Labels, step.Direction ?? PilotPlan.Direction.Down,
            out int scrolls);
        _stepDetail = new JsonObject { ["scrolls"] = scrolls };
        if (found == null) throw new Stop("labelNotFound");
        _unchecked = false;   // a found SCROLL UNTIL counts as the check
    }

    private (int, int) ScrollPoint(Snapshot s)
    {
        if (s.Foreground is { W: > 0, H: > 0 } fg)
            return (fg.X + fg.W / 2, fg.Y + fg.H / 2);
        return (s.Width / 2, s.Height / 2);
    }

    /// <summary>
    /// Exact label in the current tree; if absent, wheel-scroll down (then back
    /// up past the start) searching, like Android's below/above-the-fold TAP.
    /// Ambiguity (same exact label in two places) stops instead of guessing.
    /// </summary>
    private TextItem? FindWithScrollSearch(IReadOnlyList<string> labels, out int scrolls)
    {
        scrolls = 0;
        Snapshot s = _desktop.Capture();
        TextItem? hit = UniqueMatch(s, labels);
        if (hit != null) return hit;

        (int x, int y) = ScrollPoint(s);
        string lastPrint = ScreenBrief.Fingerprint(s);
        for (int i = 0; i < MaxScrollSearch; i++)
        {
            Check();
            _desktop.Scroll(x, y, 0, -600);
            scrolls++;
            _desktop.WaitQuiet(180, 2500, _state.CancelToken);
            s = _desktop.Capture();
            hit = UniqueMatch(s, labels);
            if (hit != null) return hit;
            string print = ScreenBrief.Fingerprint(s);
            if (print == lastPrint) break;   // page end: further scrolling does nothing
            lastPrint = print;
        }
        return null;
    }

    private TextItem? ScrollUntil(IReadOnlyList<string> labels,
        PilotPlan.Direction direction, out int scrolls)
    {
        scrolls = 0;
        Snapshot s = _desktop.Capture();
        TextItem? hit = FirstMatch(s, labels);
        if (hit != null) return hit;
        (int x, int y) = ScrollPoint(s);
        int delta = direction == PilotPlan.Direction.Up ? 600 : -600;
        string lastPrint = ScreenBrief.Fingerprint(s);
        for (int i = 0; i < MaxScrollSearch; i++)
        {
            Check();
            _desktop.Scroll(x, y, 0, delta);
            scrolls++;
            _desktop.WaitQuiet(180, 2500, _state.CancelToken);
            s = _desktop.Capture();
            hit = FirstMatch(s, labels);
            if (hit != null) return hit;
            string print = ScreenBrief.Fingerprint(s);
            if (print == lastPrint) break;
            lastPrint = print;
        }
        return null;
    }

    private static TextItem? UniqueMatch(Snapshot s, IReadOnlyList<string> labels)
    {
        foreach (string label in labels)
        {
            List<TextItem> matches = ScreenBrief.ExactMatches(s.Items, label);
            if (matches.Count > 1) throw new Stop("ambiguousLabel");
            if (matches.Count == 1) return matches[0];
        }
        return null;
    }

    private static TextItem? FirstMatch(Snapshot s, IReadOnlyList<string> labels)
    {
        foreach (string label in labels)
        {
            List<TextItem> matches = ScreenBrief.ExactMatches(s.Items, label);
            if (matches.Count > 0) return matches[0];
        }
        return null;
    }
}
