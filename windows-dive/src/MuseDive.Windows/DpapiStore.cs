using System.Runtime.InteropServices;
using System.Text;
using System.Text.Json.Nodes;
using MuseDive.Core;

namespace MuseDive.Windows;

/// <summary>
/// Pairing record at rest: DPAPI (CurrentUser) encrypted file under
/// %LOCALAPPDATA%\MuseDiveWindows. P/Invoke to crypt32 directly so the app
/// keeps its zero-NuGet rule. The plaintext JSON exists only in memory.
/// </summary>
internal sealed class DpapiPairingStore : IPairingStore
{
    public static string AppDir => Path.Combine(
        Environment.GetFolderPath(Environment.SpecialFolder.LocalApplicationData),
        "MuseDiveWindows");

    private static string PairingPath => Path.Combine(AppDir, "pairing.dpapi");

    public PairingRecord? Load()
    {
        if (!File.Exists(PairingPath)) return null;
        byte[] encrypted = File.ReadAllBytes(PairingPath);
        byte[] plain = Dpapi.Unprotect(encrypted);
        return PairingRecord.FromJson(Encoding.UTF8.GetString(plain));
    }

    public void Save(PairingRecord record)
    {
        Directory.CreateDirectory(AppDir);
        byte[] encrypted = Dpapi.Protect(Encoding.UTF8.GetBytes(record.ToJson()));
        string tmp = PairingPath + ".tmp";
        File.WriteAllBytes(tmp, encrypted);
        File.Move(tmp, PairingPath, overwrite: true);
    }

    public void Clear()
    {
        if (File.Exists(PairingPath)) File.Delete(PairingPath);
    }
}

internal static class Dpapi
{
    [StructLayout(LayoutKind.Sequential)]
    private struct DataBlob
    {
        public int Size;
        public IntPtr Data;
    }

    private const int CryptProtectUiForbidden = 0x1;

    public static byte[] Protect(byte[] plain) => Call(plain, protect: true);
    public static byte[] Unprotect(byte[] encrypted) => Call(encrypted, protect: false);

    private static byte[] Call(byte[] input, bool protect)
    {
        IntPtr inPtr = Marshal.AllocHGlobal(input.Length);
        try
        {
            Marshal.Copy(input, 0, inPtr, input.Length);
            var inBlob = new DataBlob { Size = input.Length, Data = inPtr };
            var outBlob = new DataBlob();
            bool ok = protect
                ? CryptProtectData(ref inBlob, "MuseDive Windows pairing", IntPtr.Zero,
                    IntPtr.Zero, IntPtr.Zero, CryptProtectUiForbidden, ref outBlob)
                : CryptUnprotectData(ref inBlob, IntPtr.Zero, IntPtr.Zero,
                    IntPtr.Zero, IntPtr.Zero, CryptProtectUiForbidden, ref outBlob);
            if (!ok)
                throw new InvalidOperationException(
                    "DPAPI " + (protect ? "protect" : "unprotect") + " failed, error "
                    + Marshal.GetLastWin32Error());
            try
            {
                byte[] output = new byte[outBlob.Size];
                Marshal.Copy(outBlob.Data, output, 0, outBlob.Size);
                return output;
            }
            finally { LocalFree(outBlob.Data); }
        }
        finally { Marshal.FreeHGlobal(inPtr); }
    }

    [DllImport("crypt32.dll", SetLastError = true, CharSet = CharSet.Unicode)]
    private static extern bool CryptProtectData(ref DataBlob dataIn, string? description,
        IntPtr optionalEntropy, IntPtr reserved, IntPtr promptStruct, int flags,
        ref DataBlob dataOut);

    [DllImport("crypt32.dll", SetLastError = true, CharSet = CharSet.Unicode)]
    private static extern bool CryptUnprotectData(ref DataBlob dataIn,
        IntPtr description, IntPtr optionalEntropy, IntPtr reserved,
        IntPtr promptStruct, int flags, ref DataBlob dataOut);

    [DllImport("kernel32.dll")]
    private static extern IntPtr LocalFree(IntPtr memory);
}

/// <summary>Non-secret settings (policy toggles). Plain JSON beside the pairing file.</summary>
internal sealed class AppSettings
{
    public bool BlockFinanceAuth { get; set; } = true;
    public string ExtraBlocked { get; set; } = "";
    /// <summary>Launch at login (HKCU Run), tray-resident. Default on.</summary>
    public bool AutoStart { get; set; } = true;
    /// <summary>Restore the armed state the user last left. Default on.</summary>
    public bool RestoreArmed { get; set; } = true;
    /// <summary>Last armed state chosen by the user (not shutdown disarm).</summary>
    public bool Armed { get; set; }

    private static string SettingsPath =>
        Path.Combine(DpapiPairingStore.AppDir, "settings.json");

    public static AppSettings Load()
    {
        try
        {
            if (File.Exists(SettingsPath) &&
                JsonNode.Parse(File.ReadAllText(SettingsPath)) is JsonObject o)
            {
                return new AppSettings
                {
                    BlockFinanceAuth = o["block_finance_auth"] is not JsonValue v ||
                        !v.TryGetValue(out bool b) || b,
                    ExtraBlocked = o["extra_blocked"]?.GetValue<string>() ?? "",
                    AutoStart = o["auto_start"] is not JsonValue a ||
                        !a.TryGetValue(out bool ab) || ab,
                    RestoreArmed = o["restore_armed"] is not JsonValue r ||
                        !r.TryGetValue(out bool rb) || rb,
                    Armed = o["armed"] is JsonValue av &&
                        av.TryGetValue(out bool arb) && arb,
                };
            }
        }
        catch (Exception) { /* corrupt settings: defaults, finance block on */ }
        return new AppSettings();
    }

    public void Save()
    {
        Directory.CreateDirectory(DpapiPairingStore.AppDir);
        var o = new JsonObject
        {
            ["block_finance_auth"] = BlockFinanceAuth,
            ["extra_blocked"] = ExtraBlocked,
            ["auto_start"] = AutoStart,
            ["restore_armed"] = RestoreArmed,
            ["armed"] = Armed,
        };
        File.WriteAllText(SettingsPath, o.ToJsonString());
    }
}
