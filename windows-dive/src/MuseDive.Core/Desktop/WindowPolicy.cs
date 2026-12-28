namespace MuseDive.Core;

/// <summary>
/// Which windows Muse may see and operate, as set by the user on this PC.
/// Windows counterpart of Android AppPolicy: finance/auth windows are blocked
/// by default (title/process keyword match — best-effort, not complete), and
/// MuseDive's own window is always blocked for remote commands so a command
/// cannot tap its own way into the toggles. Blocked means blocked both ways:
/// no clicks/typing/keys and no screen reading (texts or screenshot).
/// Escape actions (device.health, device.guide, phone.home, plan HOME/WAIT)
/// are never refused, so a blocked window is never a trap.
/// </summary>
public sealed class WindowPolicy
{
    public const string BlockedCode = "app_policy_blocked";
    public const string OwnTitlePrefix = "MuseDive Windows";

    /// <summary>Finance/auth title+process keywords. Representative, not complete.</summary>
    internal static readonly string[] FinanceKeywords =
    {
        "은행", "카드", "증권", "보험", "결제", "인증", "공동인증", "공인인증",
        "보안카드", "뱅킹", "토스", "카카오페이", "네이버페이", "삼성페이", "페이코",
        "키움", "영웅문", "미래에셋", "한국투자", "업비트", "빗썸", "송금", "이체",
        "bank", "banking", "securities", "payment", "paypal", "payco", "toss",
        "kakaopay", "naverpay", "samsungpay", "kiwoom", "upbit", "bithumb",
        "binance", "coinbase", "1password", "bitwarden", "keepass", "authenticator",
        "otp", "pass인증", "본인인증",
    };

    /// <summary>
    /// Labels a plan must not tap on its own: paying, deleting, sending.
    /// The plan stops with confirmRequired; after the user approves, the agent
    /// may use a single phone.tap. (Stricter than Android, where this is a
    /// guide rule only — a desktop click is harder to undo.)
    /// </summary>
    internal static readonly string[] ConfirmLabels =
    {
        "결제하기", "결제", "구매하기", "주문하기", "삭제", "영구 삭제", "전송",
        "보내기", "발송", "송금하기", "이체하기", "출금하기",
        "pay now", "place order", "delete", "send", "transfer",
    };

    /// <summary>Block finance/auth windows. Default on; the user can turn it off in the app.</summary>
    public bool BlockFinanceAuth { get; set; } = true;

    /// <summary>Extra title/process keywords the user named; blocked whatever the toggle says.</summary>
    public IReadOnlyList<string> ExtraBlocked { get; set; } = Array.Empty<string>();

    /// <summary>This app's own process name (no extension), always blocked.</summary>
    public string OwnProcess { get; set; } = "musedive-windows";

    public static bool IsFinance(string? title, string? process) =>
        MatchesAny(title, FinanceKeywords) || MatchesAny(process, FinanceKeywords);

    public bool IsOwn(WindowInfo? window)
    {
        if (window == null) return false;
        if (OwnProcess.Length > 0 &&
            string.Equals(window.Process, OwnProcess, StringComparison.OrdinalIgnoreCase))
            return true;
        return window.Title.StartsWith(OwnTitlePrefix, StringComparison.OrdinalIgnoreCase);
    }

    public bool IsBlocked(WindowInfo? window)
    {
        if (window == null) return false;   // unknown foreground: command answers on its own terms
        if (IsOwn(window)) return true;
        if (MatchesAny(window.Title, ExtraBlocked) || MatchesAny(window.Process, ExtraBlocked))
            return true;
        return BlockFinanceAuth && IsFinance(window.Title, window.Process);
    }

    /// <summary>Judge an OPEN target by name before anything launches.</summary>
    public bool IsBlockedName(string name) =>
        MatchesAny(name, ExtraBlocked) ||
        (BlockFinanceAuth && MatchesAny(name, FinanceKeywords)) ||
        name.StartsWith(OwnTitlePrefix, StringComparison.OrdinalIgnoreCase);

    public static bool IsEscape(string action) =>
        action is "device.health" or "device.guide" or "phone.home" or "HOME" or "WAIT";

    /// <summary>Refusal code for running action against window, or null when it may run.</summary>
    public string? RefusalCode(string action, WindowInfo? window)
    {
        if (IsEscape(action) || !IsBlocked(window)) return null;
        string who = window!.Process.Length > 0 ? window.Process : window.Title;
        return BlockedCode + ":" + who;
    }

    public static string RefusalMessage(string code) =>
        code + " - the user has blocked this window in MuseDive's window policy on the PC "
        + "(finance/auth windows are blocked by default, and MuseDive's own window always is), "
        + "for screen reading as well as clicks and typing. This is a user setting, not an "
        + "error to retry: do not retry, do not work around it through another command or app, "
        + "and do not try to change the setting. Tell the user instead. "
        + "phone.home, device.health and device.guide still work.";

    /// <summary>True when a plan TAP label needs the user's confirmation first.</summary>
    public static bool NeedsConfirm(string label)
    {
        string t = label.Trim();
        foreach (string c in ConfirmLabels)
            if (string.Equals(t, c, StringComparison.OrdinalIgnoreCase)) return true;
        return false;
    }

    private static bool MatchesAny(string? text, IEnumerable<string> keywords)
    {
        if (string.IsNullOrEmpty(text)) return false;
        foreach (string k in keywords)
            if (k.Length > 0 && text.Contains(k, StringComparison.OrdinalIgnoreCase))
                return true;
        return false;
    }
}
