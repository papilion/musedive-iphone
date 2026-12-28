using System.Drawing.Drawing2D;
using MuseDive.Core;
using Windows.Devices.Bluetooth;
using Windows.Devices.Radios;

namespace MuseDive.Windows;

/// <summary>
/// MuseDive Windows: tray-resident gadget. Always visible in the tray.
/// Login autostart (HKCU Run, --tray) and armed-state restore are user
/// options, both default on and switchable in the window.
/// No stealth: tray icon + click rings + this window are the whole surface.
/// </summary>
internal static class Program
{
    [STAThread]
    private static void Main(string[] args)
    {
        bool tray = args.Any(a =>
            a.Equals("--tray", StringComparison.OrdinalIgnoreCase));
        using var mutex = new Mutex(true, "MuseDiveWindows.SingleInstance", out bool first);
        if (!first)
        {
            MessageBox.Show("MuseDive Windows가 이미 실행 중입니다. 트레이 아이콘을 확인하세요.",
                "MuseDive Windows", MessageBoxButtons.OK, MessageBoxIcon.Information);
            return;
        }
        Application.SetHighDpiMode(HighDpiMode.PerMonitorV2);
        Application.EnableVisualStyles();
        Application.SetCompatibleTextRenderingDefault(false);
        Application.Run(new MainForm(tray));
    }
}

internal sealed class AppState : IAppState
{
    private CancellationTokenSource _cancel = new();
    public bool Armed { get; set; }
    public bool Connected { get; set; }
    public string Status { get; set; } = "";
    public WindowPolicy Policy { get; } = new()
    {
        OwnProcess = Path.GetFileNameWithoutExtension(
            Environment.ProcessPath ?? "musedive-windows"),
    };
    public CancellationToken CancelToken => _cancel.Token;
    public void CancelPlans()
    {
        // Disarming cancels in-flight plans; a fresh source arms the next run.
        CancellationTokenSource old = _cancel;
        _cancel = new CancellationTokenSource();
        old.Cancel();
    }
}

internal sealed class MainForm : Form
{
    private readonly AppSettings _settings = AppSettings.Load();
    private readonly AppState _state = new();
    private readonly DpapiPairingStore _store = new();
    private readonly WindowsDesktop _desktop;
    private readonly ClickOverlay _overlay = new();
    private readonly MuseBridge _bridge;
    private readonly NotifyIcon _tray = new();
    private readonly Label _statusLabel = new();
    private readonly Label _pairingLabel = new();
    private readonly Button _armButton = new();
    private readonly CheckBox _financeCheck = new();
    private readonly CheckBox _autoStartCheck = new();
    private readonly CheckBox _restoreArmedCheck = new();
    private readonly bool _startInTray;
    private readonly TextBox _extraBlockedBox = new();
    private readonly TextBox _pasteBox = new();
    private readonly ListBox _logBox = new();
    private bool _reallyExit;
    private bool _allowShow;   // false only for the initial --tray start
    private CancellationTokenSource? _bleCts;

    public MainForm(bool startInTray = false)
    {
        _startInTray = startInTray;
        _allowShow = !startInTray;
        Text = "MuseDive Windows v" + Commands.Version;
        Size = new Size(620, 640);
        MinimumSize = new Size(540, 520);
        StartPosition = FormStartPosition.CenterScreen;

        _state.Policy.BlockFinanceAuth = _settings.BlockFinanceAuth;
        _state.Policy.ExtraBlocked = ParseExtra(_settings.ExtraBlocked);

        _desktop = new WindowsDesktop(_state.Policy.IsBlocked);
        _desktop.ClickMarker += (x, y) => _overlay.ShowAt(x, y);
        MuseBridge? bridge = null;
        var handler = new CommandHandler(_desktop, _state,
            (data, path, mime) => bridge != null && bridge.UploadFile(path, data,
                Path.GetFileName(path), mime));
        bridge = new MuseBridge(_store, _state, handler.Handle);
        _bridge = bridge;
        _state.Status = _bridge.Status;
        _bridge.StatusChanged += status =>
        {
            _state.Status = status;
            _state.Connected = _bridge.IsConnected;
            // Tray start: the handle may not exist yet when the bridge
            // first reports; never let that kill the connection loop.
            try
            {
                if (IsHandleCreated) BeginInvoke(UpdateUi);
            }
            catch (InvalidOperationException) { /* handle gone: tray text next time */ }
        };

        BuildUi();
        BuildTray();
        if (_startInTray) CreateHandle();   // tray mode still needs a handle
        UpdateUi();
        Log("MuseDive Windows v" + Commands.Version + " 시작.");
        // Self-heal the Run entry (path may have moved since last launch).
        string? autoError = AutoStart.Apply(_settings.AutoStart);
        Log(autoError == null
            ? "로그인 자동 실행: " + (_settings.AutoStart ? "켜짐 (트레이)" : "꺼짐")
            : "로그인 자동 실행 설정 실패: " + autoError);
        if (_bridge.IsPaired)
        {
            Log("저장된 페어링이 있습니다. Muse에 연결합니다.");
            _bridge.Connect();
            if (_settings.RestoreArmed && _settings.Armed)
            {
                Log("이전 시작 상태를 복원합니다.");
                SetArmed(true);
            }
        }
        else
        {
            Log("페어링이 없습니다. JSON 가져오기 또는 블루투스 페어링을 하세요.");
        }
    }

    protected override void SetVisibleCore(bool value)
    {
        // Autostart launches straight to the tray; the icon stays visible.
        // The constructor already created the handle, so gate on _allowShow
        // (cleared only by an explicit tray "열기"), not on IsHandleCreated:
        // Application.Run's first Show must not surface the window.
        if (value && !_allowShow)
        {
            if (!IsHandleCreated) CreateHandle();
            value = false;
        }
        base.SetVisibleCore(value);
    }

    protected override void WndProc(ref Message m)
    {
        // WM_CLOSE (X button, Alt+F4, external SendMessage) hides to the
        // tray. Only the tray menu's 종료 (_reallyExit) really closes.
        const int WmClose = 0x0010;
        if (m.Msg == WmClose && !_reallyExit)
        {
            Hide();
            return;
        }
        base.WndProc(ref m);
    }

    private static IReadOnlyList<string> ParseExtra(string text) =>
        text.Split(',', StringSplitOptions.RemoveEmptyEntries |
            StringSplitOptions.TrimEntries);

    private void BuildUi()
    {
        var layout = new TableLayoutPanel
        {
            Dock = DockStyle.Fill,
            ColumnCount = 1,
            Padding = new Padding(14),
        };
        layout.RowStyles.Add(new RowStyle(SizeType.AutoSize));
        layout.RowStyles.Add(new RowStyle(SizeType.AutoSize));
        layout.RowStyles.Add(new RowStyle(SizeType.AutoSize));
        layout.RowStyles.Add(new RowStyle(SizeType.AutoSize));
        layout.RowStyles.Add(new RowStyle(SizeType.AutoSize));
        layout.RowStyles.Add(new RowStyle(SizeType.AutoSize));
        layout.RowStyles.Add(new RowStyle(SizeType.Percent, 100));
        Controls.Add(layout);

        var versionLabel = new Label
        {
            Text = "버전 v" + Commands.Version,
            AutoSize = true,
            ForeColor = Color.DimGray,
        };
        layout.Controls.Add(versionLabel);

        _statusLabel.Font = new Font(Font.FontFamily, 12, FontStyle.Bold);
        _statusLabel.AutoSize = true;
        layout.Controls.Add(_statusLabel);

        _pairingLabel.AutoSize = true;
        layout.Controls.Add(_pairingLabel);

        _armButton.Height = 52;
        _armButton.Font = new Font(Font.FontFamily, 13, FontStyle.Bold);
        _armButton.Click += (_, _) => SetArmed(!_state.Armed);
        layout.Controls.Add(_armButton);

        var pairingPanel = new FlowLayoutPanel { AutoSize = true, WrapContents = true };
        var importFile = new Button { Text = "페어링 JSON 파일 가져오기", AutoSize = true };
        importFile.Click += (_, _) => ImportFromFile();
        var importPaste = new Button { Text = "붙여넣은 JSON 가져오기", AutoSize = true };
        importPaste.Click += (_, _) => ImportFromPaste();
        var bleButton = new Button { Text = "블루투스 페어링 (폰에서 이 PC 선택)", AutoSize = true };
        bleButton.Click += async (_, _) => await BlePairingAsync(bleButton);
        var forget = new Button { Text = "페어링 지우기", AutoSize = true };
        forget.Click += (_, _) =>
        {
            if (MessageBox.Show("저장된 페어링을 지울까요? 다시 페어링해야 합니다.",
                    "MuseDive Windows", MessageBoxButtons.YesNo,
                    MessageBoxIcon.Warning) == DialogResult.Yes)
            {
                SetArmed(false);
                _bridge.Forget();
                Log("페어링을 지웠습니다.");
                UpdateUi();
            }
        };
        pairingPanel.Controls.AddRange(new Control[]
            { importFile, importPaste, bleButton, forget });
        layout.Controls.Add(pairingPanel);

        var options = new TableLayoutPanel { AutoSize = true, ColumnCount = 1 };
        _financeCheck.Text = "금융/인증 창 차단 (기본 켜짐 — 은행·카드·결제·인증 창은 읽기도 조작도 안 합니다)";
        _financeCheck.AutoSize = true;
        _financeCheck.Checked = _settings.BlockFinanceAuth;
        _financeCheck.CheckedChanged += (_, _) =>
        {
            _settings.BlockFinanceAuth = _financeCheck.Checked;
            _state.Policy.BlockFinanceAuth = _financeCheck.Checked;
            _settings.Save();
            Log("금융/인증 창 차단: " + (_financeCheck.Checked ? "켜짐" : "꺼짐"));
        };
        options.Controls.Add(_financeCheck);
        _autoStartCheck.Text = "로그인 시 자동 실행 (트레이 상주, 기본 켜짐)";
        _autoStartCheck.AutoSize = true;
        _autoStartCheck.Checked = _settings.AutoStart;
        _autoStartCheck.CheckedChanged += (_, _) =>
        {
            _settings.AutoStart = _autoStartCheck.Checked;
            _settings.Save();
            string? error = AutoStart.Apply(_settings.AutoStart);
            Log(error == null
                ? "로그인 자동 실행: " + (_settings.AutoStart ? "켜짐" : "꺼짐")
                : "로그인 자동 실행 설정 실패: " + error);
        };
        options.Controls.Add(_autoStartCheck);
        _restoreArmedCheck.Text = "이전 시작 상태 복원 (켜둔 채 재시작하면 동작 중으로 시작, 기본 켜짐)";
        _restoreArmedCheck.AutoSize = true;
        _restoreArmedCheck.Checked = _settings.RestoreArmed;
        _restoreArmedCheck.CheckedChanged += (_, _) =>
        {
            _settings.RestoreArmed = _restoreArmedCheck.Checked;
            _settings.Save();
            Log("이전 시작 상태 복원: "
                + (_settings.RestoreArmed ? "켜짐" : "꺼짐"));
        };
        options.Controls.Add(_restoreArmedCheck);
        var extraLabel = new Label
        {
            Text = "추가로 차단할 창 제목/프로세스 (쉼표 구분):",
            AutoSize = true,
        };
        options.Controls.Add(extraLabel);
        _extraBlockedBox.Text = _settings.ExtraBlocked;
        _extraBlockedBox.Width = 520;
        _extraBlockedBox.Leave += (_, _) =>
        {
            _settings.ExtraBlocked = _extraBlockedBox.Text;
            _state.Policy.ExtraBlocked = ParseExtra(_extraBlockedBox.Text);
            _settings.Save();
        };
        options.Controls.Add(_extraBlockedBox);
        _pasteBox.Multiline = true;
        _pasteBox.Height = 54;
        _pasteBox.Width = 520;
        _pasteBox.PlaceholderText = "페어링 JSON 붙여넣기 (가져온 뒤에는 이 칸을 비웁니다)";
        options.Controls.Add(_pasteBox);
        layout.Controls.Add(options);

        _logBox.Dock = DockStyle.Fill;
        layout.Controls.Add(_logBox);
    }

    private void BuildTray()
    {
        _tray.Visible = true;   // always visible while running: no stealth
        _tray.Text = "MuseDive Windows (정지)";
        _tray.Icon = MakeIcon(armed: false);
        var menu = new ContextMenuStrip();
        menu.Items.Add("열기", null, (_, _) => ShowMain());
        menu.Items.Add("시작/정지 전환", null, (_, _) => SetArmed(!_state.Armed));
        menu.Items.Add("종료", null, (_, _) =>
        {
            _reallyExit = true;
            Close();
        });
        _tray.ContextMenuStrip = menu;
        _tray.DoubleClick += (_, _) => ShowMain();
    }

    private void ShowMain()
    {
        _allowShow = true;
        Show();
        WindowState = FormWindowState.Normal;
        Activate();
    }

    protected override void OnFormClosing(FormClosingEventArgs e)
    {
        if (!_reallyExit && e.CloseReason != CloseReason.WindowsShutDown)
        {
            // Close hides to tray; the tray icon (and its state) stays visible.
            e.Cancel = true;
            Hide();
            return;
        }
        SetArmed(false, persist: false);   // shutdown must not erase restore state
        _bleCts?.Cancel();
        _bridge.Disconnect();
        _tray.Visible = false;
        _tray.Dispose();
        base.OnFormClosing(e);
    }

    private void SetArmed(bool armed, bool persist = true)
    {
        if (armed && !_bridge.IsPaired)
        {
            MessageBox.Show("먼저 페어링하세요.", "MuseDive Windows",
                MessageBoxButtons.OK, MessageBoxIcon.Information);
            return;
        }
        _state.Armed = armed;
        if (persist)
        {
            _settings.Armed = armed;
            _settings.Save();
        }
        if (!armed) _state.CancelPlans();
        Log(armed ? "시작했습니다. Muse가 이 PC를 조작할 수 있습니다."
                  : "정지했습니다. Muse 명령을 받지 않습니다.");
        UpdateUi();
    }

    private void UpdateUi()
    {
        _statusLabel.Text = _state.Armed
            ? "● 동작 중 — Muse가 조작할 수 있습니다"
            : "○ 정지 — Muse 명령을 받지 않습니다";
        _statusLabel.ForeColor = _state.Armed ? Color.DarkGreen : Color.DarkRed;
        _armButton.Text = _state.Armed ? "정지" : "시작";
        _pairingLabel.Text = (_bridge.IsPaired
                ? "페어링됨 (node " + _bridge.NodeId + ")"
                : "페어링되지 않음")
            + " · " + _bridge.Status;
        // NotifyIcon.Text must be under 128 chars; a long disconnect
        // status (e.g. handshake 502 detail) otherwise throws here.
        string trayText = "MuseDive Windows (" + (_state.Armed ? "동작 중" : "정지")
            + ", " + _bridge.Status + ")";
        _tray.Text = trayText.Length < 128 ? trayText : trayText[..124] + "…)";
        _tray.Icon = MakeIcon(_state.Armed);
    }

    private static Icon MakeIcon(bool armed)
    {
        using var bitmap = new Bitmap(32, 32);
        using (Graphics g = Graphics.FromImage(bitmap))
        {
            g.SmoothingMode = SmoothingMode.AntiAlias;
            g.Clear(Color.Transparent);
            using var brush = new SolidBrush(armed ? Color.SeaGreen : Color.Gray);
            g.FillEllipse(brush, 3, 3, 26, 26);
            using var pen = new Pen(Color.White, 3);
            g.DrawEllipse(pen, 3, 3, 26, 26);
        }
        return Icon.FromHandle(bitmap.GetHicon());
    }

    private void Log(string message)
    {
        if (InvokeRequired)
        {
            BeginInvoke(() => Log(message));
            return;
        }
        _logBox.Items.Add(DateTime.Now.ToString("HH:mm:ss") + " " + message);
        _logBox.TopIndex = _logBox.Items.Count - 1;
        while (_logBox.Items.Count > 300) _logBox.Items.RemoveAt(0);
    }

    // ------------------------------------------------------------------ pairing

    private void ImportFromFile()
    {
        using var dialog = new OpenFileDialog
        {
            Title = "페어링 JSON 선택",
            Filter = "JSON 파일 (*.json)|*.json|모든 파일 (*.*)|*.*",
        };
        if (dialog.ShowDialog(this) != DialogResult.OK) return;
        string json;
        try { json = File.ReadAllText(dialog.FileName); }
        catch (Exception e)
        {
            Log("파일을 읽지 못했습니다: " + e.Message);
            return;
        }
        ImportJson(json, "파일");
    }

    private void ImportFromPaste()
    {
        string json = _pasteBox.Text.Trim();
        if (json.Length == 0)
        {
            Log("붙여넣은 JSON이 없습니다.");
            return;
        }
        _pasteBox.Clear();
        ImportJson(json, "붙여넣기");
    }

    private void ImportJson(string json, string source)
    {
        string? error = _bridge.ImportPairingJson(json);
        if (error != null)
        {
            Log("가져오기 실패 (" + source + "): " + error);
            return;
        }
        Log("페어링을 가져왔습니다 (" + source + "). DPAPI로 저장했습니다. "
            + "원본 JSON 사본은 지우세요.");
        _bridge.Connect();
        UpdateUi();
    }

    private async Task BlePairingAsync(Button button)
    {
        if (_bleCts != null)
        {
            _bleCts.Cancel();
            return;
        }
        string? sdkToken = PromptSdkToken();
        if (sdkToken == null) return;
        if (!sdkToken.StartsWith("mgst_", StringComparison.Ordinal))
            Log("경고: mgst_로 시작하지 않습니다. 발급 형식이 다를 수 있어 그대로 진행합니다.");

        // Adapter checks first, with reasons (same as the pairing helper).
        try
        {
            BluetoothAdapter? adapter = await BluetoothAdapter.GetDefaultAsync();
            if (adapter == null)
            {
                Log("블루투스 어댑터가 없습니다.");
                return;
            }
            if (!adapter.IsPeripheralRoleSupported)
            {
                Log("이 어댑터/드라이버는 BLE 주변기기 역할을 지원하지 않습니다 "
                    + "(IsPeripheralRoleSupported = false). 드라이버를 최신으로 해 보세요.");
                return;
            }
            Radio? radio = await adapter.GetRadioAsync();
            if (radio != null && radio.State != RadioState.On)
            {
                Log("블루투스가 켜져 있지 않습니다 (Radio.State = " + radio.State + ").");
                return;
            }
        }
        catch (Exception e)
        {
            Log("블루투스 확인 실패: " + e.Message);
            return;
        }

        var session = new PairingSession(sdkToken);
        var server = new BlePairingServer(session, Log, async record =>
        {
            (bool ok, string reason) = await _bridge.VerifyPairing(record);
            if (!ok) return (false, false, reason);
            string? error = _bridge.ImportRecord(record);
            return error == null ? (true, true, reason) : (true, false, error);
        });
        _bleCts = new CancellationTokenSource();
        button.Text = "블루투스 페어링 중지";
        try
        {
            int code = await server.RunAsync(TimeSpan.FromMinutes(30), _bleCts.Token);
            if (code == 0)
            {
                Log("블루투스 페어링 완료. Muse에 연결합니다.");
                _bridge.Connect();
            }
        }
        catch (Exception e)
        {
            Log("블루투스 페어링 실패: " + e.Message);
        }
        finally
        {
            server.Stop();
            _bleCts.Dispose();
            _bleCts = null;
            button.Text = "블루투스 페어링 (폰에서 이 PC 선택)";
            UpdateUi();
        }
    }

    private string? PromptSdkToken()
    {
        using var form = new Form
        {
            Text = "SDK 토큰",
            Size = new Size(460, 190),
            FormBorderStyle = FormBorderStyle.FixedDialog,
            StartPosition = FormStartPosition.CenterParent,
            MaximizeBox = false,
            MinimizeBox = false,
        };
        var label = new Label
        {
            Text = "Muse SDK 토큰 (mgst_…)을 붙여넣으세요. 저장하지 않습니다.\n"
                + "gadgets.muse.ai/settings/sdk-tokens 에서 발급합니다.",
            AutoSize = true,
            Location = new Point(14, 14),
        };
        var box = new TextBox
        {
            Location = new Point(14, 62),
            Width = 414,
            UseSystemPasswordChar = true,
        };
        var ok = new Button
        {
            Text = "광고 시작",
            DialogResult = DialogResult.OK,
            Location = new Point(252, 104),
            Width = 84,
        };
        var cancel = new Button
        {
            Text = "취소",
            DialogResult = DialogResult.Cancel,
            Location = new Point(344, 104),
            Width = 84,
        };
        form.Controls.AddRange(new Control[] { label, box, ok, cancel });
        form.AcceptButton = ok;
        form.CancelButton = cancel;
        return form.ShowDialog(this) == DialogResult.OK && box.Text.Trim().Length > 0
            ? box.Text.Trim()
            : null;
    }
}
