using System;
using System.Text.Json.Nodes;

namespace MusePair.Core
{
    /// <summary>
    /// A provisioned pairing. JSON keys are exactly the Android parser's
    /// (PairingRecord.fromJson), so a file written here imports there.
    /// Holds secrets: never log the record or its JSON.
    /// </summary>
    public sealed class PairingRecord
    {
        public string NodeId { get; set; } = "";
        public string AccessToken { get; set; } = "";
        public string RefreshToken { get; set; } = "";
        public string Username { get; set; } = "";
        public string ApiUrl { get; set; } = "";
        public string ApiUrlV2 { get; set; } = BleConstants.DefaultApiBase;
        public string NoiseHost { get; set; } = BleConstants.DefaultNoiseHost;
        public string PreferredVmId { get; set; } = "";
        public string? SdkToken { get; set; }

        public string ToJson()
        {
            var m = new JsonObject
            {
                ["node_id"] = NodeId,
                ["access_token"] = AccessToken,
                ["refresh_token"] = RefreshToken,
                ["username"] = Username,
                ["api_url"] = ApiUrl,
                ["api_url_v2"] = ApiUrlV2,
                ["noise_host"] = NoiseHost,
                ["preferred_vm_id"] = PreferredVmId,
            };
            if (SdkToken != null)
            {
                m["sdk_token"] = SdkToken;
            }
            return JsonUtil.Stringify(m);
        }

        /// <summary>Inverse of <see cref="ToJson"/>, same required keys and defaults as Android.</summary>
        public static PairingRecord FromJson(string json)
        {
            JsonObject? m = JsonNode.Parse(json.Trim()) as JsonObject;
            if (m == null)
            {
                throw new Exception("pairing record is not a JSON object");
            }
            return new PairingRecord
            {
                NodeId = Required(m, "node_id"),
                AccessToken = Required(m, "access_token"),
                RefreshToken = Required(m, "refresh_token"),
                Username = JsonUtil.Str(m, "username", ""),
                ApiUrl = JsonUtil.Str(m, "api_url", ""),
                ApiUrlV2 = JsonUtil.Str(m, "api_url_v2", BleConstants.DefaultApiBase),
                NoiseHost = JsonUtil.Str(m, "noise_host", BleConstants.DefaultNoiseHost),
                PreferredVmId = JsonUtil.Str(m, "preferred_vm_id", ""),
                SdkToken = JsonUtil.GetString(m, "sdk_token"),
            };
        }

        private static string Required(JsonObject m, string key)
        {
            string? v = JsonUtil.GetString(m, key);
            if (v == null)
            {
                throw new Exception("missing " + key);
            }
            return v;
        }

        /// <summary>Node id only — no token ever reaches a log through here.</summary>
        public override string ToString()
        {
            return "PairingRecord(" + NodeId + ")";
        }
    }
}
