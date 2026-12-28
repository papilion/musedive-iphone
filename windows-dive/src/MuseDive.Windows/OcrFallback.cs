using System.Drawing;
using System.Drawing.Drawing2D;
using System.Drawing.Imaging;
using System.Runtime.InteropServices;
using MuseDive.Core;
using Windows.Globalization;
using Windows.Graphics.Imaging;
using Windows.Media.Ocr;
using Windows.Security.Cryptography;

namespace MuseDive.Windows;

/// <summary>
/// OCR fallback for custom-drawn windows whose body never enters the UIA
/// tree (Scintilla in Notepad++ is the measured case: typing lands, UIA
/// texts stay empty, SEE fails). Runs only when ScreenBrief judges the UIA
/// read sparse, and never on a policy-blocked window — the caller checks
/// WindowPolicy first, so finance/auth windows get no OCR either.
///
/// The window bitmap is read in-process and never leaves the PC; only the
/// recognized lines (with screen-pixel centres) join the snapshot, marked
/// Source="ocr". A missing ko-KR language pack or an OCR failure degrades
/// to the plain UIA read with the reason in the snapshot's OcrStatus.
/// </summary>
internal static class OcrFallback
{
    private static OcrEngine? _engine;
    private static bool _engineTried;
    private static readonly object EngineLock = new();

    // Last successful read, keyed by window rect + sampled-pixel hash.
    // SEE rechecks and repeated phone.screen calls on an unchanged window
    // reuse it instead of paying a full tiled OCR every capture (the
    // measured 10.8 s worst case was largely repeat work).
    private static (Rectangle Rect, long Hash, List<TextItem> Rows,
        string Status)? _cache;
    private static readonly object CacheLock = new();

    public static (List<TextItem> Rows, string Status) Read(WindowInfo window)
    {
        OcrEngine? engine = Engine();
        if (engine == null)
            return (new List<TextItem>(),
                "ocr_unavailable: ko-KR OCR language pack not installed");

        Rectangle screen = SystemInformation.VirtualScreen;
        var rect = Rectangle.Intersect(
            new Rectangle(window.X, window.Y, window.W, window.H), screen);
        if (rect.Width < 40 || rect.Height < 40)
            return (new List<TextItem>(), "ocr_skipped: window too small");

        // Measured on the notebook (v0.1.6): at native resolution the
        // English menus/status bar read fine but the small Korean body text
        // was dropped or garbled. Upscale; windows too large for the engine
        // limit are OCR'd in overlapping tiles and merged. v0.1.11 speed:
        // tiles run in parallel (own engine each, max 4), tiles are larger
        // with less overlap, scale 2.5x, and an unchanged window reuses the
        // cached rows. Target: full-window OCR under ~3 s, repeat ~0 ms.
        try
        {
            using var shot = new Bitmap(rect.Width, rect.Height);
            using (Graphics g = Graphics.FromImage(shot))
                g.CopyFromScreen(rect.X, rect.Y, 0, 0, rect.Size);

            long hash = SampleHash(shot);
            lock (CacheLock)
            {
                if (_cache is { } c && c.Rect == rect && c.Hash == hash)
                    return (c.Rows, c.Status + ", cached");
            }

            List<Rectangle> tiles = Tiles(rect.Width, rect.Height).ToList();
            var perTile = new (List<TextItem> Rows, int Lines)[tiles.Count];
            using var gate = new SemaphoreSlim(4);
            Task[] tasks = tiles.Select((tile, index) => Task.Run(() =>
            {
                gate.Wait();
                try { perTile[index] = ReadTile(shot, rect, tile); }
                finally { gate.Release(); }
            })).ToArray();
            if (!Task.WaitAll(tasks, TimeSpan.FromSeconds(8)))
                return (new List<TextItem>(), "ocr_timeout: exceeded 8000 ms");

            var rows = new List<TextItem>();
            int lines = 0;
            foreach ((List<TextItem> tileRows, int tileLines) in perTile)
            {
                lines += tileLines;
                foreach (TextItem row in tileRows)
                {
                    AddRow(rows, row);
                    if (rows.Count >= 400) break;
                }
            }
            string status = "ocr_ok: " + lines + " lines, " + rows.Count
                + " rows, tiles=" + tiles.Count + ", lang="
                + engine.RecognizerLanguage.LanguageTag;
            lock (CacheLock) _cache = (rect, hash, rows, status);
            return (rows, status);
        }
        catch (Exception e)
        {
            Exception inner = e is AggregateException agg && agg.InnerException != null
                ? agg.InnerException : e;
            return (new List<TextItem>(),
                "ocr_error: " + inner.GetType().Name + ": " + inner.Message);
        }
    }

    private static (List<TextItem> Rows, int Lines) ReadTile(
        Bitmap shot, Rectangle rect, Rectangle tile)
    {
        OcrEngine engine = NewEngine()
            ?? throw new InvalidOperationException("OCR engine unavailable");
        double scale = Math.Min(2.5,
            (double)OcrEngine.MaxImageDimension
                / Math.Max(tile.Width, tile.Height));
        int imgW = Math.Max(1, (int)Math.Round(tile.Width * scale));
        int imgH = Math.Max(1, (int)Math.Round(tile.Height * scale));
        Bitmap crop;
        lock (shot) crop = shot.Clone(tile, shot.PixelFormat);
        using Bitmap owned = crop;
        using Bitmap image = Binarize(Resize(owned, imgW, imgH));
        using var bitmap = new SoftwareBitmap(
            BitmapPixelFormat.Bgra8, imgW, imgH,
            BitmapAlphaMode.Premultiplied);
        bitmap.CopyFromBuffer(
            CryptographicBuffer.CreateFromByteArray(ToBgra(image)));
        OcrResult result = engine.RecognizeAsync(bitmap).AsTask()
            .GetAwaiter().GetResult();
        var rows = new List<TextItem>();
        foreach (OcrLine line in result.Lines)
        {
            string text = line.Text.Trim();
            if (text.Length == 0 || line.Words.Count == 0) continue;
            AddRow(rows, Row(text, Union(line.Words, 0, line.Words.Count),
                rect, tile, scale));
            // Word n-grams so a plan SEE for a phrase inside a
            // longer line still exact-matches.
            for (int n = 2; n <= 4 && n < line.Words.Count; n++)
                for (int i = 0; i + n <= line.Words.Count; i++)
                {
                    string phrase = string.Join(" ",
                        line.Words.Skip(i).Take(n).Select(w => w.Text));
                    AddRow(rows, Row(phrase,
                        Union(line.Words, i, n), rect, tile, scale)
                        with { ControlType = "OcrPhrase" });
                }
        }
        return (rows, result.Lines.Count);
    }

    /// <summary>Cheap change detector: FNV over a sampled pixel grid.</summary>
    private static long SampleHash(Bitmap shot)
    {
        var area = new Rectangle(0, 0, shot.Width, shot.Height);
        BitmapData data = shot.LockBits(area, ImageLockMode.ReadOnly,
            PixelFormat.Format32bppArgb);
        try
        {
            int stride = data.Stride;
            var buffer = new byte[stride * shot.Height];
            Marshal.Copy(data.Scan0, buffer, 0, buffer.Length);
            long hash = unchecked((long)1469598103934665603UL);
            int stepY = Math.Max(1, shot.Height / 64);
            int stepX = Math.Max(1, shot.Width / 64);
            for (int y = 0; y < shot.Height; y += stepY)
                for (int x = 0; x < shot.Width; x += stepX)
                {
                    int i = y * stride + x * 4;
                    hash = unchecked((hash ^ buffer[i]) * 1099511628211L);
                    hash = unchecked((hash ^ buffer[i + 1]) * 1099511628211L);
                    hash = unchecked((hash ^ buffer[i + 2]) * 1099511628211L);
                }
            return hash;
        }
        finally { shot.UnlockBits(data); }
    }

    /// <summary>Overlapping tiles, each small enough for the upscale.</summary>
    private static IEnumerable<Rectangle> Tiles(int width, int height)
    {
        int tileW = Math.Min(width, 1100), tileH = Math.Min(height, 1100);
        int stepX = Math.Max(1, (int)(tileW * 0.88));
        int stepY = Math.Max(1, (int)(tileH * 0.88));
        for (int y = 0; ; y += stepY)
        {
            int top = Math.Min(y, height - tileH);
            for (int x = 0; ; x += stepX)
            {
                int left = Math.Min(x, width - tileW);
                yield return new Rectangle(left, top, tileW, tileH);
                if (left + tileW >= width) break;
            }
            if (top + tileH >= height) break;
        }
    }

    /// <summary>Drop tile-overlap duplicates: same text at about the same spot.</summary>
    private static void AddRow(List<TextItem> rows, TextItem row)
    {
        foreach (TextItem kept in rows)
            if (string.Equals(kept.Text, row.Text, StringComparison.Ordinal) &&
                Math.Abs(kept.Y - row.Y) <= 16)
                return;
        rows.Add(row);
    }

    private static OcrEngine? Engine()
    {
        lock (EngineLock)
        {
            if (_engineTried) return _engine;
            _engineTried = true;
            _engine = NewEngine();
            return _engine;
        }
    }

    private static OcrEngine? NewEngine()
    {
        try
        {
            return OcrEngine.TryCreateFromLanguage(new Language("ko-KR"))
                ?? OcrEngine.TryCreateFromUserProfileLanguages();
        }
        catch (Exception) { return null; }
    }

    private static TextItem Row(string text, global::Windows.Foundation.Rect r,
        Rectangle window, Rectangle tile, double scale) => new(
        text,
        window.X + tile.X + (int)Math.Round((r.X + r.Width / 2) / scale),
        window.Y + tile.Y + (int)Math.Round((r.Y + r.Height / 2) / scale),
        Math.Max(1, (int)Math.Round(r.Width / scale)),
        Math.Max(1, (int)Math.Round(r.Height / scale)),
        ControlType: "OcrLine", Source: "ocr");

    private static global::Windows.Foundation.Rect Union(
        IReadOnlyList<OcrWord> words, int start, int count)
    {
        global::Windows.Foundation.Rect r = words[start].BoundingRect;
        double left = r.X, top = r.Y, right = r.X + r.Width, bottom = r.Y + r.Height;
        for (int i = start + 1; i < start + count; i++)
        {
            r = words[i].BoundingRect;
            left = Math.Min(left, r.X);
            top = Math.Min(top, r.Y);
            right = Math.Max(right, r.X + r.Width);
            bottom = Math.Max(bottom, r.Y + r.Height);
        }
        return new global::Windows.Foundation.Rect(left, top, right - left, bottom - top);
    }

    /// <summary>
    /// Grayscale + threshold. Small Korean glyphs at 2x still fragmented in
    /// the notebook measurement; a hard black-on-white image at 3x gives
    /// the recognizer cleaner strokes. Dark windows are inverted first so
    /// the result is always dark text on light ground.
    /// </summary>
    private static Bitmap Binarize(Bitmap source)
    {
        var area = new Rectangle(0, 0, source.Width, source.Height);
        BitmapData data = source.LockBits(area, ImageLockMode.ReadWrite,
            PixelFormat.Format32bppArgb);
        try
        {
            int stride = data.Stride;
            var buffer = new byte[stride * source.Height];
            Marshal.Copy(data.Scan0, buffer, 0, buffer.Length);
            long sum = 0;
            for (int i = 0; i < buffer.Length; i += 4)
                sum += (buffer[i] * 29 + buffer[i + 1] * 150 + buffer[i + 2] * 77) >> 8;
            bool dark = sum / (buffer.Length / 4) < 128;
            for (int i = 0; i < buffer.Length; i += 4)
            {
                int lum = (buffer[i] * 29 + buffer[i + 1] * 150 + buffer[i + 2] * 77) >> 8;
                if (dark) lum = 255 - lum;
                byte v = lum < 170 ? (byte)0 : (byte)255;
                buffer[i] = buffer[i + 1] = buffer[i + 2] = v;
                buffer[i + 3] = 255;
            }
            Marshal.Copy(buffer, 0, data.Scan0, buffer.Length);
            return source;
        }
        finally { source.UnlockBits(data); }
    }

    private static Bitmap Resize(Bitmap source, int width, int height)
    {
        var output = new Bitmap(width, height);
        using Graphics g = Graphics.FromImage(output);
        g.InterpolationMode = InterpolationMode.HighQualityBicubic;
        g.DrawImage(source, 0, 0, width, height);
        return output;
    }

    private static byte[] ToBgra(Bitmap bitmap)
    {
        var area = new Rectangle(0, 0, bitmap.Width, bitmap.Height);
        BitmapData data = bitmap.LockBits(area, ImageLockMode.ReadOnly,
            PixelFormat.Format32bppArgb);
        try
        {
            var bytes = new byte[bitmap.Width * bitmap.Height * 4];
            for (int y = 0; y < bitmap.Height; y++)
                Marshal.Copy(data.Scan0 + y * data.Stride,
                    bytes, y * bitmap.Width * 4, bitmap.Width * 4);
            return bytes;
        }
        finally { bitmap.UnlockBits(data); }
    }
}
