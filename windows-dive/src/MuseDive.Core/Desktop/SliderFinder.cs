namespace MuseDive.Core;

/// <summary>One raw screen frame, BGRA bytes, origin in screen pixels.</summary>
public sealed record PixelFrame(byte[] Bgra, int Width, int Height, int OriginX, int OriginY)
{
    public (int R, int G, int B) At(int x, int y)
    {
        int o = (y * Width + x) * 4;
        return (Bgra[o + 2], Bgra[o + 1], Bgra[o]);
    }
}

/// <summary>
/// Image-based slider detection: a long thin track (one colour, or a filled
/// colour meeting an unfilled colour) plus a compact handle blob centred on
/// the track row. Pure pixel logic over a <see cref="PixelFrame"/>, so it is
/// unit-tested on synthetic frames; the Windows app supplies the real one.
///
/// Accuracy guards, because a wrong press on a video surface pauses it:
/// a track without a handle (progress bar, separator, scrollbar thumb) is
/// rejected, two similarly strong candidates are reported ambiguous instead
/// of guessed between, and callers re-detect on a fresh frame immediately
/// before pressing and verify the handle position after the drag.
/// </summary>
public static class SliderFinder
{
    public sealed record Slider(
        bool Vertical, int TrackStart, int TrackEnd, int TrackCross,
        int HandleAlong, int HandleCross, double Score)
    {
        public int HandleX => Vertical ? HandleCross : HandleAlong;
        public int HandleY => Vertical ? HandleAlong : HandleCross;
        public int StartX => Vertical ? TrackCross : TrackStart;
        public int StartY => Vertical ? TrackStart : TrackCross;
        public int EndX => Vertical ? TrackCross : TrackEnd;
        public int EndY => Vertical ? TrackEnd : TrackCross;
        public double Fraction => TrackEnd <= TrackStart ? 0
            : Math.Clamp((double)(HandleAlong - TrackStart) / (TrackEnd - TrackStart), 0, 1);
        public (int X, int Y) Target(double fraction)
        {
            int along = TrackStart + (int)Math.Round(
                Math.Clamp(fraction, 0, 1) * (TrackEnd - TrackStart));
            return Vertical ? (TrackCross, along) : (along, TrackCross);
        }
    }

    public sealed record Result(Slider? Best, bool Ambiguous, int Candidates);

    /// <param name="region">Screen-pixel search box, or null for the whole frame.
    /// An explicit region also lifts the full-width-track rejection (a slider
    /// may legitimately fill a narrow menu the caller pointed at).</param>
    public static Result Find(PixelFrame frame, (int X, int Y, int W, int H)? region = null)
    {
        var all = new List<Slider>();
        all.AddRange(FindAxis(frame, region, vertical: false));
        all.AddRange(FindAxis(frame, region, vertical: true));
        all.Sort((a, b) => b.Score.CompareTo(a.Score));
        var kept = new List<Slider>();
        foreach (Slider s in all)
        {
            bool dup = kept.Any(k => k.Vertical == s.Vertical
                && Math.Abs(k.TrackCross - s.TrackCross) <= 14
                && Overlap(k.TrackStart, k.TrackEnd, s.TrackStart, s.TrackEnd)
                    > 0.5 * Math.Min(k.TrackEnd - k.TrackStart, s.TrackEnd - s.TrackStart));
            if (!dup) kept.Add(s);
        }
        if (kept.Count == 0) return new Result(null, false, 0);
        bool ambiguous = kept.Count > 1 && kept[1].Score >= 0.88 * kept[0].Score;
        return new Result(ambiguous ? null : kept[0], ambiguous, kept.Count);
    }

    private static int Overlap(int a0, int a1, int b0, int b1) =>
        Math.Max(0, Math.Min(a1, b1) - Math.Max(a0, b0));

    private static double Diff((int R, int G, int B) a, (int R, int G, int B) b) =>
        Math.Sqrt((a.R - b.R) * (a.R - b.R) + (a.G - b.G) * (a.G - b.G)
            + (a.B - b.B) * (a.B - b.B));

    private sealed record Run(int Cross, int Start, int End, (int R, int G, int B) Color);

    private static List<Slider> FindAxis(
        PixelFrame frame, (int X, int Y, int W, int H)? region, bool vertical)
    {
        // Work in (along, cross) frame-local coordinates; vertical transposes.
        int alongMax = vertical ? frame.Height : frame.Width;
        int crossMax = vertical ? frame.Width : frame.Height;
        int a0 = 0, c0 = 0, a1 = alongMax, c1 = crossMax;
        if (region is { } r)
        {
            int rx = r.X - frame.OriginX, ry = r.Y - frame.OriginY;
            a0 = Math.Clamp(vertical ? ry : rx, 0, alongMax);
            c0 = Math.Clamp(vertical ? rx : ry, 0, crossMax);
            a1 = Math.Clamp(a0 + (vertical ? r.H : r.W), 0, alongMax);
            c1 = Math.Clamp(c0 + (vertical ? r.W : r.H), 0, crossMax);
        }
        (int R, int G, int B) Px(int along, int cross) =>
            vertical ? frame.At(cross, along) : frame.At(along, cross);

        // Long near-uniform runs per cross line: track segments. A filled +
        // unfilled track is two runs on the same lines meeting at the handle.
        var runs = new List<Run>();
        for (int cross = c0; cross < c1; cross++)
        {
            int start = a0;
            var prev = Px(a0, cross);
            long sumR = prev.R, sumG = prev.G, sumB = prev.B;
            for (int along = a0 + 1; along <= a1; along++)
            {
                bool cont = false;
                if (along < a1)
                {
                    var px = Px(along, cross);
                    int n = along - start;
                    var mean = ((int)(sumR / n), (int)(sumG / n), (int)(sumB / n));
                    cont = Diff(px, prev) <= 22 && Diff(px, mean) <= 44;
                    if (cont)
                    {
                        sumR += px.R; sumG += px.G; sumB += px.B; prev = px;
                    }
                }
                if (!cont)
                {
                    int n = along - start;
                    if (n >= 56)
                        runs.Add(new Run(cross, start, along - 1,
                            ((int)(sumR / n), (int)(sumG / n), (int)(sumB / n))));
                    if (along < a1)
                    {
                        start = along;
                        prev = Px(along, cross);
                        sumR = prev.R; sumG = prev.G; sumB = prev.B;
                    }
                }
            }
        }

        // Keep only thin runs: a track segment ends within a few pixels
        // above/below, while background/text-row runs continue vertically.
        // Without this, background bands absorb the track runs.
        runs = runs.Where(run =>
        {
            int changed = 0, total = 0;
            foreach (double f in new[] { 0.2, 0.35, 0.5, 0.65, 0.8 })
            {
                int along = run.Start + (int)((run.End - run.Start) * f);
                foreach (int side in new[] { run.Cross - 6, run.Cross + 6 })
                {
                    if (side < c0 || side >= c1) continue;
                    total++;
                    if (Diff(Px(along, side), run.Color) > 40) changed++;
                }
            }
            return total == 0 || changed >= 0.6 * total;
        }).ToList();

        // Group runs into track bands: adjacent cross lines, overlapping or
        // handle-gap-separated along ranges.
        var bands = new List<List<Run>>();
        foreach (Run run in runs.OrderBy(r => r.Cross).ThenBy(r => r.Start))
        {
            List<Run>? band = bands.LastOrDefault(b =>
                run.Cross - b.Max(r => r.Cross) <= 1
                && run.Start - b.Max(r => r.End) <= 48
                && b.Min(r => r.Start) - run.End <= 48);
            if (band == null) bands.Add(band = new List<Run>());
            band.Add(run);
        }

        var found = new List<Slider>();
        foreach (List<Run> band in bands)
        {
            int crossLo = band.Min(r => r.Cross), crossHi = band.Max(r => r.Cross);
            int thickness = crossHi - crossLo + 1;
            if (thickness is < 2 or > 10) continue;
            int start = band.Min(r => r.Start), end = band.Max(r => r.End);
            int length = end - start + 1;
            if (length < 80) continue;
            if (region == null && length > 0.95 * (a1 - a0)) continue;
            int crossCentre = (crossLo + crossHi) / 2;
            // The band must be a track, not a slice of a big uniform area:
            // just above/below it (away from the handle zone) the colour
            // must mostly change.
            var colors = band.Select(r => r.Color).Distinct().ToList();
            if (!Isolated(Px, start, end, crossCentre, thickness, colors, c0, c1))
                continue;
            (int handleAlong, int handleCross, double handleScore)? handle =
                FindHandle(Px, start, end, crossCentre, colors, a0, a1, c0, c1);
            if (handle == null) continue;
            // Handle parked at an extreme covers the track end: the visible
            // track stops at the handle edge, so extend the end to the
            // handle centre (fraction 0/1 must stay reachable/verifiable).
            if (handle.Value.handleAlong < start) start = handle.Value.handleAlong;
            if (handle.Value.handleAlong > end) end = handle.Value.handleAlong;
            double score = Math.Min(length / 300.0, 1) * 30
                + handle.Value.handleScore
                + (thickness is >= 3 and <= 6 ? 15 : thickness is 2 or 7 or 8 ? 8 : 3);
            int originAlong = vertical ? frame.OriginY : frame.OriginX;
            int originCross = vertical ? frame.OriginX : frame.OriginY;
            found.Add(new Slider(vertical,
                start + originAlong, end + originAlong, crossCentre + originCross,
                handle.Value.handleAlong + originAlong,
                handle.Value.handleCross + originCross, score));
        }
        return found;
    }

    private static bool Isolated(
        Func<int, int, (int R, int G, int B)> px,
        int start, int end, int crossCentre, int thickness,
        List<(int R, int G, int B)> colors, int c0, int c1)
    {
        int offset = thickness / 2 + 5;
        int changed = 0, total = 0;
        foreach (int side in new[] { crossCentre - offset, crossCentre + offset })
        {
            if (side < c0 || side >= c1) continue;
            for (int along = start + 8; along <= end - 8; along += 16)
            {
                total++;
                if (colors.Min(c => Diff(px(along, side), c)) > 40) changed++;
            }
        }
        return total == 0 || changed >= 0.6 * total;
    }

    /// <summary>Compact blob contrasting every track colour, centred on the
    /// track line. Returns its centroid and a 0..40 quality score.</summary>
    private static (int, int, double)? FindHandle(
        Func<int, int, (int R, int G, int B)> px,
        int start, int end, int crossCentre,
        List<(int R, int G, int B)> colors, int a0, int a1, int c0, int c1)
    {
        int boxA0 = Math.Max(a0, start - 22), boxA1 = Math.Min(a1 - 1, end + 22);
        int boxC0 = Math.Max(c0, crossCentre - 20), boxC1 = Math.Min(c1 - 1, crossCentre + 20);
        int w = boxA1 - boxA0 + 1, h = boxC1 - boxC0 + 1;
        if (w < 8 || h < 10) return null;
        // Background colours just above/below the track. The handle must
        // contrast the track AND the background: background alone also
        // contrasts the track, and masking on track contrast only merges
        // the handle into one giant background component.
        var bgColors = new List<(int R, int G, int B)>();
        foreach (int side in new[] { crossCentre - 14, crossCentre + 14 })
        {
            if (side < c0 || side >= c1) continue;
            for (int along = start + 10; along <= end - 10; along += 24)
                bgColors.Add(px(along, side));
        }
        var mask = new bool[w * h];
        for (int c = 0; c < h; c++)
            for (int a = 0; a < w; a++)
            {
                var pixel = px(boxA0 + a, boxC0 + c);
                mask[c * w + a] =
                    colors.Min(col => Diff(pixel, col)) > 55
                    && (bgColors.Count == 0
                        || bgColors.Min(col => Diff(pixel, col)) > 50);
            }

        (int, int, double)? best = null;
        var seen = new bool[w * h];
        var queue = new Queue<int>();
        for (int i = 0; i < mask.Length; i++)
        {
            if (!mask[i] || seen[i]) continue;
            int minA = w, maxA = 0, minC = h, maxC = 0, area = 0;
            long sumA = 0, sumC = 0;
            double contrast = 0;
            queue.Enqueue(i);
            seen[i] = true;
            while (queue.Count > 0)
            {
                int cur = queue.Dequeue();
                int a = cur % w, c = cur / w;
                area++; sumA += a; sumC += c;
                minA = Math.Min(minA, a); maxA = Math.Max(maxA, a);
                minC = Math.Min(minC, c); maxC = Math.Max(maxC, c);
                contrast += colors.Min(col =>
                    Diff(px(boxA0 + a, boxC0 + c), col));
                foreach ((int da, int dc) in new[] { (1, 0), (-1, 0), (0, 1), (0, -1) })
                {
                    int na = a + da, nc = c + dc;
                    if (na < 0 || nc < 0 || na >= w || nc >= h) continue;
                    int ni = nc * w + na;
                    if (mask[ni] && !seen[ni]) { seen[ni] = true; queue.Enqueue(ni); }
                }
            }
            int bw = maxA - minA + 1, bh = maxC - minC + 1;
            double fill = (double)area / (bw * bh);
            int centroidA = boxA0 + (int)Math.Round((double)sumA / area);
            int centroidC = boxC0 + (int)Math.Round((double)sumC / area);
            bool shape = bw is >= 8 and <= 44 && bh is >= 10 and <= 44
                && fill >= 0.45
                && boxC0 + minC <= crossCentre && boxC0 + maxC >= crossCentre
                && Math.Abs(centroidC - crossCentre) <= 9
                && centroidA >= start - 16 && centroidA <= end + 16
                && minC > 0 && maxC < h - 1;   // not text bleeding in from outside
            if (!shape) continue;
            double score = Math.Min(contrast / area / 200.0, 1) * 25 + fill * 15;
            if (best == null || score > best.Value.Item3)
                best = (centroidA, centroidC, score);
        }
        return best;
    }
}

/// <summary>
/// Drags a detected slider handle to a target fraction and verifies the
/// result. Never presses on a guess: no/ambiguous detection, or a track
/// that moved between the two pre-press frames, means no input at all.
/// The press lands on the handle centre from a fresh frame, the drag stays
/// on the track line, and success requires the re-detected handle (or an
/// expected label, e.g. "1.5x") to confirm the new position.
/// </summary>
public static class SliderControl
{
    public sealed record Outcome(
        bool Ok, string Reason, SliderFinder.Slider? Before,
        SliderFinder.Slider? After, bool Verified, string Detail);

    public static Outcome Execute(
        IDesktop desktop, IAppState state, double fraction,
        (int X, int Y, int W, int H)? region = null,
        IReadOnlyList<string>? expectLabels = null)
    {
        fraction = Math.Clamp(fraction, 0, 1);
        SliderFinder.Result first = SliderFinder.Find(desktop.CaptureFrame(), region);
        if (first.Best == null)
            return new Outcome(false,
                first.Ambiguous ? "sliderAmbiguous" : "sliderNotFound",
                null, null, false,
                first.Ambiguous
                    ? first.Candidates + " sliders look alike; narrow with near_label/region"
                    : "no track+handle found; nothing was pressed");
        SliderFinder.Slider slider = first.Best;

        // Fresh frame immediately before pressing: a stale handle position
        // is how a seek/speed drag lands on the video and pauses it.
        var nearTrack = (
            Math.Min(slider.StartX, slider.EndX) - 30,
            Math.Min(slider.StartY, slider.EndY) - 40,
            Math.Abs(slider.EndX - slider.StartX) + 60,
            Math.Abs(slider.EndY - slider.StartY) + 80);
        SliderFinder.Result fresh = SliderFinder.Find(desktop.CaptureFrame(), nearTrack);
        if (fresh.Best == null)
            return new Outcome(false, "sliderMoved", slider, null, false,
                "slider vanished or changed before the press; nothing was pressed");
        SliderFinder.Slider now = fresh.Best;
        if (now.Vertical != slider.Vertical
            || Math.Abs(now.TrackCross - slider.TrackCross) > 6
            || Math.Abs(now.TrackStart - slider.TrackStart) > 10
            || Math.Abs(now.TrackEnd - slider.TrackEnd) > 10)
            return new Outcome(false, "sliderMoved", slider, now, false,
                "track moved between frames; nothing was pressed");

        (int targetX, int targetY) = now.Target(fraction);
        desktop.Hover(now.HandleX, now.HandleY, 150);
        desktop.DragSlow(now.HandleX, now.HandleY, targetX, targetY);
        desktop.WaitQuiet(150, 1500, state.CancelToken);

        SliderFinder.Result after = SliderFinder.Find(desktop.CaptureFrame(), nearTrack);
        SliderFinder.Slider? afterSlider = after.Best;
        double tolerance = Math.Max(0.04,
            8.0 / Math.Max(1, now.TrackEnd - now.TrackStart));
        bool handleVerified = afterSlider != null
            && Math.Abs(afterSlider.Fraction - fraction) <= tolerance;
        bool labelVerified = false;
        if (!handleVerified && expectLabels is { Count: > 0 })
        {
            Snapshot s = desktop.Capture();
            labelVerified = expectLabels.Any(label =>
                ScreenBrief.ExactMatches(s.Items, label).Count > 0
                || ScreenBrief.LabelMatches(s.Items, label).Count > 0);
        }
        bool verified = handleVerified || labelVerified;
        return new Outcome(verified,
            verified ? "ok" : "sliderNotVerified",
            now, afterSlider, verified,
            verified
                ? (handleVerified ? "handle re-detected at target" : "expected label showing")
                : "drag sent but the new handle position could not be confirmed; "
                    + "look before retrying (a retry press could pause playback)");
    }
}
