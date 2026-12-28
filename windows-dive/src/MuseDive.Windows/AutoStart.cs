using Microsoft.Win32;

namespace MuseDive.Windows;

/// <summary>
/// Login autostart via HKCU Run (per-user, no admin). The app starts with
/// --tray: tray icon visible, main window hidden. The armed state itself is
/// restored from settings only when the user left that option on.
/// </summary>
internal static class AutoStart
{
    private const string RunKey =
        @"Software\Microsoft\Windows\CurrentVersion\Run";
    private const string ValueName = "MuseDiveWindows";

    /// <summary>Command line that relaunches this app in tray mode. Handles
    /// both the single-file exe and `dotnet musedive-windows.dll` hosting.</summary>
    public static string LaunchCommand()
    {
        string exe = Environment.ProcessPath ?? "musedive-windows.exe";
        string name = Path.GetFileNameWithoutExtension(exe);
        if (name.Equals("dotnet", StringComparison.OrdinalIgnoreCase))
        {
            string dll = Path.Combine(AppContext.BaseDirectory,
                "musedive-windows.dll");
            return "\"" + exe + "\" \"" + dll + "\" --tray";
        }
        return "\"" + exe + "\" --tray";
    }

    /// <summary>Write or remove the Run entry. Returns null on success,
    /// else the error message (shown in the log, never silent).</summary>
    public static string? Apply(bool enabled)
    {
        try
        {
            using RegistryKey key = Registry.CurrentUser.CreateSubKey(RunKey);
            if (enabled)
                key.SetValue(ValueName, LaunchCommand(), RegistryValueKind.String);
            else
                key.DeleteValue(ValueName, throwOnMissingValue: false);
            return null;
        }
        catch (Exception e)
        {
            return e.Message;
        }
    }

    public static bool IsRegistered()
    {
        try
        {
            using RegistryKey? key = Registry.CurrentUser.OpenSubKey(RunKey);
            return key?.GetValue(ValueName) is string s && s.Length > 0;
        }
        catch (Exception)
        {
            return false;
        }
    }
}
