using System.Diagnostics;
using System.Runtime.InteropServices;
using MuseDive.Core;

namespace MuseDive.Linux;

/// <summary>
/// IDesktop on X11 (KDE Plasma X11 session): window list/foreground via
/// EWMH properties, input via XTest, screenshot via XGetImage.
/// Capture items are the foreground app's AT-SPI accessible tree (real
/// button/text labels + centres) plus the top-level windows; apps with
/// no AT-SPI tree fall back to window titles only. Coordinate
/// tap/swipe/type/key and screenshot work on the real screen.
/// </summary>
internal sealed class X11Desktop : IDesktop
{
    private const string X11 = "libX11.so.6";
    private const string Xtst = "libXtst.so.6";

    [DllImport(X11)] private static extern IntPtr XOpenDisplay(string? name);
    [DllImport(X11)] private static extern int XCloseDisplay(IntPtr d);
    [DllImport(X11)] private static extern IntPtr XDefaultRootWindow(IntPtr d);
    [DllImport(X11)] private static extern int XDefaultScreen(IntPtr d);
    [DllImport(X11)] private static extern int XDisplayWidth(IntPtr d, int s);
    [DllImport(X11)] private static extern int XDisplayHeight(IntPtr d, int s);
    [DllImport(X11)] private static extern IntPtr XInternAtom(IntPtr d, string name, bool onlyIfExists);
    [DllImport(X11)] private static extern int XGetWindowProperty(IntPtr d, IntPtr w, IntPtr prop,
        long offset, long length, bool delete, IntPtr reqType, out IntPtr actualType,
        out int actualFormat, out ulong nItems, out ulong bytesAfter, out IntPtr data);
    [DllImport(X11)] private static extern int XFree(IntPtr p);
    [DllImport(X11)] private static extern int XGetGeometry(IntPtr d, IntPtr w, out IntPtr root,
        out int x, out int y, out uint width, out uint height, out uint border, out uint depth);
    [DllImport(X11)] private static extern bool XTranslateCoordinates(IntPtr d, IntPtr src, IntPtr dst,
        int srcX, int srcY, out int dstX, out int dstY, out IntPtr child);
    [DllImport(X11)] private static extern int XFlush(IntPtr d);
    [DllImport(X11)] private static extern int XSync(IntPtr d, bool discard);
    [DllImport(X11)] private static extern byte XKeysymToKeycode(IntPtr d, IntPtr keysym);
    [DllImport(X11)] private static extern IntPtr XStringToKeysym(string s);
    [DllImport(X11)] private static extern int XDisplayKeycodes(IntPtr d, out int min, out int max);
    [DllImport(X11)] private static extern IntPtr XGetKeyboardMapping(IntPtr d, byte first, int count, out int per);
    [DllImport(X11)] private static extern int XChangeKeyboardMapping(IntPtr d, int first, int per, IntPtr[] keysyms, int count);
    [DllImport(X11)] private static extern int XSendEvent(IntPtr d, IntPtr w, bool propagate, long mask, ref XClientMessageEvent ev);
    [DllImport(X11)] private static extern IntPtr XGetImage(IntPtr d, IntPtr w, int x, int y, uint width, uint height, ulong planeMask, int format);
    [DllImport(X11)] private static extern int XDestroyImage(IntPtr img);
    [DllImport(X11)] private static extern IntPtr XCreateSimpleWindow(IntPtr d, IntPtr parent, int x, int y, uint w, uint h, uint border, ulong borderPixel, ulong bg);
    [DllImport(X11)] private static extern int XMapWindow(IntPtr d, IntPtr w);
    [DllImport(X11)] private static extern int XDestroyWindow(IntPtr d, IntPtr w);
    [DllImport(X11)] private static extern IntPtr XCreateGC(IntPtr d, IntPtr w, ulong mask, IntPtr values);
    [DllImport(X11)] private static extern int XFreeGC(IntPtr d, IntPtr gc);
    [DllImport(X11)] private static extern int XSetForeground(IntPtr d, IntPtr gc, ulong pixel);
    [DllImport(X11)] private static extern int XDrawArc(IntPtr d, IntPtr w, IntPtr gc, int x, int y, uint width, uint height, int a1, int a2);
    [DllImport(X11)] private static extern int XSetWindowAttributes(IntPtr d, IntPtr w, ulong mask, ref XWindowAttrs attrs);
    [DllImport(X11)] private static extern IntPtr XSetErrorHandler(ErrorHandler handler);

    private delegate int ErrorHandler(IntPtr display, IntPtr errorEvent);
    private static readonly ErrorHandler IgnoreXError = (_, _) => 0;

    [DllImport(Xtst)] private static extern int XTestFakeMotionEvent(IntPtr d, int screen, int x, int y, ulong delay);
    [DllImport(Xtst)] private static extern int XTestFakeButtonEvent(IntPtr d, uint button, bool press, ulong delay);
    [DllImport(Xtst)] private static extern int XTestFakeKeyEvent(IntPtr d, uint keycode, bool press, ulong delay);

    [StructLayout(LayoutKind.Sequential)]
    private struct XClientMessageEvent
    {
        public int type; public ulong serial; public bool send_event;
        public IntPtr display; public IntPtr window; public IntPtr message_type;
        public int format;
        public long data0, data1, data2, data3, data4;
    }

    [StructLayout(LayoutKind.Sequential)]
    private struct XWindowAttrs
    {
        public IntPtr background_pixmap; public ulong background_pixel;
        public IntPtr border_pixmap; public ulong border_pixel;
        public int bit_gravity; public int win_gravity; public int backing_store;
        public ulong backing_planes; public ulong backing_pixel;
        public bool save_under; public long event_mask; public long do_not_propagate_mask;
        public bool override_redirect; public IntPtr colormap; public IntPtr cursor;
    }

    [StructLayout(LayoutKind.Sequential)]
    private struct XImage
    {
        public int width, height, xoffset, format;
        public IntPtr data;
        public int byte_order, bitmap_unit, bitmap_bit_order, bitmap_pad, depth;
        public int bytes_per_line, bits_per_pixel;
        public ulong red_mask, green_mask, blue_mask;
        public IntPtr obdata;
        public IntPtr f1, f2, f3, f4, f5, f6, f7, f8, f9, f10, f11, f12;
    }

    private readonly object _lock = new();
    private IntPtr _dpy;
    private string _displayName = ":0";

    private IntPtr Dpy
    {
        get
        {
            if (_dpy == IntPtr.Zero)
            {
                _displayName = Environment.GetEnvironmentVariable("DISPLAY") is { Length: > 0 } d ? d : ":0";
                _dpy = XOpenDisplay(_displayName);
                // Stale window ids (closed between list and read) must not
                // kill the process via the default fatal X error handler.
                if (_dpy != IntPtr.Zero) XSetErrorHandler(IgnoreXError);
                if (_dpy == IntPtr.Zero)
                    throw new InvalidOperationException("X11 display를 열 수 없습니다: " + _displayName);
            }
            return _dpy;
        }
    }

    private readonly Dictionary<string, IntPtr> _atoms = new();
    private IntPtr Atom(string name)
    {
        if (!_atoms.TryGetValue(name, out IntPtr atom))
            _atoms[name] = atom = XInternAtom(Dpy, name, false);
        return atom;
    }
    private IntPtr Root => XDefaultRootWindow(Dpy);

    private byte[]? GetProp(IntPtr w, string name, out int format)
    {
        format = 0;
        if (w == IntPtr.Zero) return null;
        int rc = XGetWindowProperty(Dpy, w, Atom(name), 0, 1 << 20, false, IntPtr.Zero,
            out _, out format, out ulong n, out _, out IntPtr data);
        if (rc != 0 || data == IntPtr.Zero || n == 0) { if (data != IntPtr.Zero) XFree(data); return null; }
        int bytes = (int)n * (format / 8);
        var buf = new byte[bytes];
        Marshal.Copy(data, buf, 0, bytes);
        XFree(data);
        return buf;
    }

    private string GetStringProp(IntPtr w, string name)
    {
        byte[]? b = GetProp(w, name, out _);
        if (b == null) return "";
        int len = Array.IndexOf(b, (byte)0);
        return System.Text.Encoding.UTF8.GetString(b, 0, len < 0 ? b.Length : len);
    }

    private long GetLongProp(IntPtr w, string name)
    {
        byte[]? b = GetProp(w, name, out int fmt);
        if (b == null || b.Length < fmt / 8) return 0;
        return fmt == 32 ? BitConverter.ToUInt32(b, 0) : BitConverter.ToInt64(b, 0);
    }

    private string ProcessName(long pid)
    {
        if (pid <= 0) return "";
        try
        {
            string comm = File.ReadAllText($"/proc/{pid}/comm").Trim();
            return comm;
        }
        catch { return ""; }
    }

    private WindowInfo? Describe(IntPtr w, IntPtr active)
    {
        string title = GetStringProp(w, "_NET_WM_NAME");
        if (title.Length == 0) title = GetStringProp(w, "WM_NAME");
        long pid = GetLongProp(w, "_NET_WM_PID");
        if (XGetGeometry(Dpy, w, out _, out _, out _, out uint width, out uint height, out _, out _) == 0)
            return null;
        XTranslateCoordinates(Dpy, w, Root, 0, 0, out int ax, out int ay, out _);
        return new WindowInfo(title, ProcessName(pid), w == active, ax, ay, (int)width, (int)height, (long)w);
    }

    private List<WindowInfo> Windows()
    {
        var list = new List<WindowInfo>();
        IntPtr active = (IntPtr)GetLongProp(Root, "_NET_ACTIVE_WINDOW");
        byte[]? b = GetProp(Root, "_NET_CLIENT_LIST", out int fmt);
        if (b == null) return list;
        int size = fmt / 8;
        for (int i = 0; i + size <= b.Length; i += size)
        {
            long id = size == 4 ? BitConverter.ToUInt32(b, i) : BitConverter.ToInt64(b, i);
            if (Describe((IntPtr)id, active) is { } info && info.Title.Length > 0)
                list.Add(info);
        }
        return list;
    }

    public WindowInfo? Foreground()
    {
        lock (_lock)
        {
            IntPtr active = (IntPtr)GetLongProp(Root, "_NET_ACTIVE_WINDOW");
            return active == IntPtr.Zero ? null : Describe(active, active);
        }
    }

    public Snapshot Capture()
    {
        lock (_lock)
        {
            var sw = Stopwatch.StartNew();
            if (Environment.GetEnvironmentVariable("MUSEDIVE_ATSPI_DEBUG") == "1")
                Console.Error.WriteLine("[capture] windows start");
            var windows = Windows();
            if (Environment.GetEnvironmentVariable("MUSEDIVE_ATSPI_DEBUG") == "1")
                Console.Error.WriteLine($"[capture] windows={windows.Count} {sw.ElapsedMilliseconds}ms");
            // Active window may be the desktop/panel (no title, filtered out
            // of the window list); keep it as foreground so its AT-SPI tree
            // (taskbar, widgets) is still readable.
            var fg = windows.FirstOrDefault(w => w.Active) ?? Foreground();
            int s = XDefaultScreen(Dpy);
            var items = windows.Select(w => new TextItem(
                w.Title, w.X + w.W / 2, w.Y + w.H / 2, w.W, w.H,
                Clickable: true, Id: w.Handle.ToString(), ControlType: "Window")).ToList();
            if (fg != null)
            {
                long pid = GetLongProp((IntPtr)fg.Handle, "_NET_WM_PID");
                if (Environment.GetEnvironmentVariable("MUSEDIVE_ATSPI_DEBUG") == "1")
                    Console.Error.WriteLine($"[capture] fg={fg.Title} pid={pid}");
                items.AddRange(AtspiTree.CaptureItems(pid, fg.Title));
                if (Environment.GetEnvironmentVariable("MUSEDIVE_ATSPI_DEBUG") == "1")
                    Console.Error.WriteLine($"[capture] items={items.Count} {sw.ElapsedMilliseconds}ms");
            }
            return new Snapshot(XDisplayWidth(Dpy, s), XDisplayHeight(Dpy, s),
                fg, windows, items, true, sw.ElapsedMilliseconds, 0);
        }
    }

    public bool WaitQuiet(int quietMs, int timeoutMs, CancellationToken cancel)
    {
        var sw = Stopwatch.StartNew();
        string last = "";
        long quietSince = 0;
        while (sw.ElapsedMilliseconds < timeoutMs && !cancel.IsCancellationRequested)
        {
            string cur;
            lock (_lock)
            {
                var fg = Foreground();
                cur = (fg?.Handle ?? 0) + "|" + (fg?.Title ?? "");
            }
            if (cur != last) { last = cur; quietSince = sw.ElapsedMilliseconds; }
            else if (sw.ElapsedMilliseconds - quietSince >= quietMs) return true;
            Thread.Sleep(30);
        }
        return false;
    }

    private void MoveTo(int x, int y)
    {
        XTestFakeMotionEvent(Dpy, -1, x, y, 0);
        XFlush(Dpy);
    }

    public event Action<int, int>? ClickMarker;

    public void Click(int x, int y, string button, bool doubleClick, int holdMs)
    {
        lock (_lock)
        {
            uint btn = button switch { "right" => 3u, "middle" => 2u, _ => 1u };
            MoveTo(x, y);
            Thread.Sleep(10);
            XTestFakeButtonEvent(Dpy, btn, true, 0); XFlush(Dpy);
            if (holdMs > 0) Thread.Sleep(holdMs);
            XTestFakeButtonEvent(Dpy, btn, false, 0); XFlush(Dpy);
            if (doubleClick)
            {
                Thread.Sleep(80);
                XTestFakeButtonEvent(Dpy, btn, true, 0); XFlush(Dpy);
                XTestFakeButtonEvent(Dpy, btn, false, 0); XFlush(Dpy);
            }
            ClickMarker?.Invoke(x, y);
        }
    }

    public void Scroll(int x, int y, int deltaX, int deltaY)
    {
        lock (_lock)
        {
            MoveTo(x, y);
            void Wheel(uint btn, int notches)
            {
                for (int i = 0; i < Math.Abs(notches); i++)
                {
                    XTestFakeButtonEvent(Dpy, btn, true, 0);
                    XTestFakeButtonEvent(Dpy, btn, false, 0);
                }
            }
            // Windows delta: 120 = one notch, positive = up/right.
            Wheel(deltaY >= 0 ? 4u : 5u, deltaY / 120 == 0 && deltaY != 0 ? Math.Sign(deltaY) : deltaY / 120);
            Wheel(deltaX >= 0 ? 7u : 6u, deltaX / 120 == 0 && deltaX != 0 ? Math.Sign(deltaX) : deltaX / 120);
            XFlush(Dpy);
        }
    }

    public void Drag(int fromX, int fromY, int toX, int toY)
    {
        lock (_lock)
        {
            MoveTo(fromX, fromY);
            Thread.Sleep(50);
            XTestFakeButtonEvent(Dpy, 1, true, 0); XFlush(Dpy);
            for (int i = 1; i <= 20; i++)
            {
                MoveTo(fromX + (toX - fromX) * i / 20, fromY + (toY - fromY) * i / 20);
                Thread.Sleep(15);
            }
            XTestFakeButtonEvent(Dpy, 1, false, 0); XFlush(Dpy);
            ClickMarker?.Invoke(toX, toY);
        }
    }

    public void Hover(int x, int y, int holdMs)
    {
        lock (_lock)
        {
            // Glide in from the left in steps so hover menus arm on the
            // mouse-move events; leave the cursor parked on the point.
            for (int i = 0; i <= 12; i++)
            {
                MoveTo(x - 24 + 24 * i / 12, y);
                Thread.Sleep(12);
            }
            int hold = Math.Clamp(holdMs, 0, 5000);
            for (int elapsed = 0; elapsed < hold; elapsed += 200)
            {
                Thread.Sleep(Math.Min(200, hold - elapsed));
                if (elapsed + 200 < hold)
                    MoveTo(x + ((elapsed / 200) % 2 == 0 ? 2 : -2), y);
            }
            MoveTo(x, y);
            ClickMarker?.Invoke(x, y);
        }
    }

    public void DragSlow(int fromX, int fromY, int toX, int toY)
    {
        lock (_lock)
        {
            MoveTo(fromX, fromY);
            Thread.Sleep(120);
            XTestFakeButtonEvent(Dpy, 1, true, 0); XFlush(Dpy);
            Thread.Sleep(90);
            for (int i = 1; i <= 24; i++)
            {
                double t = i / 24.0;
                double eased = t * t * (3 - 2 * t);
                MoveTo(fromX + (int)Math.Round((toX - fromX) * eased),
                    fromY + (int)Math.Round((toY - fromY) * eased));
                Thread.Sleep(16);
            }
            Thread.Sleep(120);
            XTestFakeButtonEvent(Dpy, 1, false, 0); XFlush(Dpy);
            ClickMarker?.Invoke(toX, toY);
        }
    }

    public PixelFrame CaptureFrame()
    {
        lock (_lock)
        {
            int s = XDefaultScreen(Dpy);
            int w = XDisplayWidth(Dpy, s), h = XDisplayHeight(Dpy, s);
            IntPtr imgPtr = XGetImage(Dpy, Root, 0, 0, (uint)w, (uint)h,
                ulong.MaxValue, 2);   // ZPixmap
            if (imgPtr == IntPtr.Zero)
                throw new InvalidOperationException("프레임 캡처 실패");
            try
            {
                var img = Marshal.PtrToStructure<XImage>(imgPtr);
                int bpp = img.bits_per_pixel / 8;
                var bytes = new byte[w * h * 4];
                var raw = new byte[img.bytes_per_line * h];
                Marshal.Copy(img.data, raw, 0, raw.Length);
                Parallel.For(0, h, y =>
                {
                    int src = y * img.bytes_per_line;
                    int dst = y * w * 4;
                    for (int x = 0; x < w; x++)
                    {
                        int o = src + x * bpp;
                        bytes[dst] = raw[o];
                        bytes[dst + 1] = raw[o + 1];
                        bytes[dst + 2] = raw[o + 2];
                        bytes[dst + 3] = 255;
                        dst += 4;
                    }
                });
                return new PixelFrame(bytes, w, h, 0, 0);
            }
            finally { XDestroyImage(imgPtr); }
        }
    }

    private void FakeKey(uint keycode, bool press)
    {
        XTestFakeKeyEvent(Dpy, keycode, press, 0);
        XFlush(Dpy);
    }

    private uint KeycodeFor(string keysymName)
    {
        IntPtr ks = XStringToKeysym(keysymName);
        return ks == IntPtr.Zero ? 0u : XKeysymToKeycode(Dpy, ks);
    }

    public void TypeText(string text)
    {
        lock (_lock)
        {
            foreach (char ch in text)
            {
                if (ch == '\n') { PressCombo("Return"); continue; }
                if (ch == '\t') { PressCombo("Tab"); continue; }
                string name = ch switch
                {
                    ' ' => "space", '!' => "exclam", '"' => "quotedbl", '#' => "numbersign",
                    '$' => "dollar", '%' => "percent", '&' => "ampersand", '\'' => "apostrophe",
                    '(' => "parenleft", ')' => "parenright", '*' => "asterisk", '+' => "plus",
                    ',' => "comma", '-' => "minus", '.' => "period", '/' => "slash",
                    ':' => "colon", ';' => "semicolon", '<' => "less", '=' => "equal",
                    '>' => "greater", '?' => "question", '@' => "at", '[' => "bracketleft",
                    '\\' => "backslash", ']' => "bracketright", '^' => "asciicircum",
                    '_' => "underscore", '`' => "grave", '{' => "braceleft", '|' => "bar",
                    '}' => "braceright", '~' => "asciitilde",
                    _ => ch.ToString(),
                };
                IntPtr ks = XStringToKeysym(name);
                uint kc = ks == IntPtr.Zero ? 0u : XKeysymToKeycode(Dpy, ks);
                bool shift = char.IsUpper(ch) || "!@#$%^&*()_+{}|:\"<>?~".Contains(ch);
                if (kc == 0)
                {
                    TypeUnicode(ch);
                    continue;
                }
                uint shiftKc = KeycodeFor("Shift_L");
                if (shift && shiftKc != 0) FakeKey(shiftKc, true);
                FakeKey(kc, true); FakeKey(kc, false);
                if (shift && shiftKc != 0) FakeKey(shiftKc, false);
                Thread.Sleep(5);
            }
        }
    }

    /// <summary>xdotool-style: remap a spare keycode to the Unicode keysym, tap, restore.</summary>
    private void TypeUnicode(char ch)
    {
        XDisplayKeycodes(Dpy, out int min, out int max);
        int spare = max - 1;
        IntPtr orig = XGetKeyboardMapping(Dpy, (byte)spare, 1, out int per);
        var saved = new IntPtr[per];
        Marshal.Copy(orig, saved, 0, per);
        XFree(orig);
        var mapped = new IntPtr[per];
        mapped[0] = (IntPtr)(0x01000000 | ch);
        XChangeKeyboardMapping(Dpy, spare, per, mapped, 1);
        XSync(Dpy, false);
        FakeKey((uint)spare, true); FakeKey((uint)spare, false);
        XChangeKeyboardMapping(Dpy, spare, per, saved, 1);
        XSync(Dpy, false);
    }

    private void PressCombo(string combo)
    {
        string[] parts = combo.Split('+', StringSplitOptions.TrimEntries);
        var codes = new List<uint>();
        foreach (string p in parts)
        {
            string name = p.ToLowerInvariant() switch
            {
                "ctrl" or "control" => "Control_L",
                "alt" => "Alt_L",
                "shift" => "Shift_L",
                "win" or "super" or "meta" => "Super_L",
                "enter" => "Return",
                "esc" => "Escape",
                "del" => "Delete",
                "pgup" => "Prior",
                "pgdn" => "Next",
                "left" => "Left", "right" => "Right", "up" => "Up", "down" => "Down",
                "home" => "Home", "end" => "End", "tab" => "Tab",
                "backspace" => "BackSpace", "space" => "space",
                _ => p.Length == 1 ? p : char.ToUpperInvariant(p[0]) + p[1..],
            };
            uint kc = KeycodeFor(name);
            if (kc == 0) throw new InvalidOperationException("알 수 없는 키: " + p);
            codes.Add(kc);
        }
        foreach (uint kc in codes) FakeKey(kc, true);
        Thread.Sleep(30);
        for (int i = codes.Count - 1; i >= 0; i--) FakeKey(codes[i], false);
    }

    public void Key(string key)
    {
        lock (_lock) PressCombo(key);
    }

    private void Activate(IntPtr w)
    {
        var ev = new XClientMessageEvent
        {
            type = 33, // ClientMessage
            window = w,
            message_type = Atom("_NET_ACTIVE_WINDOW"),
            format = 32,
            data0 = 1, // source: application
            data1 = 0,
        };
        XSendEvent(Dpy, Root, false, (1L << 19) | (1L << 20), ref ev); // SubstructureRedirect|Notify
        XFlush(Dpy);
    }

    public bool OpenApp(string name, out string opened, out string error)
    {
        opened = ""; error = "";
        lock (_lock)
        {
            var windows = Windows();
            var match = windows.FirstOrDefault(w =>
                w.Title.Contains(name, StringComparison.OrdinalIgnoreCase) ||
                w.Process.Equals(name, StringComparison.OrdinalIgnoreCase));
            if (match != null)
            {
                Activate((IntPtr)match.Handle);
                opened = match.Title;
                return true;
            }
        }
        // .desktop search
        string[] dirs =
        {
            Path.Combine(Environment.GetFolderPath(Environment.SpecialFolder.UserProfile), ".local/share/applications"),
            "/usr/share/applications", "/var/lib/flatpak/exports/share/applications",
        };
        foreach (string dir in dirs)
        {
            if (!Directory.Exists(dir)) continue;
            foreach (string file in Directory.EnumerateFiles(dir, "*.desktop"))
            {
                string? appName = null, exec = null;
                foreach (string line in File.ReadLines(file))
                {
                    if (line.StartsWith("Name=") && appName == null) appName = line[5..];
                    if (line.StartsWith("Exec=") && exec == null) exec = line[5..];
                }
                if (appName == null || exec == null) continue;
                if (!appName.Contains(name, StringComparison.OrdinalIgnoreCase) &&
                    !Path.GetFileNameWithoutExtension(file).Contains(name, StringComparison.OrdinalIgnoreCase))
                    continue;
                string cmd = System.Text.RegularExpressions.Regex.Replace(exec, "%[a-zA-Z]", "").Trim();
                try
                {
                    var psi = new ProcessStartInfo("/bin/sh", "-c \"" + cmd.Replace("\"", "\\\"") + "\"")
                    {
                        UseShellExecute = false,
                    };
                    psi.Environment["DISPLAY"] = _displayName;
                    Process.Start(psi);
                    opened = appName;
                    return true;
                }
                catch (Exception e) { error = e.Message; return false; }
            }
        }
        error = "앱을 찾지 못했습니다: " + name;
        return false;
    }

    public void Home()
    {
        lock (_lock)
        {
            var ev = new XClientMessageEvent
            {
                type = 33, window = Root,
                message_type = Atom("_NET_SHOWING_DESKTOP"),
                format = 32, data0 = 1,
            };
            XSendEvent(Dpy, Root, false, (1L << 19) | (1L << 20), ref ev);
            XFlush(Dpy);
        }
    }

    public void Back()
    {
        lock (_lock) PressCombo("alt+Left");
    }

    public ScreenshotResult Screenshot(double quality)
    {
        lock (_lock)
        {
            int s = XDefaultScreen(Dpy);
            int w = XDisplayWidth(Dpy, s), h = XDisplayHeight(Dpy, s);
            IntPtr imgPtr = XGetImage(Dpy, Root, 0, 0, (uint)w, (uint)h, ulong.MaxValue, 2); // ZPixmap
            if (imgPtr == IntPtr.Zero) throw new InvalidOperationException("스크린샷 실패");
            try
            {
                var img = Marshal.PtrToStructure<XImage>(imgPtr);
                byte[] header = System.Text.Encoding.ASCII.GetBytes($"P6\n{w} {h}\n255\n");
                var ppm = new byte[header.Length + w * h * 3];
                header.CopyTo(ppm, 0);
                int bpp = img.bits_per_pixel / 8;
                int stride = img.bytes_per_line;
                IntPtr data = img.data;
                // One bulk copy + parallel BGR->RGB pack (was per-row copies).
                var raw = new byte[stride * h];
                Marshal.Copy(data, raw, 0, raw.Length);
                Parallel.For(0, h, y =>
                {
                    int src = y * stride;
                    int dst = header.Length + y * w * 3;
                    for (int x = 0; x < w; x++)
                    {
                        int o = src + x * bpp;
                        ppm[dst] = raw[o + 2];
                        ppm[dst + 1] = raw[o + 1];
                        ppm[dst + 2] = raw[o];
                        dst += 3;
                    }
                });
                byte[] jpeg = ToJpeg(ppm, quality);
                return new ScreenshotResult(jpeg, w, h, w, h, 1.0);
            }
            finally { XDestroyImage(imgPtr); }
        }
    }

    private static byte[] ToJpeg(byte[] ppm, double quality)
    {
        try
        {
            var psi = new ProcessStartInfo("convert",
                $"ppm:- -quality {Math.Clamp((int)(quality * 100), 10, 100)} jpg:-")
            {
                RedirectStandardInput = true,
                RedirectStandardOutput = true,
                UseShellExecute = false,
            };
            using var p = Process.Start(psi)!;
            p.StandardInput.BaseStream.Write(ppm, 0, ppm.Length);
            p.StandardInput.Close();
            using var ms = new MemoryStream();
            p.StandardOutput.BaseStream.CopyTo(ms);
            p.WaitForExit(10000);
            if (ms.Length > 0) return ms.ToArray();
        }
        catch { /* fall through to PPM bytes */ }
        return ppm;
    }

    /// <summary>Orange ring at the click point, ~400 ms (no-stealth rule).</summary>
    public void ShowRing(int x, int y)
    {
        Task.Run(() =>
        {
            lock (_lock)
            {
                try
                {
                    int size = 56;
                    IntPtr win = XCreateSimpleWindow(Dpy, Root, x - size / 2, y - size / 2,
                        (uint)size, (uint)size, 0, 0, 0xFF8000);
                    var attrs = new XWindowAttrs { override_redirect = true };
                    XSetWindowAttributes(Dpy, win, 1UL << 9, ref attrs); // CWOverrideRedirect
                    XMapWindow(Dpy, win);
                    IntPtr gc = XCreateGC(Dpy, win, 0, IntPtr.Zero);
                    XSetForeground(Dpy, gc, 0xFFFFFF);
                    XDrawArc(Dpy, win, gc, 4, 4, (uint)(size - 8), (uint)(size - 8), 0, 360 * 64);
                    XFlush(Dpy);
                    Thread.Sleep(400);
                    XFreeGC(Dpy, gc);
                    XDestroyWindow(Dpy, win);
                    XFlush(Dpy);
                }
                catch { /* marker is best-effort */ }
            }
        });
    }
}
