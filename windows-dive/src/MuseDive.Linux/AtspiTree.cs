using System.Diagnostics;
using System.Runtime.InteropServices;
using MuseDive.Core;

namespace MuseDive.Linux;

/// <summary>
/// AT-SPI accessibility-tree reader (the Linux counterpart of Windows UI
/// Automation). Walks the foreground application's accessible tree via
/// libatspi and returns labelled elements with screen-coordinate centres,
/// so Capture items carry real button/text labels and label TAP works.
/// Apps without an AT-SPI bridge (some Electron builds, canvas UIs) simply
/// yield no items; the caller falls back to window-title items.
/// </summary>
internal static class AtspiTree
{
    private const string Atspi = "libatspi.so.0";
    private const string Glib = "libglib-2.0.so.0";
    private const string GObject = "libgobject-2.0.so.0";

    [DllImport(Atspi)] private static extern int atspi_init();
    [DllImport(Atspi)] private static extern void atspi_set_timeout(int val, int startupTime);
    [DllImport(Atspi)] private static extern IntPtr atspi_get_desktop(int index);
    [DllImport(Atspi)] private static extern int atspi_accessible_get_child_count(IntPtr acc);
    [DllImport(Atspi)] private static extern IntPtr atspi_accessible_get_child_at_index(IntPtr acc, int index);
    [DllImport(Atspi)] private static extern IntPtr atspi_accessible_get_name(IntPtr acc);
    [DllImport(Atspi)] private static extern IntPtr atspi_accessible_get_role_name(IntPtr acc);
    [DllImport(Atspi)] private static extern int atspi_accessible_get_process_id(IntPtr acc);
    [DllImport(Atspi)] private static extern IntPtr atspi_accessible_get_state_set(IntPtr acc);
    [DllImport(Atspi)] private static extern bool atspi_state_set_contains(IntPtr set, int state);
    [DllImport(Atspi)] private static extern IntPtr atspi_accessible_get_component_iface(IntPtr acc);
    [DllImport(Atspi)] private static extern IntPtr atspi_accessible_get_text_iface(IntPtr acc);
    [DllImport(Atspi)] private static extern IntPtr atspi_accessible_get_action_iface(IntPtr acc);
    [DllImport(Atspi)] private static extern IntPtr atspi_component_get_extents(IntPtr comp, int coordType);
    [DllImport(Atspi)] private static extern int atspi_text_get_character_count(IntPtr text);
    [DllImport(Atspi)] private static extern IntPtr atspi_text_get_text(IntPtr text, int startOffset, int endOffset);
    [DllImport(Atspi)] private static extern int atspi_action_get_n_actions(IntPtr action);

    [DllImport(Glib)] private static extern void g_free(IntPtr p);
    [DllImport(GObject)] private static extern void g_object_unref(IntPtr p);

    // AtspiStateType values (atspi-constants.h).
    private const int StateChecked = 4;
    private const int StateEditable = 7;
    private const int StateFocused = 12;
    private const int StateSelectable = 22;
    private const int StateSelected = 23;
    private const int StateSensitive = 24;
    private const int StateShowing = 25;
    private const int StateVisible = 30;
    private const int StateCheckable = 41;

    private const int CoordScreen = 0; // ATSPI_COORD_TYPE_SCREEN

    private static int _initState; // 0 unknown, 1 ok, -1 unavailable
    private static readonly object InitLock = new();

    private static bool EnsureInit()
    {
        lock (InitLock)
        {
            if (_initState != 0) return _initState > 0;
            try
            {
                // atspi_init otherwise asks the session bus for the a11y
                // address and can block there; point it at the well-known
                // socket directly when present.
                if (Environment.GetEnvironmentVariable("AT_SPI_BUS_ADDRESS") is not { Length: > 0 })
                {
                    string runtime = Environment.GetEnvironmentVariable("XDG_RUNTIME_DIR") ?? "";
                    string socket = Path.Combine(runtime, "at-spi", "bus_0");
                    if (runtime.Length > 0 && File.Exists(socket))
                        Environment.SetEnvironmentVariable("AT_SPI_BUS_ADDRESS", "unix:path=" + socket);
                }
                atspi_set_timeout(700, 1500);
                _initState = atspi_init() >= 0 ? 1 : -1;
                if (_initState > 0) atspi_set_timeout(700, 1500);
            }
            catch { _initState = -1; }
            return _initState > 0;
        }
    }

    private static string TakeString(IntPtr p)
    {
        if (p == IntPtr.Zero) return "";
        try { return Marshal.PtrToStringUTF8(p) ?? ""; }
        finally { g_free(p); }
    }

    private static void Unref(IntPtr p)
    {
        if (p != IntPtr.Zero) g_object_unref(p);
    }

    /// <summary>
    /// Items from the accessible tree of the app owning the foreground
    /// window (matched by pid, then by window title). Empty when AT-SPI
    /// is unavailable or the app exposes no tree.
    /// </summary>
    /// <summary>
    /// CaptureItems in a child process with a hard deadline. libatspi is
    /// not safe to call from a worker thread (it can block or crash when
    /// an app is wedged, e.g. a spinning plasmashell), so the walk runs
    /// in a child process and is killed on timeout. The child is kept
    /// resident (`--atspi-worker`) so repeat captures skip the ~140 ms
    /// .NET start + atspi_init cost; it is respawned after any failure.
    /// A 250 ms cache covers back-to-back plan steps on the same window.
    /// </summary>
    private static readonly object WorkerLock = new();
    private static Process? _worker;
    private static (long Pid, string Title, long AtMs, List<TextItem> Items)? _cache;

    public static List<TextItem> CaptureItems(long foregroundPid, string foregroundTitle)
    {
        lock (WorkerLock)
        {
            long now = Environment.TickCount64;
            if (_cache is { } c && c.Pid == foregroundPid && c.Title == foregroundTitle
                && now - c.AtMs < 250)
                return c.Items;
            var items = CaptureViaWorker(foregroundPid, foregroundTitle);
            _cache = (foregroundPid, foregroundTitle, Environment.TickCount64, items);
            return items;
        }
    }

    private static Process? StartWorker()
    {
        try
        {
            string exe = Environment.ProcessPath ?? "musedive-linux";
            var psi = new ProcessStartInfo(exe)
            {
                RedirectStandardInput = true,
                RedirectStandardOutput = true,
                RedirectStandardError = true,
                UseShellExecute = false,
            };
            psi.ArgumentList.Add("--atspi-worker");
            string runtime = Environment.GetEnvironmentVariable("XDG_RUNTIME_DIR") ?? "";
            string socket = Path.Combine(runtime, "at-spi", "bus_0");
            if (runtime.Length > 0 && File.Exists(socket))
                psi.Environment["AT_SPI_BUS_ADDRESS"] = "unix:path=" + socket;
            var proc = Process.Start(psi);
            if (proc != null)
            {
                // Drain stderr so a chatty worker never blocks on a full pipe.
                proc.ErrorDataReceived += (_, _) => { };
                proc.BeginErrorReadLine();
            }
            return proc;
        }
        catch { return null; }
    }

    private static void KillWorker()
    {
        try { _worker?.Kill(entireProcessTree: true); } catch { }
        try { _worker?.Dispose(); } catch { }
        _worker = null;
    }

    private static List<TextItem> CaptureViaWorker(long pid, string title)
    {
        var items = new List<TextItem>();
        try
        {
            if (_worker == null || _worker.HasExited) { KillWorker(); _worker = StartWorker(); }
            if (_worker == null) return items;
            var proc = _worker;
            proc.StandardInput.WriteLine(pid + "\t" + title.Replace('\t', ' ').Replace('\n', ' '));
            proc.StandardInput.Flush();
            var readTask = Task.Run(() =>
            {
                var list = new List<TextItem>();
                string? line;
                while ((line = proc.StandardOutput.ReadLine()) != null)
                {
                    if (line == "__END__") return list;
                    if (line.Length == 0 || line[0] != '{') continue;
                    try
                    {
                        var item = System.Text.Json.JsonSerializer.Deserialize<TextItem>(line);
                        if (item != null) list.Add(item);
                    }
                    catch { /* skip malformed line */ }
                }
                return list;
            });
            if (!readTask.Wait(4000))
            {
                KillWorker(); // wedged walk; next capture respawns
                return items;
            }
            items = readTask.Result;
            if (proc.HasExited) KillWorker();
        }
        catch { KillWorker(); /* AT-SPI is best-effort; caller keeps window-title items */ }
        return items;
    }

    /// <summary>Resident worker entry: "pid\ttitle" lines in, JSON lines + __END__ out.</summary>
    public static int WorkerMain()
    {
        string? line;
        while ((line = Console.ReadLine()) != null)
        {
            string[] parts = line.Split('\t', 2);
            long pid = parts.Length > 0 && long.TryParse(parts[0], out long p) ? p : 0;
            string title = parts.Length > 1 ? parts[1] : "";
            try
            {
                foreach (var item in CaptureItemsCore(pid, title))
                    Console.WriteLine(System.Text.Json.JsonSerializer.Serialize(item));
            }
            catch { /* reply with just the sentinel */ }
            Console.WriteLine("__END__");
            Console.Out.Flush();
        }
        return 0;
    }

    /// <summary>Child-process entry: print items as JSON lines.</summary>
    public static int DumpMain(long pid, string title)
    {
        foreach (var item in CaptureItemsCore(pid, title))
            Console.WriteLine(System.Text.Json.JsonSerializer.Serialize(item));
        return 0;
    }

    private static List<TextItem> CaptureItemsCore(long foregroundPid, string foregroundTitle)
    {
        var items = new List<TextItem>();
        Debug("init start");
        if (!EnsureInit()) { Debug("init failed"); return items; }
        Debug("init ok");
        try
        {
            IntPtr desktop = atspi_get_desktop(0);
            if (desktop == IntPtr.Zero) return items;
            try
            {
                IntPtr app = FindApp(desktop, foregroundPid, foregroundTitle);
                if (app == IntPtr.Zero) return items;
                try { Walk(app, items); }
                finally { Unref(app); }
            }
            finally { Unref(desktop); }
        }
        catch { /* AT-SPI is best-effort; caller keeps window-title items */ }
        return items;
    }

    private static void Debug(string msg)
    {
        if (Environment.GetEnvironmentVariable("MUSEDIVE_ATSPI_DEBUG") == "1")
            Console.Error.WriteLine("[atspi] " + msg);
    }

    private static IntPtr FindApp(IntPtr desktop, long pid, string title)
    {
        int count = atspi_accessible_get_child_count(desktop);
        Debug($"desktop children={count} want pid={pid} title={title}");
        // Pass 1: pid only (cheap). Title checks walk each app's windows,
        // so they run only when the pid pass found nothing.
        if (pid > 0)
        {
            for (int i = 0; i < count; i++)
            {
                IntPtr app = atspi_accessible_get_child_at_index(desktop, i);
                if (app == IntPtr.Zero) continue;
                if (atspi_accessible_get_process_id(app) == pid) return app;
                Unref(app);
            }
        }
        if (title.Length == 0) return IntPtr.Zero;
        for (int i = 0; i < count; i++)
        {
            IntPtr app = atspi_accessible_get_child_at_index(desktop, i);
            if (app == IntPtr.Zero) continue;
            if (HasWindowTitle(app, title)) return app;
            Unref(app);
        }
        return IntPtr.Zero;
    }

    private static bool HasWindowTitle(IntPtr app, string title)
    {
        int count = Math.Min(atspi_accessible_get_child_count(app), 32);
        for (int i = 0; i < count; i++)
        {
            IntPtr child = atspi_accessible_get_child_at_index(app, i);
            if (child == IntPtr.Zero) continue;
            string name = TakeString(atspi_accessible_get_name(child));
            Unref(child);
            if (name.Equals(title, StringComparison.Ordinal)) return true;
        }
        return false;
    }

    private static void Walk(IntPtr root, List<TextItem> items)
    {
        var sw = Stopwatch.StartNew();
        var stack = new Stack<(IntPtr Node, int Depth, bool Owned)>();
        stack.Push((root, 0, false));
        int visited = 0;
        while (stack.Count > 0)
        {
            var (node, depth, owned) = stack.Pop();
            try
            {
                if (++visited > 6000 || sw.ElapsedMilliseconds > 2500)
                {
                    // Drain remaining owned refs without reading them.
                    while (stack.Count > 0)
                    {
                        var rest = stack.Pop();
                        if (rest.Owned) Unref(rest.Node);
                    }
                    return;
                }
                bool descend = ReadNode(node, depth, items);
                if (descend && depth < 40)
                {
                    int count = atspi_accessible_get_child_count(node);
                    for (int i = count - 1; i >= 0; i--)
                    {
                        IntPtr child = atspi_accessible_get_child_at_index(node, i);
                        if (child != IntPtr.Zero) stack.Push((child, depth + 1, true));
                    }
                }
            }
            finally { if (owned) Unref(node); }
        }
    }

    /// <summary>Read one node; returns false to prune a hidden subtree.</summary>
    private static bool ReadNode(IntPtr node, int depth, List<TextItem> items)
    {
        // State first: a not-showing subtree (hidden menu, collapsed panel)
        // is pruned without paying name/role/extents calls for its nodes.
        // App/frame levels always descend — their state can lag reality.
        bool showing = true, sensitive = true, focused = false, editable = false;
        bool checkable = false, checkedState = false, selected = false;
        IntPtr states = atspi_accessible_get_state_set(node);
        if (states != IntPtr.Zero)
        {
            try
            {
                showing = atspi_state_set_contains(states, StateShowing)
                          || atspi_state_set_contains(states, StateVisible);
                if (!showing && depth > 1) return false;
                sensitive = atspi_state_set_contains(states, StateSensitive);
                focused = atspi_state_set_contains(states, StateFocused);
                editable = atspi_state_set_contains(states, StateEditable);
                checkable = atspi_state_set_contains(states, StateCheckable);
                checkedState = atspi_state_set_contains(states, StateChecked);
                selected = atspi_state_set_contains(states, StateSelected)
                           || (atspi_state_set_contains(states, StateSelectable) && checkedState);
            }
            finally { Unref(states); }
        }
        if (!showing) return true; // descend (depth<=1) but emit nothing

        string name = TakeString(atspi_accessible_get_name(node)).Trim();
        if (name.Length == 0)
        {
            IntPtr textIface = atspi_accessible_get_text_iface(node);
            if (textIface != IntPtr.Zero)
            {
                try
                {
                    int chars = atspi_text_get_character_count(textIface);
                    if (chars > 0 && chars <= 300)
                        name = TakeString(atspi_text_get_text(textIface, 0, chars)).Trim();
                }
                finally { Unref(textIface); }
            }
        }
        if (name.Length == 0) return true;

        IntPtr comp = atspi_accessible_get_component_iface(node);
        if (comp == IntPtr.Zero) return true;
        int x, y, w, h;
        try
        {
            IntPtr rect = atspi_component_get_extents(comp, CoordScreen);
            if (rect == IntPtr.Zero) return true;
            try
            {
                x = Marshal.ReadInt32(rect, 0);
                y = Marshal.ReadInt32(rect, 4);
                w = Marshal.ReadInt32(rect, 8);
                h = Marshal.ReadInt32(rect, 12);
            }
            finally { g_free(rect); }
        }
        finally { Unref(comp); }
        if (w <= 0 || h <= 0 || x < -10000 || y < -10000) return true;

        string role = TakeString(atspi_accessible_get_role_name(node));
        bool clickable = false;
        IntPtr action = atspi_accessible_get_action_iface(node);
        if (action != IntPtr.Zero)
        {
            try { clickable = atspi_action_get_n_actions(action) > 0; }
            finally { Unref(action); }
        }

        items.Add(new TextItem(
            name, x + w / 2, y + h / 2, w, h,
            Clickable: clickable, Editable: editable, Focused: focused,
            Enabled: sensitive, Checkable: checkable, Checked: checkedState,
            Selected: selected, ControlType: role));
        return true;
    }
}
