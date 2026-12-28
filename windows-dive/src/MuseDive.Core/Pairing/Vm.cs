namespace MuseDive.Core;

/// <summary>One VM from /fetch_vms. Port of Android PairingRecord.Vm / VmSelector.</summary>
public sealed class Vm
{
    public string VmId = "", VmName = "", VmUrl = "", VmAuthToken = "";
    public bool IsDefault;
}

public static class VmSelector
{
    public static string SessionId(Vm vm)
    {
        if (!string.IsNullOrEmpty(vm.VmId)) return vm.VmId;
        int i = vm.VmUrl.IndexOf("://", StringComparison.Ordinal);
        if (i < 0) return "";
        string host = vm.VmUrl.Substring(i + 3);
        int dot = host.IndexOf('.');
        if (dot < 0) return "";
        string label = host.Substring(0, dot);
        foreach (char c in label)
            if (!(char.IsAsciiLetterOrDigit(c) || c == '-')) return "";
        return label;
    }

    /// <returns>(vm, sessionId) or null: preferred id, else default, else first valid.</returns>
    public static (Vm Vm, string SessionId)? Select(IReadOnlyList<Vm> vms, string? preferred)
    {
        (Vm, string)? first = null, def = null;
        foreach (Vm vm in vms)
        {
            string sid = SessionId(vm);
            if (sid.Length == 0) continue;
            if (!string.IsNullOrEmpty(preferred) && sid == preferred) return (vm, sid);
            first ??= (vm, sid);
            if (def == null && vm.IsDefault) def = (vm, sid);
        }
        return def ?? first;
    }

    public static string SanitizePreferredVm(object? v)
    {
        if (v is not string s || s.Length == 0 || s.Length > 64) return "";
        foreach (char c in s) if (c < 0x21 || c > 0x7E) return "";
        return s;
    }
}
