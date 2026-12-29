using System.Diagnostics;
using System.Drawing;
using System.Drawing.Imaging;
using System.Runtime.InteropServices;
using System.Windows.Automation;
using Rect = System.Windows.Rect;
using MuseDive.Core;

namespace MuseDive.Windows;

/// <summary>
/// Real desktop: UI Automation reads (cached properties, one tree walk),
/// SendInput mouse/keyboard (Unicode typing, Korean direct), WinEvent-based
/// quiet waits (no polling), Start-menu/window app opening, screenshot,
/// click overlay callback. Construct on the UI thread: the WinEvent hook is
/// installed there so its callbacks ride the message loop.
/// </summary>
internal sealed class WindowsDesktop : IDesktop
{
    /// <summary>Raised (x, y) just before a click/drag so the UI can ring it.</summary>
    public event Action<int, int>? ClickMarker;

    private readonly SynchronizationContext? _uiContext;
    private long _lastUiEventMs;
    private WinEventProc? _winEventProc;   // kept alive for the hook
    private IntPtr _hook;
    private List<string>? _shortcutCache;
    private long _shortcutCacheMs;
    private readonly Func<WindowInfo?, bool> _isBlocked;

    /// <param name="isBlocked">WindowPolicy check; the OCR fallback never
    /// reads a blocked (finance/auth or own) window.</param>
    public WindowsDesktop(Func<WindowInfo?, bool> isBlocked)
    {
        _isBlocked = isBlocked;
        _uiContext = SynchronizationContext.Current;
        _lastUiEventMs = Environment.TickCount64;
        InstallWinEventHook();
    }

    // ------------------------------------------------------------------ windows

    public WindowInfo? Foreground()
    {
        IntPtr hwnd = GetForegroundWindow();
        return hwnd == IntPtr.Zero ? null : DescribeWindow(hwnd, active: true);
    }

    private static WindowInfo? DescribeWindow(IntPtr hwnd, bool active)
    {
        string title = WindowTitle(hwnd);
        GetWindowThreadProcessId(hwnd, out uint pid);
        string process = "";
        try
        {
            using Process p = Process.GetProcessById((int)pid);
            process = p.ProcessName;
        }
        catch (Exception) { /* process exited mid-read */ }
        GetWindowRect(hwnd, out RECT rect);
        return new WindowInfo(title, process, active,
            rect.Left, rect.Top, Math.Max(0, rect.Right - rect.Left),
            Math.Max(0, rect.Bottom - rect.Top), hwnd.ToInt64());
    }

    private static string WindowTitle(IntPtr hwnd)
    {
        int len = GetWindowTextLength(hwnd);
        if (len <= 0) return "";
        var sb = new System.Text.StringBuilder(len + 1);
        GetWindowText(hwnd, sb, sb.Capacity);
        return sb.ToString();
    }

    private List<WindowInfo> TopLevelWindows()
    {
        IntPtr fg = GetForegroundWindow();
        var windows = new List<WindowInfo>();
        EnumWindows((hwnd, _) =>
        {
            if (!IsWindowVisible(hwnd)) return true;
            if (GetWindow(hwnd, GwOwner) != IntPtr.Zero) return true;   // owned popups
            string title = WindowTitle(hwnd);
            if (title.Length == 0) return true;
            WindowInfo? info = DescribeWindow(hwnd, hwnd == fg);
            if (info is { W: > 0, H: > 0 }) windows.Add(info);
            return windows.Count < 40;
        }, IntPtr.Zero);
        return windows;
    }

    // ------------------------------------------------------------------ capture

    public Snapshot Capture() => Capture(retry: true);

    private Snapshot Capture(bool retry)
    {
        var watch = Stopwatch.StartNew();
        Rectangle screen = SystemInformation.VirtualScreen;
        WindowInfo? foreground = Foreground();
        List<WindowInfo> windows = TopLevelWindows();
        var items = new List<TextItem>();
        bool textlessDocument = false;
        IntPtr fgHwnd = GetForegroundWindow();
        bool blocked = _isBlocked(foreground);
        if (fgHwnd != IntPtr.Zero && !blocked)
        {
            try { items = ReadUiaTree(fgHwnd, foreground, out textlessDocument); }
            catch (Exception) { /* UIA can throw mid-transition; empty texts, said plainly */ }
        }
        // Custom-drawn body (Scintilla): UIA is sparse or a large document
        // element carries no text. OCR the foreground window and merge,
        // unless policy blocks it — blocked means no reading at all.
        string? ocrStatus = null;
        long ocrMs = 0;
        if (blocked) ocrStatus = "ocr_skipped: blocked window";
        else if (foreground != null && ScreenBrief.NeedsOcrFallback(items, textlessDocument))
        {
            if (_isBlocked(foreground))
            {
                ocrStatus = "ocr_skipped: blocked window";
            }
            else
            {
                var ocrWatch = Stopwatch.StartNew();
                (List<TextItem> rows, string status) = OcrFallback.Read(foreground);
                ocrWatch.Stop();
                ocrMs = ocrWatch.ElapsedMilliseconds;
                ocrStatus = status;
                if (rows.Count > 0) items = ScreenBrief.MergeOcr(items, rows);
            }
        }
        // Foreground drifted while we read (UIA + OCR can take seconds):
        // the items may belong to a window that is no longer in front, and
        // an OCR screenshot may show the occluder. Re-read once against the
        // new foreground instead of reporting the stale window.
        if (retry && fgHwnd != IntPtr.Zero && GetForegroundWindow() != fgHwnd)
            return Capture(retry: false);
        // Drifted onto a blocked window on the final pass: drop everything
        // read from the previous foreground rather than reporting it under
        // (or mixed with) the blocked window.
        if (!blocked && fgHwnd != IntPtr.Zero
            && GetForegroundWindow() != fgHwnd && _isBlocked(Foreground()))
        {
            items = new List<TextItem>();
            foreground = Foreground();
            windows = TopLevelWindows();
            ocrStatus = "ocr_skipped: blocked window";
        }
        watch.Stop();
        return new Snapshot(screen.Width, screen.Height, foreground, windows, items,
            Settled: false, CaptureMs: watch.ElapsedMilliseconds, SettleMs: 0,
            OcrStatus: ocrStatus, OcrMs: ocrMs);
    }

    /// <summary>
    /// One cached tree walk: properties and pattern availability are fetched in
    /// bulk by UIA (CacheRequest), so a browser-sized tree is one cross-process
    /// round trip instead of a call per element — the main speed lever here.
    /// </summary>
    private static List<TextItem> ReadUiaTree(
        IntPtr hwnd, WindowInfo? window, out bool textlessDocument)
    {
        textlessDocument = false;
        AutomationElement root = AutomationElement.FromHandle(hwnd);
        var cache = new CacheRequest
        {
            TreeScope = TreeScope.Element | TreeScope.Descendants,
            AutomationElementMode = AutomationElementMode.None,
        };
        cache.Add(AutomationElement.NameProperty);
        cache.Add(AutomationElement.ControlTypeProperty);
        cache.Add(AutomationElement.BoundingRectangleProperty);
        cache.Add(AutomationElement.IsEnabledProperty);
        cache.Add(AutomationElement.IsOffscreenProperty);
        cache.Add(AutomationElement.HasKeyboardFocusProperty);
        cache.Add(AutomationElement.AutomationIdProperty);
        cache.Add(InvokePattern.Pattern);
        cache.Add(ValuePattern.Pattern);
        cache.Add(TogglePattern.Pattern);
        cache.Add(TogglePattern.ToggleStateProperty);
        cache.Add(SelectionItemPattern.Pattern);
        cache.Add(SelectionItemPattern.IsSelectedProperty);
        cache.Add(ScrollPattern.Pattern);

        AutomationElementCollection elements;
        using (cache.Activate())
        {
            elements = root.FindAll(TreeScope.Element | TreeScope.Descendants,
                Condition.TrueCondition);
        }

        var items = new List<TextItem>();
        int limit = Math.Min(elements.Count, 4000);
        for (int i = 0; i < limit; i++)
        {
            AutomationElement el = elements[i];
            AutomationElement.AutomationElementInformation info;
            try { info = el.Cached; }
            catch (Exception) { continue; }
            string name = (info.Name ?? "").Trim();
            if (info.IsOffscreen) continue;
            Rect r = info.BoundingRectangle;
            if (r.IsEmpty || r.Width <= 0 || r.Height <= 0) continue;
            if (name.Length == 0)
            {
                // A large Edit/Document with no UIA text is a custom-drawn
                // body (Scintilla): flag it for the OCR fallback.
                if (window is { W: > 0, H: > 0 } &&
                    (info.ControlType == ControlType.Document ||
                     info.ControlType == ControlType.Edit) &&
                    r.Width * r.Height >= 0.25 * window.W * window.H)
                    textlessDocument = true;
                continue;
            }
            ControlType type = info.ControlType;
            bool hasInvoke = TryCached(el, InvokePattern.Pattern);
            bool hasValue = TryCached(el, ValuePattern.Pattern);
            bool hasToggle = TryCached(el, TogglePattern.Pattern, out object? toggleObj);
            bool hasSelection = TryCached(el, SelectionItemPattern.Pattern,
                out object? selectionObj);
            bool hasScroll = TryCached(el, ScrollPattern.Pattern);
            bool clickable = hasInvoke || hasSelection || type == ControlType.Button
                || type == ControlType.MenuItem || type == ControlType.TabItem
                || type == ControlType.Hyperlink || type == ControlType.ListItem
                || type == ControlType.TreeItem || type == ControlType.CheckBox
                || type == ControlType.RadioButton || type == ControlType.ComboBox;
            bool editable = type == ControlType.Edit || type == ControlType.Document
                || (hasValue && type != ControlType.Text);
            bool isChecked = false, selected = false;
            try
            {
                isChecked = toggleObj is TogglePattern toggle &&
                    toggle.Cached.ToggleState == ToggleState.On;
            }
            catch (Exception) { /* state unreadable; keep the row */ }
            try
            {
                selected = selectionObj is SelectionItemPattern sel &&
                    sel.Cached.IsSelected;
            }
            catch (Exception) { /* state unreadable; keep the row */ }
            items.Add(new TextItem(
                name,
                (int)Math.Round(r.X + r.Width / 2),
                (int)Math.Round(r.Y + r.Height / 2),
                (int)Math.Round(r.Width),
                (int)Math.Round(r.Height),
                Clickable: clickable,
                Editable: editable,
                Focused: info.HasKeyboardFocus,
                Enabled: info.IsEnabled,
                Checkable: hasToggle || type == ControlType.CheckBox
                    || type == ControlType.RadioButton,
                Checked: isChecked,
                Selected: selected,
                Scrollable: hasScroll,
                Id: string.IsNullOrEmpty(info.AutomationId) ? null : info.AutomationId,
                ControlType: type.ProgrammaticName));
        }
        return items;
    }

    private static bool TryCached(AutomationElement el, AutomationPattern pattern) =>
        TryCached(el, pattern, out _);

    private static bool TryCached(AutomationElement el, AutomationPattern pattern,
        out object? patternObject)
    {
        try { return el.TryGetCachedPattern(pattern, out patternObject); }
        catch (Exception) { patternObject = null; return false; }
    }

    // ------------------------------------------------------------------ quiet wait

    private void InstallWinEventHook()
    {
        void Install()
        {
            int ownPid = Environment.ProcessId;
            _winEventProc = (_, eventType, hwnd, _, _, _, _) =>
            {
                _ = eventType;
                // Our own overlay/tray churn is not a screen change.
                if (hwnd != IntPtr.Zero)
                {
                    GetWindowThreadProcessId(hwnd, out uint pid);
                    if (pid == (uint)ownPid) return;
                }
                Interlocked.Exchange(ref _lastUiEventMs, Environment.TickCount64);
            };
            // Narrow hooks only. The old 0x8005-0x800E range included
            // OBJECT_LOCATIONCHANGE, which taskbar clock/widgets/background
            // apps fire constantly, so quiet never arrived and every read
            // burned the full settle timeout (4 s on the desktop).
            _hook = SetWinEventHook(EventSystemForeground, EventSystemForeground,
                IntPtr.Zero, _winEventProc, 0, 0, WineventOutOfContext);
            SetWinEventHook(EventObjectFocus, EventObjectFocus,
                IntPtr.Zero, _winEventProc, 0, 0, WineventOutOfContext);
            SetWinEventHook(EventObjectNameChange, EventObjectNameChange,
                IntPtr.Zero, _winEventProc, 0, 0, WineventOutOfContext);
            SetWinEventHook(EventObjectValueChange, EventObjectValueChange,
                IntPtr.Zero, _winEventProc, 0, 0, WineventOutOfContext);
        }
        if (_uiContext != null) _uiContext.Post(_ => Install(), null);
        else Install();
    }

    public bool WaitQuiet(int quietMs, int timeoutMs, CancellationToken cancel)
    {
        long start = Environment.TickCount64;
        long deadline = start + timeoutMs;
        while (true)
        {
            if (cancel.IsCancellationRequested) return false;
            long now = Environment.TickCount64;
            long lastEvent = Interlocked.Read(ref _lastUiEventMs);
            // Quiet = no UI event for quietMs, counting from the later of the
            // wait start and the last event. A screen that never fires events
            // settles after quietMs instead of burning the whole timeout.
            long quietSince = Math.Max(start, lastEvent);
            if (now - quietSince >= quietMs) return true;
            if (now >= deadline) return false;
            Thread.Sleep(15);
        }
    }

    // ------------------------------------------------------------------ input

    /// <summary>Refuse input whose target point sits on a blocked window,
    /// even when an allowed window is in front (side-by-side finance/auth
    /// or MuseDive's own settings toggles).</summary>
    private void GuardPoint(int x, int y)
    {
        IntPtr hwnd = WindowFromPoint(new POINT { X = x, Y = y });
        if (hwnd == IntPtr.Zero) return;
        IntPtr root = GetAncestor(hwnd, GaRoot);
        WindowInfo? info = DescribeWindow(root != IntPtr.Zero ? root : hwnd, false);
        if (_isBlocked(info))
            throw new InvalidOperationException(
                WindowPolicy.BlockedCode + ":"
                + (info!.Process.Length > 0 ? info.Process : info.Title)
                + " - input point is on a policy-blocked window");
    }

    private void GuardForeground()
    {
        WindowInfo? fg = Foreground();
        if (_isBlocked(fg))
            throw new InvalidOperationException(
                WindowPolicy.BlockedCode + ":"
                + (fg!.Process.Length > 0 ? fg.Process : fg.Title)
                + " - foreground window is policy-blocked");
    }

    public void Click(int x, int y, string button, bool doubleClick, int holdMs)
    {
        GuardPoint(x, y);
        ClickMarker?.Invoke(x, y);
        SetCursorPos(x, y);
        Thread.Sleep(30);
        (uint down, uint up) = button switch
        {
            "right" => (MouseEventRightDown, MouseEventRightUp),
            "middle" => (MouseEventMiddleDown, MouseEventMiddleUp),
            _ => (MouseEventLeftDown, MouseEventLeftUp),
        };
        int clicks = doubleClick ? 2 : 1;
        for (int i = 0; i < clicks; i++)
        {
            SendMouse(down, 0);
            if (holdMs > 0) Thread.Sleep(Math.Clamp(holdMs, 100, 2000));
            SendMouse(up, 0);
            if (doubleClick && i == 0) Thread.Sleep(70);
        }
    }

    public void Scroll(int x, int y, int deltaX, int deltaY)
    {
        GuardPoint(x, y);
        SetCursorPos(x, y);
        Thread.Sleep(20);
        if (deltaY != 0) SendMouse(MouseEventWheel, deltaY);
        if (deltaX != 0) SendMouse(MouseEventHWheel, deltaX);
    }

    public void Drag(int fromX, int fromY, int toX, int toY)
    {
        GuardPoint(fromX, fromY);
        GuardPoint(toX, toY);
        GuardPoint((fromX + toX) / 2, (fromY + toY) / 2);
        ClickMarker?.Invoke(fromX, fromY);
        SetCursorPos(fromX, fromY);
        Thread.Sleep(40);
        SendMouse(MouseEventLeftDown, 0);
        const int steps = 14;
        for (int i = 1; i <= steps; i++)
        {
            int x = fromX + (toX - fromX) * i / steps;
            int y = fromY + (toY - fromY) * i / steps;
            SetCursorPos(x, y);
            Thread.Sleep(14);
        }
        SendMouse(MouseEventLeftUp, 0);
        ClickMarker?.Invoke(toX, toY);
    }

    public void Hover(int x, int y, int holdMs)
    {
        GuardPoint(x, y);
        ClickMarker?.Invoke(x, y);
        // Glide, not teleport: hover menus/tooltips key off mouse-move
        // events and some only arm after the cursor crosses into the
        // element. No buttons; the cursor is left parked on the point so
        // the menu stays up for the next command.
        if (GetCursorPos(out POINT from))
        {
            const int steps = 12;
            for (int i = 1; i <= steps; i++)
            {
                SetCursorPos(from.X + (x - from.X) * i / steps,
                    from.Y + (y - from.Y) * i / steps);
                Thread.Sleep(12);
            }
        }
        else SetCursorPos(x, y);
        // Dwell with micro-moves: a perfectly parked cursor lets player
        // controls auto-hide (~3s in Netflix) and the opened panel with
        // them; ±2px keeps mousemove events flowing without leaving the
        // element. Ends parked exactly on the point.
        int hold = Math.Clamp(holdMs, 0, 5000);
        for (int elapsed = 0; elapsed < hold; elapsed += 200)
        {
            Thread.Sleep(Math.Min(200, hold - elapsed));
            if (elapsed + 200 < hold)
                SetCursorPos(x + ((elapsed / 200) % 2 == 0 ? 2 : -2), y);
        }
        SetCursorPos(x, y);
    }

    public void DragSlow(int fromX, int fromY, int toX, int toY)
    {
        GuardPoint(fromX, fromY);
        GuardPoint(toX, toY);
        GuardPoint((fromX + toX) / 2, (fromY + toY) / 2);
        ClickMarker?.Invoke(fromX, fromY);
        SetCursorPos(fromX, fromY);
        Thread.Sleep(120);
        SendMouse(MouseEventLeftDown, 0);
        Thread.Sleep(90);   // let the app grab the handle before moving
        const int steps = 24;
        for (int i = 1; i <= steps; i++)
        {
            // Ease in/out along the straight track line; no vertical drift
            // off the track, which is what throws small handles.
            double t = (double)i / steps;
            double eased = t * t * (3 - 2 * t);
            SetCursorPos(
                fromX + (int)Math.Round((toX - fromX) * eased),
                fromY + (int)Math.Round((toY - fromY) * eased));
            Thread.Sleep(16);
        }
        Thread.Sleep(120);   // settle at the target before release
        SendMouse(MouseEventLeftUp, 0);
        ClickMarker?.Invoke(toX, toY);
    }

    public PixelFrame CaptureFrame()
    {
        Rectangle screen = SystemInformation.VirtualScreen;
        using var bitmap = new Bitmap(screen.Width, screen.Height);
        using (Graphics g = Graphics.FromImage(bitmap))
        {
            g.CopyFromScreen(screen.X, screen.Y, 0, 0, screen.Size);
            // Same masking as Screenshot: blocked windows are black in the
            // detection frame too, so a slider inside one is never found.
            foreach (WindowInfo win in TopLevelWindows())
            {
                if (!_isBlocked(win)) continue;
                var area = Rectangle.Intersect(
                    new Rectangle(win.X - screen.X, win.Y - screen.Y, win.W, win.H),
                    new Rectangle(0, 0, screen.Width, screen.Height));
                if (area.Width > 0 && area.Height > 0)
                    g.FillRectangle(Brushes.Black, area);
            }
        }
        var area2 = new Rectangle(0, 0, screen.Width, screen.Height);
        BitmapData data = bitmap.LockBits(area2, ImageLockMode.ReadOnly,
            PixelFormat.Format32bppArgb);
        try
        {
            var bytes = new byte[screen.Width * screen.Height * 4];
            for (int y = 0; y < screen.Height; y++)
                Marshal.Copy(data.Scan0 + y * data.Stride,
                    bytes, y * screen.Width * 4, screen.Width * 4);
            return new PixelFrame(bytes, screen.Width, screen.Height,
                screen.X, screen.Y);
        }
        finally { bitmap.UnlockBits(data); }
    }

    public void TypeText(string text)
    {
        GuardForeground();
        // KEYEVENTF_UNICODE sends the character itself: Korean, emoji and
        // symbols land without IME composition or layout guessing.
        var inputs = new List<INPUT>();
        foreach (char c in text)
        {
            if (c == '\r') continue;
            if (c == '\n')
            {
                inputs.Add(KeyInput(0x0D, false));
                inputs.Add(KeyInput(0x0D, true));
                continue;
            }
            if (c == '\t')
            {
                inputs.Add(KeyInput(0x09, false));
                inputs.Add(KeyInput(0x09, true));
                continue;
            }
            inputs.Add(UnicodeInput(c, false));
            inputs.Add(UnicodeInput(c, true));
        }
        SendInputs(inputs);
    }

    public void Key(string key) { GuardForeground(); KeyCore(key); }

    private void KeyCore(string key)
    {
        string[] parts = key.Split('+', StringSplitOptions.RemoveEmptyEntries |
            StringSplitOptions.TrimEntries);
        if (parts.Length == 0) throw new ArgumentException("empty key");
        var modifiers = new List<ushort>();
        ushort main = 0;
        foreach (string part in parts)
        {
            string p = part.ToLowerInvariant();
            switch (p)
            {
                case "ctrl": case "control": modifiers.Add(0x11); break;
                case "alt": modifiers.Add(0x12); break;
                case "shift": modifiers.Add(0x10); break;
                case "win": case "meta": case "super": modifiers.Add(0x5B); break;
                default: main = VirtualKey(p); break;
            }
        }
        var inputs = new List<INPUT>();
        foreach (ushort m in modifiers) inputs.Add(KeyInput(m, false));
        if (main != 0)
        {
            inputs.Add(KeyInput(main, false));
            inputs.Add(KeyInput(main, true));
        }
        for (int i = modifiers.Count - 1; i >= 0; i--)
            inputs.Add(KeyInput(modifiers[i], true));
        SendInputs(inputs);
    }

    private static ushort VirtualKey(string name) => name switch
    {
        "enter" or "return" => 0x0D,
        "esc" or "escape" or "back" => 0x1B,
        "tab" => 0x09,
        "space" => 0x20,
        "backspace" => 0x08,
        "delete" or "del" => 0x2E,
        "insert" or "ins" => 0x2D,
        "home" => 0x24,
        "end" => 0x23,
        "pageup" or "pgup" => 0x21,
        "pagedown" or "pgdn" => 0x22,
        "left" => 0x25,
        "up" => 0x26,
        "right" => 0x27,
        "down" => 0x28,
        "capslock" => 0x14,
        _ when name.Length == 1 => (ushort)VkKeyScan(name[0]),
        _ when name.Length >= 2 && name[0] == 'f' &&
               int.TryParse(name.Substring(1), out int f) && f is >= 1 and <= 24 =>
            (ushort)(0x70 + f - 1),
        _ => throw new ArgumentException("unknown key: " + name),
    };

    // Home is the escape action: never policy-blocked.
    public void Home() => KeyCore("win+d");
    public void Back() => Key("alt+left");

    // ------------------------------------------------------------------ open app

    public bool OpenApp(string name, out string opened, out string error)
    {
        opened = "";
        error = "";
        // 1) A running window already matches: activate it (fastest, no launch).
        foreach (WindowInfo w in TopLevelWindows())
        {
            if (Matches(name, w.Title) || Matches(name, w.Process))
            {
                if (Activate(new IntPtr(w.Handle)))
                {
                    opened = w.Title.Length > 0 ? w.Title : w.Process;
                    WaitForeground(name, 3000);
                    return true;
                }
            }
        }
        // 2) Start-menu shortcut by display name.
        string? shortcut = FindShortcut(name);
        if (shortcut != null)
        {
            try
            {
                Process.Start(new ProcessStartInfo(shortcut) { UseShellExecute = true });
                opened = Path.GetFileNameWithoutExtension(shortcut);
                WaitForeground(name, 8000);
                return true;
            }
            catch (Exception e)
            {
                error = "앱을 실행하지 못했습니다: " + e.Message;
                return false;
            }
        }
        // 3) Executable name on PATH / App Paths (notepad, calc, explorer...).
        try
        {
            Process.Start(new ProcessStartInfo(name) { UseShellExecute = true });
            opened = name;
            WaitForeground(name, 8000);
            return true;
        }
        catch (Exception)
        {
            error = "앱을 찾지 못했습니다: " + name
                + " (실행 중인 창 제목, 시작 메뉴 이름, 실행 파일명 중 하나로 불러 주세요)";
            return false;
        }
    }

    private static bool Matches(string name, string candidate) =>
        candidate.Length > 0 &&
        candidate.Contains(name, StringComparison.OrdinalIgnoreCase);

    private bool WaitForeground(string name, int timeoutMs)
    {
        long deadline = Environment.TickCount64 + timeoutMs;
        while (Environment.TickCount64 < deadline)
        {
            WindowInfo? fg = Foreground();
            if (fg != null && (Matches(name, fg.Title) || Matches(name, fg.Process)))
                return true;
            Thread.Sleep(120);
        }
        return false;
    }

    private static bool Activate(IntPtr hwnd)
    {
        if (IsIconic(hwnd)) ShowWindow(hwnd, SwRestore);
        IntPtr fg = GetForegroundWindow();
        uint fgThread = GetWindowThreadProcessId(fg, out _);
        uint thisThread = GetCurrentThreadId();
        bool attached = false;
        try
        {
            if (fgThread != thisThread)
                attached = AttachThreadInput(thisThread, fgThread, true);
            BringWindowToTop(hwnd);
            return SetForegroundWindow(hwnd);
        }
        finally
        {
            if (attached) AttachThreadInput(thisThread, fgThread, false);
        }
    }

    private string? FindShortcut(string name)
    {
        long now = Environment.TickCount64;
        if (_shortcutCache == null || now - _shortcutCacheMs > 60_000)
        {
            _shortcutCache = new List<string>();
            foreach (string root in new[]
                     {
                         Environment.GetFolderPath(Environment.SpecialFolder.CommonStartMenu),
                         Environment.GetFolderPath(Environment.SpecialFolder.StartMenu),
                     })
            {
                try
                {
                    _shortcutCache.AddRange(Directory.EnumerateFiles(
                        root, "*.lnk", SearchOption.AllDirectories));
                }
                catch (Exception) { /* unreadable folder: skip */ }
            }
            _shortcutCacheMs = now;
        }
        string? contains = null;
        foreach (string path in _shortcutCache)
        {
            string label = Path.GetFileNameWithoutExtension(path);
            if (string.Equals(label, name, StringComparison.OrdinalIgnoreCase))
                return path;
            if (contains == null && Matches(name, label)) contains = path;
        }
        return contains;
    }

    // ------------------------------------------------------------------ screenshot

    public ScreenshotResult Screenshot(double quality)
    {
        Rectangle screen = SystemInformation.VirtualScreen;
        using var bitmap = new Bitmap(screen.Width, screen.Height);
        using (Graphics g = Graphics.FromImage(bitmap))
        {
            g.CopyFromScreen(screen.X, screen.Y, 0, 0, screen.Size);
            // Mask every policy-blocked top-level window, whichever monitor
            // it is on, before the image is scaled or leaves the PC.
            foreach (WindowInfo win in TopLevelWindows())
            {
                if (!_isBlocked(win)) continue;
                var area = Rectangle.Intersect(
                    new Rectangle(win.X - screen.X, win.Y - screen.Y, win.W, win.H),
                    new Rectangle(0, 0, screen.Width, screen.Height));
                if (area.Width > 0 && area.Height > 0)
                    g.FillRectangle(Brushes.Black, area);
            }
        }
        const int maxWidth = 1600;
        double scale = screen.Width > maxWidth ? (double)maxWidth / screen.Width : 1.0;
        int imgW = (int)Math.Round(screen.Width * scale);
        int imgH = (int)Math.Round(screen.Height * scale);
        using Bitmap output = scale < 1.0
            ? new Bitmap(bitmap, imgW, imgH)
            : (Bitmap)bitmap.Clone();
        ImageCodecInfo jpeg = ImageCodecInfo.GetImageEncoders()
            .First(c => c.FormatID == ImageFormat.Jpeg.Guid);
        using var parameters = new EncoderParameters(1);
        parameters.Param[0] = new EncoderParameter(
            System.Drawing.Imaging.Encoder.Quality,
            (long)Math.Round(Math.Clamp(quality, 0.3, 0.85) * 100));
        using var stream = new MemoryStream();
        output.Save(stream, jpeg, parameters);
        return new ScreenshotResult(stream.ToArray(),
            screen.Width, screen.Height, imgW, imgH, scale);
    }

    // ------------------------------------------------------------------ P/Invoke

    private const uint MouseEventLeftDown = 0x0002, MouseEventLeftUp = 0x0004,
        MouseEventRightDown = 0x0008, MouseEventRightUp = 0x0010,
        MouseEventMiddleDown = 0x0020, MouseEventMiddleUp = 0x0040,
        MouseEventWheel = 0x0800, MouseEventHWheel = 0x1000;
    private const uint KeyEventKeyUp = 0x0002, KeyEventUnicode = 0x0004;
    private const uint EventSystemForeground = 0x0003, EventObjectFocus = 0x8005,
        EventObjectNameChange = 0x800C, EventObjectValueChange = 0x800E;
    private const uint WineventOutOfContext = 0x0000;
    private const uint GwOwner = 4, GaRoot = 2;

    [StructLayout(LayoutKind.Sequential)]
    private struct POINT { public int X, Y; }
    private const int SwRestore = 9;

    private delegate void WinEventProc(IntPtr hook, uint eventType, IntPtr hwnd,
        int idObject, int idChild, uint eventThread, uint eventTime);
    private delegate bool EnumWindowsProc(IntPtr hwnd, IntPtr lParam);

    [StructLayout(LayoutKind.Sequential)]
    private struct RECT { public int Left, Top, Right, Bottom; }

    [StructLayout(LayoutKind.Sequential)]
    private struct MOUSEINPUT
    {
        public int Dx, Dy;
        public uint MouseData, DwFlags, Time;
        public IntPtr DwExtraInfo;
    }

    [StructLayout(LayoutKind.Sequential)]
    private struct KEYBDINPUT
    {
        public ushort WVk, WScan;
        public uint DwFlags, Time;
        public IntPtr DwExtraInfo;
    }

    [StructLayout(LayoutKind.Explicit)]
    private struct INPUT
    {
        [FieldOffset(0)] public uint Type;
        [FieldOffset(8)] public MOUSEINPUT Mouse;
        [FieldOffset(8)] public KEYBDINPUT Keyboard;
    }

    private static INPUT KeyInput(ushort vk, bool up) => new()
    {
        Type = 1,
        Keyboard = new KEYBDINPUT { WVk = vk, DwFlags = up ? KeyEventKeyUp : 0 },
    };

    private static INPUT UnicodeInput(char c, bool up) => new()
    {
        Type = 1,
        Keyboard = new KEYBDINPUT
        {
            WVk = 0,
            WScan = c,
            DwFlags = KeyEventUnicode | (up ? KeyEventKeyUp : 0),
        },
    };

    private static void SendMouse(uint flags, int data)
    {
        var input = new INPUT
        {
            Type = 0,
            Mouse = new MOUSEINPUT { MouseData = unchecked((uint)data), DwFlags = flags },
        };
        SendInputs(new[] { input });
    }

    private static void SendInputs(IReadOnlyList<INPUT> inputs)
    {
        if (inputs.Count == 0) return;
        INPUT[] array = inputs.ToArray();
        uint sent = SendInput((uint)array.Length, array, Marshal.SizeOf<INPUT>());
        if (sent != array.Length)
            throw new InvalidOperationException(
                "SendInput failed (" + sent + "/" + array.Length + ", error "
                + Marshal.GetLastWin32Error() + "). 관리자 권한 창은 조작할 수 없습니다.");
    }

    [DllImport("user32.dll")] private static extern IntPtr GetForegroundWindow();
    [DllImport("user32.dll")] private static extern IntPtr WindowFromPoint(POINT point);
    [DllImport("user32.dll")] private static extern IntPtr GetAncestor(IntPtr hwnd, uint flags);
    [DllImport("user32.dll")] private static extern bool EnumWindows(
        EnumWindowsProc callback, IntPtr lParam);
    [DllImport("user32.dll")] private static extern bool IsWindowVisible(IntPtr hwnd);
    [DllImport("user32.dll")] private static extern IntPtr GetWindow(IntPtr hwnd, uint cmd);
    [DllImport("user32.dll", CharSet = CharSet.Unicode)]
    private static extern int GetWindowText(IntPtr hwnd, System.Text.StringBuilder text, int max);
    [DllImport("user32.dll", CharSet = CharSet.Unicode)]
    private static extern int GetWindowTextLength(IntPtr hwnd);
    [DllImport("user32.dll")]
    private static extern uint GetWindowThreadProcessId(IntPtr hwnd, out uint processId);
    [DllImport("user32.dll")] private static extern bool GetWindowRect(IntPtr hwnd, out RECT rect);
    [DllImport("user32.dll")] private static extern bool SetForegroundWindow(IntPtr hwnd);
    [DllImport("user32.dll")] private static extern bool BringWindowToTop(IntPtr hwnd);
    [DllImport("user32.dll")] private static extern bool ShowWindow(IntPtr hwnd, int cmd);
    [DllImport("user32.dll")] private static extern bool IsIconic(IntPtr hwnd);
    [DllImport("user32.dll")]
    private static extern bool AttachThreadInput(uint attach, uint attachTo, bool fAttach);
    [DllImport("kernel32.dll")] private static extern uint GetCurrentThreadId();
    [DllImport("user32.dll")] private static extern bool SetCursorPos(int x, int y);
    [DllImport("user32.dll")] private static extern bool GetCursorPos(out POINT point);
    [DllImport("user32.dll", SetLastError = true)]
    private static extern uint SendInput(uint count, INPUT[] inputs, int size);
    [DllImport("user32.dll", CharSet = CharSet.Unicode)]
    private static extern short VkKeyScan(char ch);
    [DllImport("user32.dll")]
    private static extern IntPtr SetWinEventHook(uint eventMin, uint eventMax,
        IntPtr module, WinEventProc proc, uint processId, uint threadId, uint flags);
}
