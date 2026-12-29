using System.Globalization;

namespace MuseDive.Core;

/// <summary>
/// A short script for the desktop ("ADVPILOT 1"). Port of Android
/// phone/PilotPlan.java — same grammar, same reason codes, so a plan written
/// for the phone parses here unchanged: HOME, OPEN name, TAP exact label,
/// SEE label, BACK, SCROLL UP|DOWN [UNTIL label], WAIT 0.2-5, TYPE text,
/// ENTER, HOVER label (cursor dwell, menu stays), SLIDE 0..1 [NEAR label]
/// [EXPECT label] (image-detected slider drag, handle or expected label
/// verified); up to 16 steps; labels at most 40 characters, | for alternatives.
/// Windows meanings: HOME = show desktop (Win+D), BACK = Alt+Left,
/// OPEN = activate window / launch app by name.
/// </summary>
public sealed class PilotPlan
{
    public const int MaxSteps = 16;
    public const int MaxAlternatives = 4;
    public const int MaxLabelLength = 40;
    public const int MaxTypedLength = 200;
    public const double MinWaitSeconds = 0.2;
    public const double MaxWaitSeconds = 5.0;

    public enum Direction { Down, Up }
    public enum Verb { Home, Open, Tap, See, Back, Scroll, Wait, Type, Enter, Hover, Slide }

    public sealed record Step(
        Verb Verb,
        IReadOnlyList<string> Labels,
        Direction? Direction = null,
        double Seconds = 0,
        string? Text = null,
        double Fraction = 0,
        IReadOnlyList<string>? ExpectLabels = null)
    {
        public static Step Of(Verb v) => new(v, Array.Empty<string>());
        public static Step Labelled(Verb v, IReadOnlyList<string> labels) => new(v, labels);
        public static Step Scroll(Direction d) => new(Verb.Scroll, Array.Empty<string>(), d);
        public static Step ScrollUntil(Direction d, IReadOnlyList<string> labels) =>
            new(Verb.Scroll, labels, d);
        public static Step WaitSeconds(double s) => new(Verb.Wait, Array.Empty<string>(), null, s);
        public static Step TypeText(string t) => new(Verb.Type, Array.Empty<string>(), null, 0, t);
        public static Step SlideTo(double fraction, IReadOnlyList<string> nearLabels,
            IReadOnlyList<string>? expectLabels = null) =>
            new(Verb.Slide, nearLabels, null, 0, null, fraction, expectLabels);
        public bool IsScrollUntil => Verb == Verb.Scroll && Labels.Count > 0;
    }

    public enum Reason
    {
        Empty, MissingHeader, UnsupportedVersion, MissingEnd, TextAfterEnd, UnknownVerb,
        MissingArgument, UnexpectedArgument, TooManySteps, LabelLength,
        TooManyAlternatives, BadNumber, NotTypeable,
    }

    public sealed class ParseError : Exception
    {
        public int Line { get; }
        public Reason ReasonCode { get; }

        public ParseError(int line, Reason reason)
            : base(Camel(reason) + (line > 0 ? " at line " + line : ""))
        {
            Line = line;
            ReasonCode = reason;
        }

        internal static string Camel(Reason r)
        {
            string s = r.ToString();
            return char.ToLowerInvariant(s[0]) + s.Substring(1);
        }
    }

    public IReadOnlyList<Step> Steps { get; }

    public PilotPlan(IReadOnlyList<Step> steps) => Steps = steps;

    public static PilotPlan Parse(string? text)
    {
        List<Line> lines = PlanLines(text ?? "");
        if (lines.Count == 0) throw new ParseError(0, Reason.Empty);
        Line header = lines[0];
        if (header.Word != "advpilot") throw new ParseError(header.Number, Reason.MissingHeader);
        if (header.Argument != "1") throw new ParseError(header.Number, Reason.UnsupportedVersion);
        var steps = new List<Step>();
        bool ended = false;
        for (int i = 1; i < lines.Count; i++)
        {
            Line line = lines[i];
            if (ended) throw new ParseError(line.Number, Reason.TextAfterEnd);
            if (line.Word == "end")
            {
                if (line.Argument.Length > 0)
                    throw new ParseError(line.Number, Reason.UnexpectedArgument);
                ended = true;
            }
            else steps.Add(ParseStep(line));
        }
        if (!ended) throw new ParseError(0, Reason.MissingEnd);
        if (steps.Count == 0) throw new ParseError(0, Reason.Empty);
        if (steps.Count > MaxSteps) throw new ParseError(0, Reason.TooManySteps);
        return new PilotPlan(steps);
    }

    private sealed class Line
    {
        public int Number;
        public string Word;
        public string Argument;

        public Line(int number, string text)
        {
            Number = number;
            int gap = 0;
            while (gap < text.Length && !char.IsWhiteSpace(text[gap])) gap++;
            Word = Keyword(text.Substring(0, gap));
            Argument = text.Substring(gap).Trim();
        }

        public ParseError Error(Reason r) => new(Number, r);
    }

    private static List<Line> PlanLines(string text)
    {
        var outList = new List<Line>();
        foreach (string piece in text.Split('\n', '\r', ';'))
        {
            string body = WithoutStepNumber(piece.Trim());
            if (body.Length == 0 || body.StartsWith("```", StringComparison.Ordinal)) continue;
            outList.Add(new Line(outList.Count + 1, body));
        }
        return outList;
    }

    /// <summary>Drops a leading list number ("1.", "2)") when a keyword plainly follows.</summary>
    private static string WithoutStepNumber(string line)
    {
        int digits = 0;
        while (digits < line.Length && char.IsAsciiDigit(line[digits])) digits++;
        if (digits < 1 || digits > 2) return line;
        int rest = digits;
        if (rest < line.Length && ".):".Contains(line[rest])) rest++;
        int body = rest;
        while (body < line.Length && char.IsWhiteSpace(line[body])) body++;
        if (body <= rest || body >= line.Length || !char.IsAsciiLetter(line[body])) return line;
        return line.Substring(body);
    }

    /// <summary>Keywords are plain ASCII: Unicode case mapping would let look-alikes through.</summary>
    private static string Keyword(string word)
    {
        foreach (char c in word) if (c > 0x7F) return word;
        return word.ToLowerInvariant();
    }

    private static Step ParseStep(Line line)
    {
        Verb? verb = null;
        foreach (Verb candidate in Enum.GetValues<Verb>())
            if (candidate.ToString().ToLowerInvariant() == line.Word) verb = candidate;
        if (verb == null) throw line.Error(Reason.UnknownVerb);
        switch (verb.Value)
        {
            case Verb.Home:
            case Verb.Back:
            case Verb.Enter:
                if (line.Argument.Length > 0) throw line.Error(Reason.UnexpectedArgument);
                return Step.Of(verb.Value);
            case Verb.Open:
            case Verb.Tap:
            case Verb.See:
            case Verb.Hover:
                return Step.Labelled(verb.Value, Alternatives(line, line.Argument));
            case Verb.Slide:
                return SlideStep(line);
            case Verb.Scroll:
                return ScrollStep(line);
            case Verb.Wait:
                return Step.WaitSeconds(Seconds(line));
            case Verb.Type:
                return Step.TypeText(TypedText(line));
            default:
                throw line.Error(Reason.UnknownVerb);
        }
    }

    private static List<string> Alternatives(Line line, string argument)
    {
        if (argument.Length == 0) throw line.Error(Reason.MissingArgument);
        var labels = new List<string>();
        foreach (string part in argument.Split('|'))
            labels.Add(Unquoted(part.Trim()));
        if (labels.Count > MaxAlternatives) throw line.Error(Reason.TooManyAlternatives);
        foreach (string label in labels)
        {
            int n = CharacterCount(label);
            if (n < 1 || n > MaxLabelLength) throw line.Error(Reason.LabelLength);
        }
        return labels;
    }

    private static string Unquoted(string label) =>
        label.Length >= 2 && label.StartsWith('"') && label.EndsWith('"')
            ? label.Substring(1, label.Length - 2)
            : label;

    private static Step ScrollStep(Line line)
    {
        (string head, string rest) = SplitWord(line.Argument);
        Direction direction = Direction.Down;
        if (head is "down" or "up")
        {
            direction = head == "up" ? Direction.Up : Direction.Down;
            if (rest.Length == 0) return Step.Scroll(direction);
            (head, rest) = SplitWord(rest);
        }
        if (head != "until") throw line.Error(Reason.MissingArgument);
        return Step.ScrollUntil(direction, Alternatives(line, rest));
    }

    private static (string, string) SplitWord(string text)
    {
        int gap = 0;
        while (gap < text.Length && !char.IsWhiteSpace(text[gap])) gap++;
        return (Keyword(text.Substring(0, gap)), text.Substring(gap).Trim());
    }

    /// <summary>SLIDE 0..1 [NEAR label | alt] [EXPECT label | alt]: drag
    /// the image-detected slider handle to that fraction of its track
    /// (1 = right/top end). EXPECT is the label that must show after
    /// (e.g. 1.5x) when the panel closes over the slider on release.</summary>
    private static Step SlideStep(Line line)
    {
        (string head, string rest) = SplitWord(line.Argument);
        if (!IsPlainDecimal(head)) throw line.Error(Reason.BadNumber);
        double fraction = double.Parse(head, CultureInfo.InvariantCulture);
        if (fraction < 0 || fraction > 1) throw line.Error(Reason.BadNumber);
        var nearLabels = new List<string>();
        List<string>? expectLabels = null;
        while (rest.Length > 0)
        {
            (string keyword, string tail) = SplitWord(rest);
            // Labels may contain spaces, so a NEAR/EXPECT section runs to
            // the next section keyword or the end of the step.
            int cut = IndexOfKeyword(tail, keyword == "near" ? "expect" : "near");
            string section = cut >= 0 ? tail.Substring(0, cut).Trim() : tail;
            rest = cut >= 0 ? tail.Substring(cut).Trim() : "";
            if (keyword == "near" && nearLabels.Count == 0)
                nearLabels = Alternatives(line, section);
            else if (keyword == "expect" && expectLabels == null)
                expectLabels = Alternatives(line, section);
            else throw line.Error(Reason.UnexpectedArgument);
        }
        return Step.SlideTo(fraction, nearLabels, expectLabels);
    }

    private static int IndexOfKeyword(string text, string keyword)
    {
        for (int i = 0; i + keyword.Length <= text.Length; i++)
        {
            if (i > 0 && !char.IsWhiteSpace(text[i - 1])) continue;
            int end = i + keyword.Length;
            if (end < text.Length && !char.IsWhiteSpace(text[end])) continue;
            if (Keyword(text.Substring(i, keyword.Length)) == keyword) return i;
        }
        return -1;
    }

    private static double Seconds(Line line)
    {
        if (line.Argument.Length == 0) throw line.Error(Reason.MissingArgument);
        if (!IsPlainDecimal(line.Argument)) throw line.Error(Reason.BadNumber);
        double value = double.Parse(line.Argument, CultureInfo.InvariantCulture);
        if (value < MinWaitSeconds || value > MaxWaitSeconds) throw line.Error(Reason.BadNumber);
        return value;
    }

    private static bool IsPlainDecimal(string s)
    {
        string[] parts = s.Split('.');
        if (parts.Length > 2) return false;
        foreach (string part in parts)
        {
            if (part.Length == 0) return false;
            foreach (char c in part) if (!char.IsAsciiDigit(c)) return false;
        }
        return true;
    }

    private static string TypedText(Line line)
    {
        if (line.Argument.Length == 0) throw line.Error(Reason.MissingArgument);
        string value = Unquoted(line.Argument);
        bool control = value.Any(c => c < 0x20 || c == 0x7F);
        if (value.Length == 0 || CharacterCount(value) > MaxTypedLength || control)
            throw line.Error(Reason.NotTypeable);
        return value;
    }

    /// <summary>Grapheme clusters, the way a person counts characters.</summary>
    internal static int CharacterCount(string s) =>
        new StringInfo(s).LengthInTextElements;

    public static string Render(PilotPlan plan) => string.Join("\n", CanonicalLines(plan));
    public static string OneLine(PilotPlan plan) => string.Join("; ", CanonicalLines(plan));

    private static List<string> CanonicalLines(PilotPlan plan)
    {
        var lines = new List<string> { "ADVPILOT 1" };
        foreach (Step step in plan.Steps) lines.Add(CanonicalLine(step));
        lines.Add("END");
        return lines;
    }

    private static string CanonicalLine(Step step) => step.Verb switch
    {
        Verb.Open or Verb.Tap or Verb.See or Verb.Hover =>
            step.Verb.ToString().ToUpperInvariant() + " " + string.Join(" | ", step.Labels),
        Verb.Slide => "SLIDE " + step.Fraction.ToString("0.###", CultureInfo.InvariantCulture)
            + (step.Labels.Count == 0 ? "" : " NEAR " + string.Join(" | ", step.Labels))
            + (step.ExpectLabels is not { Count: > 0 } ? ""
                : " EXPECT " + string.Join(" | ", step.ExpectLabels)),
        Verb.Scroll => "SCROLL " + step.Direction.ToString()!.ToUpperInvariant()
            + (step.Labels.Count == 0 ? "" : " UNTIL " + string.Join(" | ", step.Labels)),
        Verb.Wait => "WAIT " + step.Seconds.ToString("0.###", CultureInfo.InvariantCulture),
        Verb.Type => "TYPE \"" + step.Text + "\"",
        _ => step.Verb.ToString().ToUpperInvariant(),
    };
}
