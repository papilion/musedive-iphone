using System;
using System.Collections.Generic;

namespace MusePair.Core
{
    /// <summary>Host allow-list, identical to the Android PairingRecord.ServerHosts.</summary>
    public static class ServerHosts
    {
        private static readonly HashSet<string> AllowedApi = new HashSet<string>(StringComparer.Ordinal)
        {
            "https://api.muse.ai",
            "https://hatch-api.meta.ai",
        };

        private static readonly HashSet<string> AllowedNoise = new HashSet<string>(StringComparer.Ordinal)
        {
            "hatch.metaaivm.com",
        };

        internal static bool ApiAllowed(string? u)
        {
            return string.IsNullOrEmpty(u) || AllowedApi.Contains(u);
        }

        internal static bool NoiseAllowed(string? h)
        {
            return string.IsNullOrEmpty(h) || AllowedNoise.Contains(h);
        }

        /// <summary>
        /// API root for a saved api_url_v2: the value itself only when allow-listed,
        /// otherwise the default base. No trailing slash.
        /// </summary>
        public static string ApiRoot(string? v2)
        {
            string c = ApiAllowed(v2) && !string.IsNullOrEmpty(v2) ? v2 : BleConstants.DefaultApiBase;
            return c.EndsWith("/", StringComparison.Ordinal) ? c.Substring(0, c.Length - 1) : c;
        }

        internal static string NoiseHost(string? saved)
        {
            return !string.IsNullOrEmpty(saved) && NoiseAllowed(saved)
                ? saved
                : BleConstants.DefaultNoiseHost;
        }
    }
}
