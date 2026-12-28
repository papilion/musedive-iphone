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
        // was dropped or garbled. Upscale 2x; windows too large for the
        // engine limit at 2x are OCR'd in overlapping tiles and merged.
        try
        {
            using var shot = new Bitmap(rect.Width, rect.Height);
            using (Graphics g = Graphics.FromImage(shot))
                g.CopyFromScreen(rect.X, rect.Y, 0, 0, rect.Size);

            var rows = new List<TextItem>();
            int lines = 0, tiles = 0;
            foreach (Rectangle tile in Tiles(rect.Width, rect.Height))
            {
                tiles++;
                double scale = Math.Min(3.0,
                    (double)OcrEngine.MaxImageDimension
                        / Math.Max(tile.Width, tile.Height));
                int imgW = Math.Max(1, (int)Math.Round(tile.Width * scale));
                int imgH = Math.Max(1, (int)Math.Round(tile.Height * scale));
                using Bitmap crop = shot.Clone(tile, shot.PixelFormat);
                using Bitmap image = Binarize(Resize(crop, imgW, imgH));
                using var bitmap = new SoftwareBitmap(
                    BitmapPixelFormat.Bgra8, imgW, imgH,
                    BitmapAlphaMode.Premultiplied);
                bitmap.CopyFromBuffer(
                    CryptographicBuffer.CreateFromByteArray(ToBgra(image)));
                Task<OcrResult> task = engine.RecognizeAsync(bitmap).AsTask();
                if (!task.Wait(TimeSpan.FromSeconds(6)))
                    return (new List<TextItem>(), "ocr_timeout: exceeded 6000 ms");
                OcrResult result = task.Result;
                lines += result.Lines.Count;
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
                if (rows.Count >= 400) break;
            }
            return (rows, "ocr_ok: " + lines + " lines, " + rows.Count
                + " rows, tiles=" + tiles + ", lang="
                + engine.RecognizerLanguage.LanguageTag);
        }
        catch (Exception e)
        {
            Exception inner = e is AggregateException agg && agg.InnerException != null
                ? agg.InnerException : e;
            return (new List<TextItem>(),
                "ocr_error: " + inner.GetType().Name + ": " + inner.Message);
        }
    }

    /// <summary>Overlapping tiles, each small enough for a 2x upscale.</summary>
    private static IEnumerable<Rectangle> Tiles(int width, int height)
    {
        int tileW = Math.Min(width, 850), tileH = Math.Min(height, 850);
        int stepX = Math.Max(1, (int)(tileW * 0.85));
        int stepY = Math.Max(1, (int)(tileH * 0.85));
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
            try
            {
                _engine = OcrEngine.TryCreateFromLanguage(new Language("ko-KR"))
                    ?? OcrEngine.TryCreateFromUserProfileLanguages();
            }
            catch (Exception) { _engine = null; }
            return _engine;
        }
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
