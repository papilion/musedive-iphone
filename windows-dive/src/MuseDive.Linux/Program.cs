using System.Net.Sockets;
using System.Text;
using System.Text.Json;
using MuseDive.Core;

namespace MuseDive.Linux;

/// <summary>
/// MuseDive Linux: tray-resident gadget for KDE Plasma (X11).
/// Same 12 commands / ADVPILOT plan as Android & Windows (Core reuse).
/// Tray icon always visible (StatusNotifierItem helper), finance/auth
/// window block default on, own process always blocked, click ring shown.
/// Pairing: JSON import only in v0.1 (no BLE peripheral on Linux yet) —
/// import from an already-paired device's export, then delete the copies.
/// </summary>
internal static class Program
{
    /// <summary>Linux build version (Core Commands.Version is shared with Windows).</summary>
    internal const string LinuxVersion = "0.1.4";

    internal static string ConfigDir =>
        Path.Combine(Environment.GetFolderPath(Environment.SpecialFolder.UserProfile),
            ".config", "musedive-linux");
    internal static string SocketPath =>
        Path.Combine(Environment.GetEnvironmentVariable("XDG_RUNTIME_DIR")
            ?? Path.GetTempPath(), "musedive-linux.sock");

    private static int Main(string[] args)
    {
        if (args.Length >= 2 && args[0] == "--ctl")
            return Ctl(string.Join(' ', args.Skip(1)));
        if (args.Length >= 2 && args[0] == "--import")
            return Ctl("import " + Path.GetFullPath(args[1]));
        if (args.Length >= 1 && args[0] == "--dump")
            return Dump(args.Length >= 2 && long.TryParse(args[1], out long dumpPid) ? dumpPid : 0);
        if (args.Length >= 1 && args[0] == "--atspi-worker")
            return AtspiTree.WorkerMain();
        if (args.Length >= 2 && args[0] == "--atspi-dump")
            return AtspiTree.DumpMain(
                long.TryParse(args[1], out long atspiPid) ? atspiPid : 0,
                args.Length >= 3 ? args[2] : "");
        if (args.Length >= 3 && args[0] == "--click")
        {
            var clicker = new X11Desktop();
            clicker.Click(int.Parse(args[1]), int.Parse(args[2]), "left", false, 0);
            return 0;
        }
        if (args.Length >= 2 && args[0] == "--open")
        {
            var opener = new X11Desktop();
            bool ok = opener.OpenApp(args[1], out string opened, out string error);
            Console.WriteLine(ok ? "opened: " + opened : "error: " + error);
            return ok ? 0 : 1;
        }

        Directory.CreateDirectory(ConfigDir);
        // Single instance via socket bind.
        if (File.Exists(SocketPath))
        {
            if (TryCtl("status", out _)) { Console.WriteLine("이미 실행 중입니다."); return 0; }
            File.Delete(SocketPath);
        }

        var settings = Settings.Load();
        var state = new AppState();
        state.Policy.BlockFinanceAuth = settings.BlockFinanceAuth;
        state.Policy.ExtraBlocked = settings.ExtraBlocked
            .Split(',', StringSplitOptions.RemoveEmptyEntries | StringSplitOptions.TrimEntries);

        var store = new FilePairingStore();
        var desktop = new X11Desktop();
        desktop.ClickMarker += desktop.ShowRing;
        MuseBridge? bridge = null;
        var handler = new CommandHandler(desktop, state,
            (data, path, mime) => bridge != null && bridge.UploadFile(path, data,
                Path.GetFileName(path), mime));
        bridge = new MuseBridge(store, state, handler.Handle);
        state.Status = bridge.Status;
        bridge.StatusChanged += s =>
        {
            state.Status = s;
            state.Connected = bridge.IsConnected;
            Log(s);
        };

        void SetArmed(bool on)
        {
            state.Armed = on;
            if (!on) state.CancelPlans();
            settings.Armed = on;
            settings.Save();
            Log(on ? "시작 (명령 수신)" : "정지");
        }

        Log($"MuseDive Linux v{LinuxVersion} 시작.");
        ApplyAutostart(settings.AutoStart);
        Log("로그인 자동 실행: " + (settings.AutoStart ? "켜짐 (트레이)" : "꺼짐"));
        if (bridge.IsPaired)
        {
            Log("저장된 페어링이 있습니다. Muse에 연결합니다.");
            bridge.Connect();
            if (settings.RestoreArmed && settings.Armed) SetArmed(true);
        }
        else
        {
            Log("페어링이 없습니다. musedive-linux --import <pairing.json> 으로 가져오세요.");
        }

        StartTrayHelper();

        using var server = new Socket(AddressFamily.Unix, SocketType.Stream, ProtocolType.Unspecified);
        server.Bind(new UnixDomainSocketEndPoint(SocketPath));
        server.Listen(8);
        var quit = new ManualResetEventSlim(false);
        Console.CancelKeyPress += (_, e) => { e.Cancel = true; quit.Set(); };

        Task.Run(() =>
        {
            while (!quit.IsSet)
            {
                Socket client;
                try { client = server.Accept(); }
                catch { break; }
                Task.Run(() =>
                {
                    using (client)
                    using (var stream = new NetworkStream(client))
                    using (var reader = new StreamReader(stream, Encoding.UTF8))
                    using (var writer = new StreamWriter(stream, new UTF8Encoding(false)) { AutoFlush = true })
                    {
                        string? line = reader.ReadLine();
                        if (line == null) return;
                        string reply = HandleCtl(line.Trim(), bridge, state, settings, SetArmed, quit, desktop);
                        writer.WriteLine(reply);
                    }
                });
            }
        });

        quit.Wait();
        try { File.Delete(SocketPath); } catch { }
        Log("종료.");
        return 0;
    }

    /// <summary>Print the foreground snapshot items (AT-SPI labels) as JSON lines.</summary>
    private static int Dump(long pid)
    {
        var desktop = new X11Desktop();
        if (pid > 0)
        {
            foreach (var item in AtspiTree.CaptureItems(pid, ""))
                Console.WriteLine(JsonSerializer.Serialize(item));
            return 0;
        }
        var snap = desktop.Capture();
        Console.WriteLine(JsonSerializer.Serialize(new
        {
            foreground = snap.Foreground?.Title,
            process = snap.Foreground?.Process,
            items = snap.Items.Count,
            capture_ms = snap.CaptureMs,
        }));
        foreach (var item in snap.Items)
            Console.WriteLine(JsonSerializer.Serialize(item));
        return 0;
    }

    private static string StateJson(MuseBridge bridge, AppState state, Settings settings) =>
        JsonSerializer.Serialize(new
        {
            paired = bridge.IsPaired,
            connected = bridge.IsConnected,
            armed = state.Armed,
            status = state.Status,
            node_id = bridge.NodeId,
            finance_block = state.Policy.BlockFinanceAuth,
            auto_start = settings.AutoStart,
            restore_armed = settings.RestoreArmed,
            version = LinuxVersion,
        });

    private static string HandleCtl(string line, MuseBridge bridge, AppState state,
        Settings settings, Action<bool> setArmed, ManualResetEventSlim quit, X11Desktop desktop)
    {
        string[] parts = line.Split(' ', 2);
        switch (parts[0])
        {
            case "status":
                return StateJson(bridge, state, settings);
            case "capture":
            {
                // Resident-path capture: no CLI process start cost.
                var snap = desktop.Capture();
                return JsonSerializer.Serialize(new
                {
                    foreground = snap.Foreground?.Title,
                    process = snap.Foreground?.Process,
                    items = snap.Items.Count,
                    capture_ms = snap.CaptureMs,
                    labels = snap.Items.Select(i => i.Text).Take(60).ToArray(),
                });
            }
            case "click":
            {
                string[] xy = (parts.Length > 1 ? parts[1] : "").Split(' ');
                if (xy.Length < 2 || !int.TryParse(xy[0], out int cx) || !int.TryParse(xy[1], out int cy))
                    return "{\"error\":\"click x y\"}";
                var sw = System.Diagnostics.Stopwatch.StartNew();
                desktop.Click(cx, cy, "left", false, 0);
                desktop.ShowRing(cx, cy);
                return JsonSerializer.Serialize(new { ok = true, click_ms = sw.ElapsedMilliseconds });
            }
            case "screenshot":
            {
                var sw = System.Diagnostics.Stopwatch.StartNew();
                var shot = desktop.Screenshot(0.7);
                return JsonSerializer.Serialize(new
                {
                    ok = true, bytes = shot.Jpeg.Length,
                    width = shot.Width, height = shot.Height,
                    screenshot_ms = sw.ElapsedMilliseconds,
                });
            }
            case "toggle":
                setArmed(!state.Armed);
                return StateJson(bridge, state, settings);
            case "arm":
                setArmed(true);
                return StateJson(bridge, state, settings);
            case "disarm":
                setArmed(false);
                return StateJson(bridge, state, settings);
            case "finance":
                if (parts.Length > 1)
                {
                    state.Policy.BlockFinanceAuth = parts[1] == "on";
                    settings.BlockFinanceAuth = state.Policy.BlockFinanceAuth;
                    settings.Save();
                }
                return StateJson(bridge, state, settings);
            case "autostart":
                if (parts.Length > 1)
                {
                    settings.AutoStart = parts[1] == "on";
                    settings.Save();
                    ApplyAutostart(settings.AutoStart);
                }
                return StateJson(bridge, state, settings);
            case "import":
                if (parts.Length < 2) return "{\"error\":\"파일 경로가 필요합니다\"}";
                try
                {
                    string json = File.ReadAllText(parts[1]);
                    string? err = bridge.ImportPairingJson(json);
                    if (err != null) return JsonSerializer.Serialize(new { error = err });
                    bridge.Connect();
                    if (settings.RestoreArmed) setArmed(true);
                    return StateJson(bridge, state, settings);
                }
                catch (Exception e)
                {
                    return JsonSerializer.Serialize(new { error = e.Message });
                }
            case "forget":
                setArmed(false);
                bridge.Forget();
                return StateJson(bridge, state, settings);
            case "quit":
                quit.Set();
                return "{\"ok\":true}";
            default:
                return "{\"error\":\"알 수 없는 명령\"}";
        }
    }

    private static bool TryCtl(string command, out string reply)
    {
        reply = "";
        try
        {
            using var client = new Socket(AddressFamily.Unix, SocketType.Stream, ProtocolType.Unspecified);
            client.Connect(new UnixDomainSocketEndPoint(SocketPath));
            using var stream = new NetworkStream(client);
            using var writer = new StreamWriter(stream, new UTF8Encoding(false)) { AutoFlush = true };
            using var reader = new StreamReader(stream, Encoding.UTF8);
            writer.WriteLine(command);
            reply = reader.ReadLine() ?? "";
            return reply.Length > 0;
        }
        catch { return false; }
    }

    private static int Ctl(string command)
    {
        if (TryCtl(command, out string reply))
        {
            Console.WriteLine(reply);
            return reply.Contains("\"error\"") ? 1 : 0;
        }
        Console.Error.WriteLine("MuseDive Linux가 실행 중이 아닙니다.");
        return 1;
    }

    private static void ApplyAutostart(bool on)
    {
        try
        {
            string dir = Path.Combine(
                Environment.GetFolderPath(Environment.SpecialFolder.UserProfile),
                ".config", "autostart");
            Directory.CreateDirectory(dir);
            string file = Path.Combine(dir, "musedive-linux.desktop");
            if (!on) { if (File.Exists(file)) File.Delete(file); return; }
            string exe = Environment.ProcessPath ?? "musedive-linux";
            File.WriteAllText(file,
                "[Desktop Entry]\nType=Application\nName=MuseDive Linux\n" +
                $"Exec={exe} --tray\nX-GNOME-Autostart-enabled=true\n" +
                "Comment=Muse gadget (tray)\n");
        }
        catch (Exception e) { Log("자동 실행 설정 실패: " + e.Message); }
    }

    private static void StartTrayHelper()
    {
        try
        {
            string exeDir = Path.GetDirectoryName(Environment.ProcessPath ?? ".") ?? ".";
            string helper = Path.Combine(exeDir, "musedive-tray.py");
            if (!File.Exists(helper)) { Log("트레이 헬퍼 없음: " + helper); return; }
            var psi = new System.Diagnostics.ProcessStartInfo("python3", helper)
            {
                UseShellExecute = false,
            };
            psi.Environment["DISPLAY"] =
                Environment.GetEnvironmentVariable("DISPLAY") is { Length: > 0 } d ? d : ":0";
            System.Diagnostics.Process.Start(psi);
        }
        catch (Exception e) { Log("트레이 헬퍼 시작 실패: " + e.Message); }
    }

    internal static void Log(string msg) =>
        Console.WriteLine($"[{DateTime.Now:HH:mm:ss}] {msg}");
}

internal sealed class AppState : IAppState
{
    private CancellationTokenSource _cancel = new();
    public bool Armed { get; set; }
    public bool Connected { get; set; }
    public string Status { get; set; } = "";
    public WindowPolicy Policy { get; } = new() { OwnProcess = "musedive-linux" };
    public CancellationToken CancelToken => _cancel.Token;
    public void CancelPlans()
    {
        CancellationTokenSource old = _cancel;
        _cancel = new CancellationTokenSource();
        old.Cancel();
    }
}

/// <summary>Pairing record file, chmod 600. No DPAPI on Linux — file perms only.</summary>
internal sealed class FilePairingStore : IPairingStore
{
    private string PathFile => Path.Combine(Program.ConfigDir, "pairing.json");

    public PairingRecord? Load()
    {
        if (!File.Exists(PathFile)) return null;
        return PairingRecord.FromJson(File.ReadAllText(PathFile));
    }

    public void Save(PairingRecord record)
    {
        Directory.CreateDirectory(Program.ConfigDir);
        File.WriteAllText(PathFile, record.ToJson());
        File.SetUnixFileMode(PathFile, UnixFileMode.UserRead | UnixFileMode.UserWrite);
    }

    public void Clear()
    {
        if (File.Exists(PathFile)) File.Delete(PathFile);
    }
}

internal sealed class Settings
{
    public bool Armed { get; set; }
    public bool RestoreArmed { get; set; } = true;
    public bool AutoStart { get; set; } = true;
    public bool BlockFinanceAuth { get; set; } = true;
    public string ExtraBlocked { get; set; } = "";

    private static string PathFile => Path.Combine(Program.ConfigDir, "settings.json");

    public static Settings Load()
    {
        try
        {
            if (File.Exists(PathFile))
                return JsonSerializer.Deserialize<Settings>(File.ReadAllText(PathFile)) ?? new();
        }
        catch { }
        return new Settings();
    }

    public void Save()
    {
        Directory.CreateDirectory(Program.ConfigDir);
        File.WriteAllText(PathFile, JsonSerializer.Serialize(this,
            new JsonSerializerOptions { WriteIndented = true }));
    }
}
