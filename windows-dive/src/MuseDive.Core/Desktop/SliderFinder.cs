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
    public static Result Find(PixelFrame frame, (int X, int Y, int W, int H)? region = null,
        (int X, int Y)? anchor = null)
    {
        var all = new List<Slider>();
        all.AddRange(FindAxis(frame, region, vertical: false));
        all.AddRange(FindAxis(frame, region, vertical: true));
        // With an anchor (the NEAR label, e.g. a "1.0x" speed button), a
        // candidate whose track sits by the anchor outranks a longer
        // look-alike elsewhere in the box (seek bar, video content).
        double Rank(Slider s)
        {
            if (anchor is not { } a) return s.Score;
            int cx = Math.Clamp(a.X, Math.Min(s.StartX, s.EndX), Math.Max(s.StartX, s.EndX));
            int cy = Math.Clamp(a.Y, Math.Min(s.StartY, s.EndY), Math.Max(s.StartY, s.EndY));
            // Vertical distance weighs more: the wanted track sits on or
            // near the label's row (Netflix speed track is left of the
            // 1.0x label at the same y), while the seek bar runs parallel
            // a row above and must not outrank it.
            double dx = a.X - cx, dy = 2.5 * (a.Y - cy);
            double dist = Math.Sqrt(dx * dx + dy * dy);
            return Math.Max(1, s.Score - Math.Min(55, dist / 6.0));
        }
        all.Sort((a, b) => Rank(b).CompareTo(Rank(a)));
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
        bool ambiguous = kept.Count > 1 && Rank(kept[1]) >= 0.88 * Rank(kept[0]);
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
                    cont = Diff(px, prev) <= 30 && Diff(px, mean) <= 60;   // translucent track over video drifts
                    if (cont)
                    {
                        sumR += px.R; sumG += px.G; sumB += px.B; prev = px;
                    }
                }
                if (!cont)
                {
                    int n = along - start;
                    if (n >= 44)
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
                    if (Diff(Px(along, side), run.Color) > 32) changed++;
                }
            }
            return total == 0 || changed >= 0.5 * total;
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
            // Core track lines span (nearly) the whole track. Handle-only
            // lines join the band when the handle shares the filled-track
            // colour (Netflix white-on-white): their runs cover only the
            // filled side, so band thickness = handle diameter and the
            // old >10 rejection threw the whole slider away. Derive
            // thickness/start/end/colours from the core lines instead.
            var byCross = band.GroupBy(r => r.Cross)
                .Select(g => (Cross: g.Key, Runs: g.ToList(),
                    Span: g.Max(r => r.End) - g.Min(r => r.Start) + 1))
                .OrderBy(g => g.Cross).ToList();
            int maxSpan = byCross.Max(g => g.Span);
            var coreSeed = byCross.OrderByDescending(g => g.Span)
                .ThenBy(g => Math.Abs(g.Cross - (byCross[0].Cross + byCross[^1].Cross) / 2))
                .First();
            int seedIdx = byCross.IndexOf(coreSeed);
            int loIdx = seedIdx, hiIdx = seedIdx;
            while (loIdx > 0 && byCross[loIdx - 1].Cross == byCross[loIdx].Cross - 1
                && byCross[loIdx - 1].Span >= 0.85 * maxSpan) loIdx--;
            while (hiIdx < byCross.Count - 1
                && byCross[hiIdx + 1].Cross == byCross[hiIdx].Cross + 1
                && byCross[hiIdx + 1].Span >= 0.85 * maxSpan) hiIdx++;
            var coreRuns = byCross.Skip(loIdx).Take(hiIdx - loIdx + 1)
                .SelectMany(g => g.Runs).ToList();
            int crossLo = byCross[loIdx].Cross, crossHi = byCross[hiIdx].Cross;
            int thickness = crossHi - crossLo + 1;
            if (thickness is < 2 or > 12) continue;
            int start = coreRuns.Min(r => r.Start), end = coreRuns.Max(r => r.End);
            int length = end - start + 1;
            if (length < 80) continue;
            if (region == null && length > 0.95 * (a1 - a0)) continue;
            // A track touching BOTH edges of the search box is a longer bar
            // clipped by the box (video seek/progress bar), not the menu
            // slider the caller pointed at; pressing its "handle" seeks.
            if (region != null && start <= a0 + 2 && end >= a1 - 3) continue;
            // One segment of a clipped long bar (filled or unfilled half
            // of a seek bar, thumb at the join) touches one box edge and
            // spans most of the box; a menu slider inside the box does not.
            if (region != null && (start <= a0 + 2 || end >= a1 - 3)
                && length > 0.7 * (a1 - a0)) continue;
            int crossCentre = (crossLo + crossHi) / 2;
            // The band must be a track, not a slice of a big uniform area:
            // just above/below it (away from the handle zone) the colour
            // must mostly change.
            var colors = coreRuns.Where(r => r.End - r.Start + 1 >= 40)
                .Select(r => r.Color).Distinct().ToList();
            if (colors.Count == 0) continue;
            if (!Isolated(Px, start, end, crossCentre, thickness, colors, c0, c1))
                continue;
            (int handleAlong, int handleCross, double handleScore)? handle =
                FindHandle(Px, start, end, crossCentre, thickness, colors, a0, a1, c0, c1);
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
                if (colors.Min(c => Diff(px(along, side), c)) > 32) changed++;
            }
        }
        return total == 0 || changed >= 0.5 * total;
    }

    /// <summary>Compact blob contrasting every track colour, centred on the
    /// track line. Returns its centroid and a 0..40 quality score.</summary>
    private static (int, int, double)? FindHandle(
        Func<int, int, (int R, int G, int B)> px,
        int start, int end, int crossCentre, int thickness,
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
        // Median background, not min over samples: one bright video patch
        // among the samples used to veto every white handle pixel.
        (int R, int G, int B)? bgMedian = bgColors.Count == 0 ? null : (
            bgColors.Select(c => c.R).OrderBy(v => v).ElementAt(bgColors.Count / 2),
            bgColors.Select(c => c.G).OrderBy(v => v).ElementAt(bgColors.Count / 2),
            bgColors.Select(c => c.B).OrderBy(v => v).ElementAt(bgColors.Count / 2));
        var mask = new bool[w * h];
        for (int c = 0; c < h; c++)
            for (int a = 0; a < w; a++)
            {
                var pixel = px(boxA0 + a, boxC0 + c);
                mask[c * w + a] =
                    colors.Min(col => Diff(pixel, col)) > 55
                    && (bgMedian == null || Diff(pixel, bgMedian.Value) > 50);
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
        // White-on-white handle (same colour as the filled track) never
        // enters the contrast mask. It still shows as a column-height
        // bulge: track-coloured pixels extend well above/below the track
        // band only where the handle sits.
        return best ?? FindHandleBulge(px, start, end, crossCentre, thickness,
            colors, a0, a1, c0, c1);
    }

    private static (int, int, double)? FindHandleBulge(
        Func<int, int, (int R, int G, int B)> px,
        int start, int end, int crossCentre, int thickness,
        List<(int R, int G, int B)> colors, int a0, int a1, int c0, int c1)
    {
        int boxC0 = Math.Max(c0, crossCentre - 28);
        int boxC1 = Math.Min(c1 - 1, crossCentre + 28);
        int need = Math.Max(14, thickness + 8);
        (int, int, double)? best = null;
        int groupStart = -1;
        double weightSum = 0, alongSum = 0, crossSum = 0;
        int peak = 0;
        void Flush(int groupEnd)
        {
            if (groupStart < 0) return;
            int width = groupEnd - groupStart + 1;
            if (width is >= 6 and <= 48 && weightSum > 0)
            {
                int centroidA = (int)Math.Round(alongSum / weightSum);
                int centroidC = (int)Math.Round(crossSum / weightSum);
                if (centroidA >= start - 16 && centroidA <= end + 16
                    && Math.Abs(centroidC - crossCentre) <= 9)
                {
                    double score = Math.Min(peak / 28.0, 1) * 25 + 12;
                    if (best == null || score > best.Value.Item3)
                        best = (centroidA, centroidC, score);
                }
            }
            groupStart = -1; weightSum = 0; alongSum = 0; crossSum = 0; peak = 0;
        }
        for (int along = Math.Max(a0, start - 22); along <= Math.Min(a1 - 1, end + 22); along++)
        {
            // Contiguous track-coloured run containing the track centre.
            bool TrackColoured(int cross) =>
                colors.Min(col => Diff(px(along, cross), col)) <= 60;
            int top = crossCentre, bottom = crossCentre;
            if (TrackColoured(crossCentre))
            {
                while (top > boxC0 && TrackColoured(top - 1)) top--;
                while (bottom < boxC1 && TrackColoured(bottom + 1)) bottom++;
            }
            int height = TrackColoured(crossCentre) ? bottom - top + 1 : 0;
            bool bulge = height >= need
                && top <= crossCentre - thickness / 2 - 4
                && bottom >= crossCentre + thickness / 2 + 4
                && top > boxC0 && bottom < boxC1;
            if (bulge)
            {
                if (groupStart < 0) groupStart = along;
                double weight = height - thickness;
                weightSum += weight;
                alongSum += weight * along;
                crossSum += weight * (top + bottom) / 2.0;
                peak = Math.Max(peak, height);
            }
            else Flush(along - 1);
        }
        Flush(Math.Min(a1 - 1, end + 22));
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
        SliderFinder.Slider? After, bool Verified, string Detail,
        int Attempts = 1, int Candidates = 0);

    /// <summary>Search box around a NEAR label (e.g. a "1.0x" speed
    /// button). Real-device Netflix: the speed track sits LEFT of the
    /// label on the same row (manual drag there changed 2.0x/1.2x/1.5x);
    /// other panels open above the button. So the box reaches far left
    /// on the label's row, moderately up, and a little right/below.
    /// The old box (70px up, extending right) missed the track entirely
    /// and the detector latched onto moving video content instead.</summary>
    public static (int X, int Y, int W, int H) RegionNear(int x, int y) =>
        (x - 700, y - 220, 1100, 310);

    private static string Describe(SliderFinder.Slider s) =>
        "track (" + s.StartX + "," + s.StartY + ")-(" + s.EndX + "," + s.EndY
        + ") handle (" + s.HandleX + "," + s.HandleY + ") frac="
        + s.Fraction.ToString("0.00", System.Globalization.CultureInfo.InvariantCulture)
        + " score=" + s.Score.ToString("0", System.Globalization.CultureInfo.InvariantCulture);

    /// <summary>"1.5x" -> 1.5; anything else -> null.</summary>
    public static double? SpeedValue(string? label)
    {
        if (label == null) return null;
        string t = label.Trim().TrimEnd('x', 'X');
        return double.TryParse(t, System.Globalization.NumberStyles.Float,
            System.Globalization.CultureInfo.InvariantCulture, out double v)
            && v is > 0 and <= 4 ? v : null;
    }

    // Measured Netflix geometry (2026-12-30, 3840x2160, Brave fullscreen):
    // speed label centre (3324,2090); track on the same row left of the
    // label; clicking (3195,2090) set 1.5x; manual drags put 0.5x at
    // x=3045 and 2.0x at x=3270 (150px per 1.0 speed). So the click
    // target for speed v is anchorX + (-354 + 150*v) * scale, scale from
    // frame height (fullscreen player). Used ONLY as a fallback when
    // image detection finds nothing, and only with image evidence that a
    // track line really runs along the estimated row plus a mandatory
    // EXPECT label verification after the single click. A wrong guess
    // here clicks the video surface and pauses it, hence the guards.
    private static Outcome? TrackClickFallback(
        IDesktop desktop, IAppState state, double fraction,
        IReadOnlyList<string> expectLabels, (int X, int Y) anchor,
        int attempts, int candidates, out string diagnostic)
    {
        diagnostic = "";
        double? expectValue = expectLabels.Select(SpeedValue)
            .FirstOrDefault(v => v != null);
        // Fraction maps onto the measured 0.5..2.0 range; an EXPECT speed
        // label governs when present (SLIDE 1 EXPECT 1.5x means 1.5x,
        // not the 2.0x track end).
        double value = expectValue ?? 0.5 + 1.5 * fraction;
        PixelFrame frame = desktop.CaptureFrame();
        double scale = Math.Clamp(frame.Height / 2160.0, 0.4, 1.5);
        int trackStartX = anchor.X + (int)Math.Round(-279 * scale);
        int trackEndX = anchor.X + (int)Math.Round(-54 * scale);
        int targetX = anchor.X + (int)Math.Round((-354 + 150 * value) * scale);
        int targetY = anchor.Y;
        int fx = targetX - frame.OriginX;
        if (fx < 0 || fx >= frame.Width)
        {
            diagnostic = "fallback target x=" + targetX + " outside frame";
            return null;
        }
        // Line evidence: along the estimated track row, pixels must
        // contrast the rows just above/below for most of the segment.
        // No line (panel closed, geometry wrong) -> no click at all.
        // The anchor is the label centre from OCR/UIA, which can sit a
        // few pixels off the track centre, so probe nearby rows and
        // click the row with the strongest evidence (same threshold).
        int off = Math.Max(10, (int)Math.Round(16 * scale));
        int rowStep = Math.Max(2, (int)Math.Round(4 * scale));
        int rowRange = Math.Max(6, (int)Math.Round(14 * scale));
        int hit = 0, total = 0;
        double bestRowScore = -1;
        for (int dy = -rowRange; dy <= rowRange; dy += rowStep)
        {
            int fy = anchor.Y + dy - frame.OriginY;
            if (fy - off < 0 || fy + off >= frame.Height) continue;
            int rowHit = 0, rowTotal = 0;
            for (int x = trackStartX; x <= trackEndX; x += 4)
            {
                int lx = x - frame.OriginX;
                if (lx < 0 || lx >= frame.Width) continue;
                rowTotal++;
                var on = frame.At(lx, fy);
                double dUp = Diff(on, frame.At(lx, fy - off));
                double dDown = Diff(on, frame.At(lx, fy + off));
                // Translucent unfilled track over bright video can sit
                // close to one side's colour; the filled white part
                // contrasts both. Count strong-one-side too, the 55%
                // segment requirement still guards the click.
                if ((dUp > 28 && dDown > 28)
                    || (dUp > 70 && dDown > 14)
                    || (dDown > 70 && dUp > 14)) rowHit++;
            }
            // Equal evidence: prefer the row nearest the anchor (track
            // centre, not its top edge, which a click could miss).
            double rowScore = rowTotal >= 10
                ? (double)rowHit / rowTotal - Math.Abs(dy) * 0.002 : -1;
            if (rowScore > bestRowScore)
            {
                bestRowScore = rowScore;
                hit = rowHit; total = rowTotal; targetY = anchor.Y + dy;
            }
        }
        if (total < 10 || hit < 0.55 * total)
        {
            diagnostic = "fallback line evidence " + hit + "/" + total
                + " at estimated track row y~" + anchor.Y
                + " (need >=55%); nothing was pressed";
            return null;
        }
        desktop.Hover(targetX, targetY, 120);
        desktop.Click(targetX, targetY, "left", false, 0);
        desktop.WaitQuiet(120, 700, state.CancelToken);
        desktop.Hover(targetX, targetY, 60);   // keep controls awake to read
        Snapshot snap = desktop.Capture();
        bool verified = expectLabels.Any(label =>
            ScreenBrief.ExactMatches(snap.Items, label).Count > 0
            || ScreenBrief.LabelMatches(snap.Items, label).Count > 0);
        return new Outcome(verified,
            verified ? "ok" : "sliderFallbackNotVerified",
            null, null, verified,
            "detection found no slider; clicked estimated track point ("
                + targetX + "," + targetY + ") for "
                + value.ToString("0.00", System.Globalization.CultureInfo.InvariantCulture)
                + "x (line evidence " + hit + "/" + total + ")"
                + (verified ? "; expected label showing"
                    : "; expected label NOT showing, look before retrying"),
            attempts, candidates);
    }

    private static double Diff((int R, int G, int B) a, (int R, int G, int B) b) =>
        Math.Sqrt((a.R - b.R) * (a.R - b.R) + (a.G - b.G) * (a.G - b.G)
            + (a.B - b.B) * (a.B - b.B));

    public static Outcome Execute(
        IDesktop desktop, IAppState state, double fraction,
        (int X, int Y, int W, int H)? region = null,
        IReadOnlyList<string>? expectLabels = null,
        (int X, int Y)? anchor = null)
    {
        fraction = Math.Clamp(fraction, 0, 1);
        // A popup panel animates open and video content moves: the first
        // candidate may vanish or shift before the press. That used to end
        // the step as sliderMoved with nothing pressed. Now re-search
        // until a candidate is stable across two frames, bounded; the
        // anchor is re-hovered meanwhile so auto-hiding player controls
        // (Netflix hides them ~3s after the last mouse move) stay up.
        long startTick = Environment.TickCount64;
        // With an anchor+EXPECT the track-click fallback needs a
        // sustained not-found window after any transient ambiguity /
        // panel animation, so allow a longer search (keep-alive
        // hovers below stop the player controls auto-hiding).
        long deadline = startTick
            + (anchor != null && expectLabels is { Count: > 0 } ? 4500 : 3000);
        long notFoundSince = -1;
        int panelToggles = 0;
        string fallbackDiagnostic = "";
        long lastKeepAlive = Environment.TickCount64;
        int attempts = 0;
        string lastReason = "sliderNotFound";
        string lastDetail = "no track+handle found; nothing was pressed";
        SliderFinder.Slider? lastSeen = null;
        int lastCandidates = 0;
        SliderFinder.Slider? now = null;
        (int X, int Y, int W, int H) nearTrack = default;
        while (true)
        {
            attempts++;
            SliderFinder.Result first =
                SliderFinder.Find(desktop.CaptureFrame(), region, anchor);
            lastCandidates = first.Candidates;
            if (first.Best == null)
            {
                // Continuous not-found window for the fallback guard:
                // a transient ambiguous frame (seek bar / video content
                // look-alike during panel animation) used to latch a
                // permanent veto and the fallback was never reached,
                // ending as sliderNotFound. What matters for safety
                // is no ambiguity/candidate at click time.
                if (first.Ambiguous) notFoundSince = -1;
                else if (notFoundSince < 0)
                    notFoundSince = Environment.TickCount64;
                lastReason = first.Ambiguous ? "sliderAmbiguous" : "sliderNotFound";
                lastDetail = first.Ambiguous
                    ? first.Candidates + " sliders look alike; narrow with near_label/region"
                    : "no track+handle found; nothing was pressed";
            }
            else
            {
                SliderFinder.Slider slider = first.Best;
                lastSeen = slider;
                notFoundSince = -1;
                // Fresh frame immediately before pressing: a stale handle
                // position is how a seek/speed drag lands on the video
                // and pauses it.
                nearTrack = (
                    Math.Min(slider.StartX, slider.EndX) - 30,
                    Math.Min(slider.StartY, slider.EndY) - 40,
                    Math.Abs(slider.EndX - slider.StartX) + 60,
                    Math.Abs(slider.EndY - slider.StartY) + 80);
                SliderFinder.Result fresh =
                    SliderFinder.Find(desktop.CaptureFrame(), nearTrack, anchor);
                if (fresh.Best == null)
                {
                    lastReason = "sliderMoved";
                    lastDetail = "candidate vanished before the press: "
                        + Describe(slider) + "; nothing was pressed";
                }
                else if (fresh.Best.Vertical != slider.Vertical
                    || Math.Abs(fresh.Best.TrackCross - slider.TrackCross) > 6
                    || Math.Abs(fresh.Best.TrackStart - slider.TrackStart) > 10
                    || Math.Abs(fresh.Best.TrackEnd - slider.TrackEnd) > 10)
                {
                    lastReason = "sliderMoved";
                    lastDetail = "track moved between frames: "
                        + Describe(slider) + " -> " + Describe(fresh.Best)
                        + "; nothing was pressed";
                    lastSeen = fresh.Best;
                }
                else
                {
                    now = fresh.Best;
                    break;
                }
            }
            // Fallback click on the estimated track point: only when
            // detection has found nothing for a sustained ~0.9s window
            // (never while ambiguity/a candidate is present, where a
            // look-alike could be the seek bar), an anchor and a
            // mandatory EXPECT verification exist. Line evidence
            // inside decides the click; its diagnostic is kept so a
            // sliderNotFound result says whether the fallback was
            // reached and why it did not click.
            if (lastReason == "sliderNotFound" && notFoundSince >= 0
                && anchor is { } anchorPoint
                && expectLabels is { Count: > 0 }
                && Environment.TickCount64 - notFoundSince >= 900
                && !state.CancelToken.IsCancellationRequested)
            {
                if (TrackClickFallback(desktop, state, fraction,
                        expectLabels, anchorPoint, attempts, lastCandidates,
                        out string diagnostic) is { } fallback)
                    return fallback;
                fallbackDiagnostic = diagnostic;
                // Panel-toggle retry: the speed button TOGGLES its panel.
                // A plan like "...SLIDE down; SEE; TAP 1.0x; SLIDE up..."
                // taps the button while the panel is still open from the
                // first SLIDE, closing it, so the second SLIDE finds no
                // track and no line evidence (real-device v0.1.16:
                // 1.5x->1.0x ok, 1.0x->1.5x sliderNotFound; same after a
                // manual track click then TAP). Clicking the anchor
                // (the speed button itself, never the video surface)
                // flips the panel; one of the two states is open, so
                // allow up to two toggles and re-search after each.
                if (panelToggles < 2
                    && diagnostic.Contains("line evidence"))
                {
                    panelToggles++;
                    desktop.Click(anchorPoint.X, anchorPoint.Y, "left", false, 0);
                    desktop.WaitQuiet(150, 900, state.CancelToken);
                    notFoundSince = -1;
                    deadline = Math.Max(deadline,
                        Environment.TickCount64 + 2500);
                    fallbackDiagnostic = diagnostic
                        + "; toggled panel via anchor click #"
                        + panelToggles + " and re-searching";
                }
            }
            if (Environment.TickCount64 >= deadline
                || state.CancelToken.IsCancellationRequested)
                return new Outcome(false, lastReason, lastSeen, null, false,
                    lastDetail
                    + (fallbackDiagnostic.Length > 0
                        ? "; " + fallbackDiagnostic : "")
                    + " (after " + attempts + " attempts)",
                    attempts, lastCandidates);
            if (anchor is { } a
                && Environment.TickCount64 - lastKeepAlive >= 700)
            {
                desktop.Hover(a.X, a.Y, 60);   // keep player controls awake
                lastKeepAlive = Environment.TickCount64;
            }
            Thread.Sleep(120);
        }

        (int targetX, int targetY) = now.Target(fraction);
        desktop.Hover(now.HandleX, now.HandleY, 150);
        desktop.DragSlow(now.HandleX, now.HandleY, targetX, targetY);
        desktop.WaitQuiet(120, 700, state.CancelToken);

        SliderFinder.Result after = SliderFinder.Find(desktop.CaptureFrame(), nearTrack, anchor);
        SliderFinder.Slider? afterSlider = after.Best;
        double tolerance = Math.Max(0.04,
            8.0 / Math.Max(1, now.TrackEnd - now.TrackStart));
        bool handleVerified = afterSlider != null
            && Math.Abs(afterSlider.Fraction - fraction) <= tolerance;
        bool labelVerified = false;
        if (!handleVerified && expectLabels is { Count: > 0 })
        {
            // The panel may close over the slider on release; the button
            // label (e.g. "1.5x") is the surviving evidence. Keep the
            // cursor moving first so auto-hiding controls stay visible
            // for the text capture.
            desktop.Hover(targetX, targetY, 60);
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
                ? (handleVerified ? "handle re-detected at target: " + Describe(afterSlider!)
                    : "expected label showing")
                : "drag sent from " + Describe(now)
                    + " but the new handle position could not be confirmed"
                    + (afterSlider != null ? "; after: " + Describe(afterSlider) : "")
                    + "; look before retrying (a retry press could pause playback)",
            attempts, lastCandidates);
    }
}
