namespace MuseDive.Core;

/// <summary>
/// Brief vs full screen texts, same contract as Android: brief keeps
/// interactive/stateful items, loading words and short text (headings, prices,
/// dates); long non-interactive prose is left out and counted in
/// texts_omitted. Plan steps always search the full set, so a label brief
/// would leave out can still be tapped or seen by name.
/// </summary>
public static class ScreenBrief
{
    public const int BriefMaxRows = 220;
    public const int FullMaxRows = 600;
    public const int BriefMaxTextLength = 40;

    private static readonly string[] LoadingWords =
        { "잠시만", "로딩", "기다려", "loading", "please wait", "처리 중", "불러오는" };

    public sealed record Result(IReadOnlyList<TextItem> Rows, int Omitted);

    public static Result Filter(IReadOnlyList<TextItem> items, bool full)
    {
        var rows = new List<TextItem>();
        var seen = new HashSet<string>(StringComparer.Ordinal);
        int omitted = 0;
        int cap = full ? FullMaxRows : BriefMaxRows;
        foreach (TextItem item in items)
        {
            string text = item.Text.Trim();
            if (text.Length == 0) { omitted++; continue; }
            // Exact duplicates at the same spot (UIA often reports a label twice:
            // once on the control, once on its text child).
            string key = item.Source == "ocr"
                ? "ocr|" + text + "|" + (int)Math.Round(item.Y / 16.0)
                : text + "|" + item.X + "|" + item.Y;
            if (!seen.Add(key)) { omitted++; continue; }
            if (!full && !KeepInBrief(item, text)) { omitted++; continue; }
            if (rows.Count >= cap) { omitted++; continue; }
            rows.Add(item with { Text = text });
        }
        return new Result(rows, omitted);
    }

    /// <summary>
    /// True when the UIA read is too sparse to trust as the window's body:
    /// custom-drawn editors (Scintilla in Notepad++) expose a title and maybe
    /// menus, but the document text never enters the UIA tree. A large
    /// text-less Edit/Document element is the same signal even when menus
    /// make the item count look healthy. Rich UIA windows never trigger the
    /// OCR fallback, so their read speed and accuracy are unchanged.
    /// </summary>
    public static bool NeedsOcrFallback(
        IReadOnlyList<TextItem> items, bool textlessDocument)
    {
        if (textlessDocument) return true;
        int chars = 0;
        foreach (TextItem item in items) chars += item.Text.Trim().Length;
        return items.Count <= 5 || chars <= 60;
    }

    /// <summary>
    /// Merge OCR rows behind the UIA rows. UIA wins: an OCR row whose text
    /// already appears in UIA at about the same spot is dropped, so the
    /// fallback only adds what UIA could not read (the document body).
    /// </summary>
    public static List<TextItem> MergeOcr(
        IReadOnlyList<TextItem> uia, IReadOnlyList<TextItem> ocr)
    {
        var merged = new List<TextItem>(uia);
        foreach (TextItem row in ocr)
        {
            string text = row.Text.Trim();
            if (text.Length == 0) continue;
            bool dup = false;
            foreach (TextItem kept in merged)
            {
                if (!string.Equals(kept.Text.Trim(), text, StringComparison.Ordinal))
                    continue;
                // Same spot, or (OCR vs OCR) the same line: tile overlap
                // shifts centres sideways, so line proximity is the signal.
                if (Math.Abs(kept.X - row.X) <= 24 && Math.Abs(kept.Y - row.Y) <= 24)
                { dup = true; break; }
                if (kept.Source == "ocr" && Math.Abs(kept.Y - row.Y) <= 16)
                { dup = true; break; }
            }
            if (!dup) merged.Add(row with { Text = text, Source = "ocr" });
        }
        return merged;
    }

    private static bool KeepInBrief(TextItem item, string text)
    {
        // OCR rows exist only because UIA missed the body; keep them in the
        // brief even when a line is long prose. The row cap still applies.
        if (item.Source == "ocr") return item.ControlType != "OcrPhrase";
        if (item.Clickable || item.Editable || item.Focused || item.Checkable ||
            item.Selected || !item.Enabled)
            return true;
        if (IsLoading(text)) return true;
        if (item.Scrollable) return false;   // container; its children are listed anyway
        return text.Length <= BriefMaxTextLength;
    }

    public static bool IsLoading(string text)
    {
        foreach (string w in LoadingWords)
            if (text.Contains(w, StringComparison.OrdinalIgnoreCase)) return true;
        return false;
    }

    /// <summary>Exact-label matches (plan TAP/SEE semantics), de-duplicated by position.</summary>
    public static List<TextItem> ExactMatches(IReadOnlyList<TextItem> items, string label)
    {
        var outList = new List<TextItem>();
        foreach (TextItem item in items)
        {
            bool match = string.Equals(item.Text.Trim(), label.Trim(),
                StringComparison.Ordinal);
            if (!match && item.Source == "ocr")
                match = string.Equals(StripSpaces(item.Text), StripSpaces(label),
                    StringComparison.Ordinal);
            if (!match) continue;
            bool dup = false;
            foreach (TextItem kept in outList)
                if (Math.Abs(kept.X - item.X) <= 4 && Math.Abs(kept.Y - item.Y) <= 4)
                { dup = true; break; }
            if (!dup) outList.Add(item);
        }
        return outList;
    }

    private static string StripSpaces(string text) =>
        new(text.Where(c => !char.IsWhiteSpace(c)).ToArray());

    /// <summary>Partial-label matches for single phone.tap label search, best first.</summary>
    public static List<TextItem> LabelMatches(IReadOnlyList<TextItem> items, string label)
    {
        var exact = ExactMatches(items, label);
        if (exact.Count > 0) return exact;
        var partial = new List<TextItem>();
        foreach (TextItem item in items)
            if (item.Text.Contains(label, StringComparison.OrdinalIgnoreCase))
                partial.Add(item);
        // Clickable/editable first, then shortest text (closest to the label).
        partial.Sort((a, b) =>
        {
            int rankA = (a.Clickable || a.Editable) ? 0 : 1;
            int rankB = (b.Clickable || b.Editable) ? 0 : 1;
            int byRank = rankA.CompareTo(rankB);
            return byRank != 0 ? byRank : a.Text.Length.CompareTo(b.Text.Length);
        });
        return partial;
    }

    /// <summary>Cheap change fingerprint for screen_changed.</summary>
    public static string Fingerprint(Snapshot s)
    {
        var sb = new System.Text.StringBuilder();
        sb.Append(s.Foreground?.Title).Append('|').Append(s.Foreground?.Process);
        foreach (TextItem i in s.Items)
            sb.Append('\n').Append(i.Text).Append('@').Append(i.X).Append(',').Append(i.Y);
        return sb.ToString();
    }
}
