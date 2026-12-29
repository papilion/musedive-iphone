using System.Drawing.Drawing2D;
using System.Runtime.InteropServices;

namespace MuseDive.Windows;

/// <summary>
/// Click marker: a brief expanding ring at the click point, always on top,
/// click-through, never taking focus. The user sees every remote click land —
/// part of the no-stealth rule, same as Android's touch indicator.
/// </summary>
internal sealed class ClickOverlay : Form
{
    private readonly System.Windows.Forms.Timer _timer = new() { Interval = 16 };
    // Captured where the overlay is constructed (the UI thread). Before
    // the handle exists InvokeRequired is false on worker threads, so
    // first show must go through this context or the handle (and timer)
    // would be created on a worker.
    private readonly SynchronizationContext? _uiContext =
        SynchronizationContext.Current;
    private int _x, _y;
    private long _startedMs;

    public ClickOverlay()
    {
        FormBorderStyle = FormBorderStyle.None;
        ShowInTaskbar = false;
        TopMost = true;
        StartPosition = FormStartPosition.Manual;
        Size = new Size(72, 72);
        BackColor = Color.Magenta;
        TransparencyKey = Color.Magenta;
        _timer.Tick += (_, _) =>
        {
            if (Environment.TickCount64 - _startedMs > 450)
            {
                _timer.Stop();
                Hide();
            }
            else Invalidate();
        };
    }

    protected override bool ShowWithoutActivation => true;

    protected override CreateParams CreateParams
    {
        get
        {
            CreateParams cp = base.CreateParams;
            cp.ExStyle |= WsExTransparent | WsExLayered | WsExNoActivate | WsExToolWindow;
            return cp;
        }
    }

    private const int WsExTransparent = 0x20, WsExLayered = 0x80000,
        WsExNoActivate = 0x08000000, WsExToolWindow = 0x80;

    public void ShowAt(int x, int y)
    {
        if (!IsHandleCreated && _uiContext != null
            && SynchronizationContext.Current != _uiContext)
        {
            _uiContext.Post(_ => ShowAt(x, y), null);
            return;
        }
        if (InvokeRequired)
        {
            BeginInvoke(() => ShowAt(x, y));
            return;
        }
        _x = x;
        _y = y;
        _startedMs = Environment.TickCount64;
        Location = new Point(x - Width / 2, y - Height / 2);
        if (!Visible) Show();
        BringToFront();
        Invalidate();
        _timer.Start();
    }

    protected override void OnPaint(PaintEventArgs e)
    {
        base.OnPaint(e);
        double t = Math.Min(1.0, (Environment.TickCount64 - _startedMs) / 450.0);
        int radius = (int)(8 + 24 * t);
        int alpha = (int)(230 * (1 - t));
        e.Graphics.SmoothingMode = SmoothingMode.AntiAlias;
        using var pen = new Pen(Color.FromArgb(alpha, 255, 90, 0), 3.5f);
        int cx = Width / 2, cy = Height / 2;
        e.Graphics.DrawEllipse(pen, cx - radius, cy - radius, radius * 2, radius * 2);
        using var dot = new SolidBrush(Color.FromArgb(alpha, 255, 90, 0));
        e.Graphics.FillEllipse(dot, cx - 3, cy - 3, 6, 6);
    }
}
