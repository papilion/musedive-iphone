namespace MuseDive.Core;

/// <summary>One top-level window, as listed for the agent and judged by policy.</summary>
public sealed record WindowInfo(
    string Title, string Process, bool Active,
    int X, int Y, int W, int H, long Handle);

/// <summary>
/// One visible UI Automation element with text. X/Y are the centre in physical
/// screen pixels (virtual-screen coordinates, may be negative on multi-monitor),
/// W/H its size — same row shape the Android gadget returns.
/// </summary>
public sealed record TextItem(
    string Text, int X, int Y, int W, int H,
    bool Clickable = false, bool Editable = false, bool Focused = false,
    bool Enabled = true, bool Checkable = false, bool Checked = false,
    bool Selected = false, bool Scrollable = false, bool Description = false,
    string? Id = null, string ControlType = "", string Source = "uia");

/// <summary>A settled (or best-effort) read of the foreground window plus window list.</summary>
public sealed record Snapshot(
    int Width, int Height,
    WindowInfo? Foreground,
    IReadOnlyList<WindowInfo> Windows,
    IReadOnlyList<TextItem> Items,
    bool Settled,
    long CaptureMs, long SettleMs,
    string? OcrStatus = null, long OcrMs = 0);

public sealed record ScreenshotResult(
    byte[] Jpeg, int Width, int Height, int ImageWidth, int ImageHeight, double Scale);

/// <summary>
/// Everything the command layer needs from the real desktop. The Windows app
/// implements this with UI Automation + SendInput; tests use a fake, so plan,
/// policy and brief logic are verified without a Windows machine.
/// Implementations must be safe to call from a worker thread.
/// </summary>
public interface IDesktop
{
    /// <summary>Foreground window right now (cheap; no UIA tree walk).</summary>
    WindowInfo? Foreground();

    /// <summary>
    /// Read the foreground window's UIA tree (cached properties, one round trip)
    /// plus the top-level window list. Items are the full set; brief filtering
    /// happens in the core so both detail levels share one capture.
    /// </summary>
    Snapshot Capture();

    /// <summary>
    /// Wait until the UI goes quiet (WinEvent/UIA events, not polling) or the
    /// timeout passes. Returns true when a quiet period was observed.
    /// </summary>
    bool WaitQuiet(int quietMs, int timeoutMs, CancellationToken cancel);

    /// <summary>Move + click. button: left|right|middle. holdMs &gt; 0 presses and holds.</summary>
    void Click(int x, int y, string button, bool doubleClick, int holdMs);

    /// <summary>Mouse wheel at a point. Deltas are wheel units (120 = one notch).</summary>
    void Scroll(int x, int y, int deltaX, int deltaY);

    /// <summary>Press at from, glide to to, release (left button).</summary>
    void Drag(int fromX, int fromY, int toX, int toY);

    /// <summary>Glide the cursor to a point with no buttons and dwell there,
    /// so hover menus/tooltips appear and stay. Cursor is left in place.</summary>
    void Hover(int x, int y, int holdMs);

    /// <summary>Slider drag: press, hold briefly, move slowly along the
    /// straight line to the target, hold, release. Slower and steadier
    /// than Drag so a small handle is not thrown off.</summary>
    void DragSlow(int fromX, int fromY, int toX, int toY);

    /// <summary>Raw BGRA frame of the whole virtual screen for image-based
    /// detection (sliders). Policy-blocked windows are masked black, the
    /// same as Screenshot. Never leaves the PC.</summary>
    PixelFrame CaptureFrame();

    /// <summary>Type Unicode text directly (Korean included), no IME composition.</summary>
    void TypeText(string text);

    /// <summary>Press a key or combo: enter, tab, ctrl+s, alt+tab, win+d, f5, arrows...</summary>
    void Key(string key);

    /// <summary>
    /// Activate a running window whose title/process matches, else launch the
    /// Start-menu shortcut / known executable with that name. On success
    /// <paramref name="opened"/> is the label that matched.
    /// </summary>
    bool OpenApp(string name, out string opened, out string error);

    /// <summary>Show desktop (Win+D).</summary>
    void Home();

    /// <summary>Back navigation (Alt+Left).</summary>
    void Back();

    ScreenshotResult Screenshot(double quality);
}

/// <summary>Live app state the command layer reports and obeys.</summary>
public interface IAppState
{
    bool Armed { get; }
    bool Connected { get; }
    string Status { get; }
    WindowPolicy Policy { get; }
    CancellationToken CancelToken { get; }
}
