using System;
using System.Collections.Generic;
using System.Globalization;
using System.Numerics;
using System.Security.Cryptography;
using System.Text;
using System.Text.Json.Nodes;

namespace MusePair.Core
{
    /// <summary>
    /// BLE pairing v5 (community, confirm_app), transport-agnostic. A direct
    /// port of the verified Android PairingSession (upstream MusePairingSession
    /// plus the message routing of MuseBLEPeripheral): state strings, actions,
    /// counter rules, host allow-list and the wifi_scan stub are identical.
    ///
    /// API for the BLE GATT server:
    ///   var s = new PairingSession(sdkToken);   // sdkToken must start "mgst_", length &gt;= 12
    ///                                           // (the app checks, as upstream does); node/mac generated
    ///   s.NodeId / s.DeviceId / s.Mac
    ///   List&lt;byte[]&gt; replies = s.HandleMessage(assembledBytes);  // one whole (un-chunked) RX
    ///                                           // message in, whole TX messages out, in order. The app
    ///                                           // chunks each with BleFraming.EncodeChunks(msg, mtu)
    ///                                           // and notifies.
    ///   PairingRecord? r = s.TakeProvisionedRecord();  // non-null once provision_v2 was accepted
    ///                                           // (wifi_connecting/wifi_connected already queued)
    ///   // then, off the BLE thread: GET ServerHosts.ApiRoot(r.ApiUrlV2) + "/fetch_vms" with
    ///   //   Authorization: Bearer r.AccessToken, X-API-Version: 1.0.0  -&gt; 200 and vm_list present?
    ///   List&lt;byte[]&gt; tail = s.FinishProvision(authOk, savedOk);  // auth_ok / error_auth_failed / error_storage
    ///   s.Reset();                              // on unsubscribe/disconnect
    ///   s.IsConfirmed / s.State                 // "idle|waitClientFinished|ready|provisioning"
    ///
    /// Upstream stops advertising 1.2 s after auth_ok and staggers TX chunks 50 ms; that timing
    /// is the app's. Not thread-safe: call from one thread (FinishProvision may be called from
    /// the verify thread if the app serialises it with HandleMessage). Tokens are never logged.
    /// </summary>
    public sealed class PairingSession
    {
        public const int Version = 5;
        public const string PolicyApp = "confirm_app";
        public const string PolicyButton = "confirm_press";

        internal const string Model = "hatch_link";
        internal const string CipherSuite = "p256-hkdf-sha256-aes-gcm-v1";
        internal const string AuthCommunity = "none";
        internal const string AuthOfficial = "fleet_ecdsa_p256_v1";
        internal const string RecordLabel = "hatch-link ble setup v1";

        private static readonly HashSet<string> PlaintextStatuses = new HashSet<string>(StringComparer.Ordinal)
        {
            "error_encryption_required",
            "error_pairing_invalid_hello",
            "error_pairing_unavailable",
            "error_pairing_decrypt",
        };

        private static readonly HashSet<string> Sensitive = new HashSet<string>(StringComparer.Ordinal)
        {
            "provision", "provision_v2", "wifi_scan", "ota",
            "device.ota", "unpair", "set_wifi", "set_auth",
        };

        private readonly string? _sdkToken;
        private byte[]? _rxKey;
        private byte[]? _txKey;
        private string _sessionIdB64 = "";
        private long _rxCounter;
        private long _txCounter;
        private bool _plaintextBlocked;
        private bool _verifyInFlight;
        private PairingRecord? _provisioned;

        public PairingSession(string sdkToken)
            : this(sdkToken, RandomNumberGenerator.GetInt32(0x1000000).ToString("x6", CultureInfo.InvariantCulture))
        {
        }

        private PairingSession(string sdkToken, string hex6)
            : this(
                "gadget-" + hex6,
                "hatch-link:02:ad:70:" + hex6.Substring(0, 2) + ":"
                    + hex6.Substring(2, 2) + ":" + hex6.Substring(4),
                "02:ad:70:" + hex6.Substring(0, 2) + ":"
                    + hex6.Substring(2, 2) + ":" + hex6.Substring(4),
                BleConstants.FirmwareVersion,
                sdkToken,
                PolicyApp)
        {
        }

        public PairingSession(
            string nodeId,
            string deviceId,
            string mac,
            string firmwareVersion,
            string sdkToken,
            string pairingPolicy)
        {
            NodeId = nodeId;
            DeviceId = deviceId;
            Mac = mac;
            FirmwareVersion = string.IsNullOrEmpty(firmwareVersion) ? "unknown" : firmwareVersion;
            _sdkToken = sdkToken;
            PairingPolicy = pairingPolicy;
            State = "idle";
        }

        public string NodeId { get; }
        public string DeviceId { get; }
        public string Mac { get; }
        public string FirmwareVersion { get; }
        public string PairingPolicy { get; }

        /// <summary>"idle", "waitClientFinished", "ready" or "provisioning".</summary>
        public string State { get; private set; }

        public bool IsConfirmed
        {
            get { return State == "ready" || State == "provisioning"; }
        }

        public void Reset()
        {
            State = "idle";
            _rxKey = null;
            _txKey = null;
            _sessionIdB64 = "";
            _rxCounter = 0;
            _txCounter = 0;
            _plaintextBlocked = false;
            _verifyInFlight = false;
            _provisioned = null;
        }

        public JsonObject DeviceInfo(bool networkReady)
        {
            return new JsonObject
            {
                ["type"] = "device_info",
                ["node_id"] = NodeId,
                ["version"] = FirmwareVersion,
                ["firmware_version"] = FirmwareVersion,
                ["device_id"] = DeviceId,
                ["mac"] = Mac,
                ["model"] = Model,
                ["pairing_protocol"] = Version,
                ["pairing_auth"] = AuthCommunity,
                ["pairing_auth_epoch"] = 0,
                ["pairing_policy"] = PairingPolicy,
                ["build_sha"] = "",
                ["network_ready"] = networkReady,
            };
        }

        internal static string Transcript(
            bool community, int epoch, string policy, string deviceId, string nodeId,
            string mac, string fw, string mPub, string dPub, string mNonce, string dNonce)
        {
            string v = Version.ToString(CultureInfo.InvariantCulture);
            return string.Join(
                "\n",
                "hatch-link-pairing-v" + v,
                "version=" + v,
                "initiator_role=mobile",
                "responder_role=link",
                "device_id=" + deviceId,
                "node_id=" + nodeId,
                "mac=" + mac,
                "model=" + Model,
                "firmware_version=" + fw,
                "selected_cipher_suite=" + CipherSuite,
                "pairing_auth=" + (community ? AuthCommunity : AuthOfficial),
                "pairing_auth_epoch=" + epoch.ToString(CultureInfo.InvariantCulture),
                "pairing_policy=" + policy,
                "confirm_timeout_seconds=" + (PolicyButton == policy ? "60" : "0"),
                "mobile_pub=" + mPub,
                "device_pub=" + dPub,
                "mobile_nonce=" + mNonce,
                "device_nonce=" + dNonce);
        }

        /// <returns>{ mobileTx, mobileRx, sessionId16 }</returns>
        internal static byte[][] DeriveSessionKeys(byte[] ecdh, byte[] mNonce, byte[] dNonce, byte[] transcriptHash)
        {
            byte[] salt = CryptoHelpers.Sha256(mNonce, dNonce, transcriptHash);
            byte[] secret = CryptoHelpers.Hkdf(ecdh, salt, CryptoHelpers.Utf8(RecordLabel), 32);
            byte[] tx = CryptoHelpers.HkdfExpand(secret, CryptoHelpers.Utf8("mobile->device"), 32);
            byte[] rx = CryptoHelpers.HkdfExpand(secret, CryptoHelpers.Utf8("device->mobile"), 32);
            byte[] sidFull = CryptoHelpers.Sha256(
                CryptoHelpers.Utf8("hatch-link session id v1"), transcriptHash, ecdh);
            var sid = new byte[16];
            Array.Copy(sidFull, 0, sid, 0, 16);
            return new byte[][] { tx, rx, sid };
        }

        internal static byte[] RecordNonce(int direction, long counter)
        {
            var n = new byte[12];
            n[0] = (byte)direction;
            for (int i = 0; i < 8; i++)
            {
                n[11 - i] = (byte)(counter >> (8 * i));
            }
            return n;
        }

        internal static byte[] RecordAad(string sid, int direction, long counter)
        {
            return CryptoHelpers.Utf8(
                RecordLabel + "|" + sid + "|" + (direction == 0 ? "m2d" : "d2m")
                + "|" + counter.ToString(CultureInfo.InvariantCulture));
        }

        internal JsonObject HandleHello(JsonObject msg)
        {
            return HandleHello(msg, null, null);
        }

        /// <summary>Fixed key/nonce only for the upstream test vector.</summary>
        internal JsonObject HandleHello(JsonObject msg, BigInteger? fixedScalar, byte[]? fixedNonce)
        {
            double version;
            if (!JsonUtil.TryGetNumber(msg["version"], out version)
                || (int)version != Version
                || JsonUtil.GetString(msg, "pairing_auth") != AuthCommunity
                || JsonUtil.GetString(msg, "pairing_policy") != PairingPolicy)
            {
                throw new Exception("error_pairing_invalid_hello");
            }
            Reset();
            byte[] mPub;
            byte[] mNonce;
            BigInteger[] peer;
            try
            {
                mPub = CryptoHelpers.Base64UrlDecode(msg["mobile_pub"]);
                mNonce = CryptoHelpers.Base64UrlDecode(msg["mobile_nonce"]);
                if (mPub.Length != 65 || mPub[0] != 4 || mNonce.Length != 16)
                {
                    throw new Exception("x");
                }
                peer = P256.Decode(mPub);
            }
            catch (Exception)
            {
                Reset();
                throw new Exception("error_pairing_invalid_hello");
            }

            BigInteger scalar = fixedScalar ?? P256.RandomScalar();
            BigInteger[]? devicePoint = P256.Multiply(scalar, P256.G);
            if (devicePoint == null)
            {
                Reset();
                throw new Exception("error_pairing_invalid_hello");
            }
            byte[] dPub = P256.Encode(devicePoint);
            byte[] dNonce = fixedNonce ?? CryptoHelpers.RandomBytes(16);
            string t = Transcript(
                true, 0, PairingPolicy, DeviceId, NodeId, Mac, FirmwareVersion,
                CryptoHelpers.Base64Url(mPub), CryptoHelpers.Base64Url(dPub),
                CryptoHelpers.Base64Url(mNonce), CryptoHelpers.Base64Url(dNonce));
            byte[] th = CryptoHelpers.Sha256(CryptoHelpers.Utf8(t));
            BigInteger[]? shared = P256.Multiply(scalar, peer);
            if (shared == null)
            {
                Reset();
                throw new Exception("error_pairing_invalid_hello");
            }
            byte[][] keys = DeriveSessionKeys(P256.Fixed32(shared[0]), mNonce, dNonce, th);
            _rxKey = keys[0];
            _txKey = keys[1];
            _sessionIdB64 = CryptoHelpers.Base64Url(keys[2]);
            _rxCounter = 0;
            _txCounter = 0;
            State = "waitClientFinished";

            var reply = new JsonObject
            {
                ["type"] = "pairing_ready",
                ["version"] = Version,
                ["device_id"] = DeviceId,
                ["node_id"] = NodeId,
                ["mac"] = Mac,
                ["model"] = Model,
                ["firmware_version"] = FirmwareVersion,
                ["pairing_auth"] = AuthCommunity,
                ["pairing_auth_epoch"] = 0,
                ["pairing_policy"] = PairingPolicy,
                ["device_pub"] = CryptoHelpers.Base64Url(dPub),
                ["device_nonce"] = CryptoHelpers.Base64Url(dNonce),
                ["transcript_hash"] = CryptoHelpers.Base64Url(th),
                ["session_id"] = _sessionIdB64,
            };
            if (PolicyButton == PairingPolicy)
            {
                reply["confirm_timeout_seconds"] = 60;
            }
            return reply;
        }

        internal string Decrypt(JsonObject env)
        {
            byte[]? rxKey = _rxKey;
            if (State == "idle" || rxKey == null)
            {
                Reset();
                throw new Exception("error_pairing_decrypt");
            }
            try
            {
                string? counterText = JsonUtil.GetString(env, "counter");
                if (JsonUtil.GetString(env, "session_id") != _sessionIdB64
                    || counterText == null
                    || !IsDigits(counterText))
                {
                    throw new Exception("x");
                }
                long counter = long.Parse(counterText, NumberStyles.None, CultureInfo.InvariantCulture);
                if (counter != _rxCounter)
                {
                    throw new Exception("x");
                }
                byte[] ct = CryptoHelpers.Base64UrlDecode(env["ciphertext"], 16384);
                byte[] tag = CryptoHelpers.Base64UrlDecode(env["tag"]);
                if (tag.Length != 16)
                {
                    throw new Exception("x");
                }
                byte[] plain = CryptoHelpers.AesGcmDecrypt(
                    rxKey,
                    RecordNonce(0, counter),
                    RecordAad(_sessionIdB64, 0, counter),
                    CryptoHelpers.Concat(ct, tag));
                _rxCounter++;
                return Encoding.UTF8.GetString(plain);
            }
            catch (Exception)
            {
                Reset();
                throw new Exception("error_pairing_decrypt");
            }
        }

        private static bool IsDigits(string s)
        {
            if (s.Length == 0)
            {
                return false;
            }
            foreach (char c in s)
            {
                if (c < '0' || c > '9')
                {
                    return false;
                }
            }
            return true;
        }

        internal bool HandleClientFinished(JsonObject cmd)
        {
            if (cmd.Count != 1
                || JsonUtil.GetString(cmd, "action") != "pairing_client_finished"
                || State != "waitClientFinished"
                || _rxCounter != 1)
            {
                Reset();
                return false;
            }
            State = "ready";
            return true;
        }

        internal bool MarkProvisioning()
        {
            if (State == "ready")
            {
                State = "provisioning";
            }
            return State == "provisioning";
        }

        internal JsonObject? EncryptJson(string plaintext)
        {
            byte[]? txKey = _txKey;
            if (State == "idle" || txKey == null)
            {
                return null;
            }
            try
            {
                long c = _txCounter;
                byte[] sealedBytes = CryptoHelpers.AesGcmEncrypt(
                    txKey,
                    RecordNonce(1, c),
                    RecordAad(_sessionIdB64, 1, c),
                    CryptoHelpers.Utf8(plaintext));
                _txCounter++;
                var ct = new byte[sealedBytes.Length - 16];
                var tag = new byte[16];
                Array.Copy(sealedBytes, 0, ct, 0, ct.Length);
                Array.Copy(sealedBytes, ct.Length, tag, 0, 16);
                return new JsonObject
                {
                    ["type"] = "pairing_encrypted",
                    ["session_id"] = _sessionIdB64,
                    ["counter"] = c.ToString(CultureInfo.InvariantCulture),
                    ["ciphertext"] = CryptoHelpers.Base64Url(ct),
                    ["tag"] = CryptoHelpers.Base64Url(tag),
                };
            }
            catch (Exception)
            {
                return null;
            }
        }

        internal JsonObject? EncryptStatus(string status)
        {
            var m = new JsonObject
            {
                ["type"] = "status",
                ["status"] = status,
            };
            if (!string.IsNullOrEmpty(_sdkToken) && status == "pairing_confirmed")
            {
                m["sdk_token"] = _sdkToken;
            }
            return EncryptJson(JsonUtil.Stringify(m));
        }

        // ---- message routing (upstream MuseBLEPeripheral.handleMessage) ----

        /// <summary>One whole RX message in, whole TX messages out, in order.</summary>
        public List<byte[]> HandleMessage(byte[] raw)
        {
            var output = new List<byte[]>();
            Route(raw, false, output);
            return output;
        }

        private static void SendJson(List<byte[]> output, JsonObject? o)
        {
            if (o != null)
            {
                output.Add(CryptoHelpers.Utf8(JsonUtil.Stringify(o)));
            }
        }

        private void SendStatus(List<byte[]> output, string status)
        {
            JsonObject? env = EncryptStatus(status);
            if (env != null)
            {
                SendJson(output, env);
            }
            else if (!_plaintextBlocked && PlaintextStatuses.Contains(status))
            {
                // Raw status text, not JSON — as upstream sends it.
                output.Add(CryptoHelpers.Utf8(status));
            }
        }

        private void Route(byte[] raw, bool decrypted, List<byte[]> output)
        {
            JsonObject obj;
            try
            {
                JsonObject? parsed = JsonNode.Parse(Encoding.UTF8.GetString(raw)) as JsonObject;
                if (parsed == null)
                {
                    throw new Exception("x");
                }
                obj = parsed;
            }
            catch (Exception)
            {
                SendStatus(output, "error_invalid_command");
                return;
            }

            string action = JsonUtil.Str(obj, "action", "");
            // Upstream reads only "action"; tolerate the envelope's own "type" spelling too.
            if (action.Length == 0 && JsonUtil.GetString(obj, "type") == "pairing_encrypted")
            {
                action = "pairing_encrypted";
            }

            if (!decrypted && action == "pairing_client_hello")
            {
                try
                {
                    JsonObject ready = HandleHello(obj);
                    _plaintextBlocked = true;
                    SendJson(output, ready);
                }
                catch (Exception e)
                {
                    SendStatus(
                        output,
                        e.Message.StartsWith("error_", StringComparison.Ordinal)
                            ? e.Message
                            : "error_pairing_invalid_hello");
                }
            }
            else if (!decrypted && action == "pairing_encrypted")
            {
                try
                {
                    Route(CryptoHelpers.Utf8(Decrypt(obj)), true, output);
                }
                catch (Exception)
                {
                    SendStatus(output, "error_pairing_decrypt");
                }
            }
            else if (action == "get_device_info")
            {
                SendJson(output, DeviceInfo(true));
            }
            else if (!decrypted && _plaintextBlocked)
            {
                // ignore plaintext after pairing started
            }
            else if (!decrypted && Sensitive.Contains(action))
            {
                SendStatus(output, "error_encryption_required");
            }
            else if (decrypted && action == "pairing_client_finished")
            {
                SendStatus(output, HandleClientFinished(obj) ? "pairing_confirmed" : "error_pairing_decrypt");
            }
            else if (decrypted && Sensitive.Contains(action) && !IsConfirmed)
            {
                SendStatus(output, "error_pairing_confirm_required");
            }
            else if (decrypted && action == "wifi_scan")
            {
                // The laptop is already on a network; offer exactly that, as Android does.
                var networks = new JsonArray();
                networks.Add((JsonNode?)new JsonObject
                {
                    ["ssid"] = "Use current connection",
                    ["rssi"] = -40,
                    ["secure"] = false,
                });
                var result = new JsonObject
                {
                    ["type"] = "wifi_scan_result",
                    ["networks"] = networks,
                };
                SendJson(output, EncryptJson(JsonUtil.Stringify(result)));
            }
            else if (decrypted && action == "provision_v2")
            {
                Provision(obj, output);
            }
            else
            {
                SendStatus(output, "error_unknown_action");
            }
        }

        private void Provision(JsonObject cmd, List<byte[]> output)
        {
            if (JsonUtil.GetString(cmd, "ssid") == null
                || JsonUtil.GetString(cmd, "password") == null
                || JsonUtil.Str(cmd, "access_token", "").Length == 0
                || JsonUtil.Str(cmd, "refresh_token", "").Length == 0
                || JsonUtil.GetString(cmd, "token_type") != "device")
            {
                SendStatus(output, "error_missing_credentials");
                return;
            }
            string api = JsonUtil.Str(cmd, "api_url", "");
            string v2 = JsonUtil.Str(cmd, "api_url_v2", "");
            string host = JsonUtil.Str(cmd, "noise_host", "");
            if (!ServerHosts.ApiAllowed(api) || !ServerHosts.ApiAllowed(v2) || !ServerHosts.NoiseAllowed(host))
            {
                SendStatus(output, "error_invalid_host");
                return;
            }
            if (_verifyInFlight)
            {
                SendStatus(output, "error_operation_in_progress");
                return;
            }
            if (!MarkProvisioning())
            {
                SendStatus(output, "error_pairing_confirm_required");
                return;
            }

            _provisioned = new PairingRecord
            {
                NodeId = NodeId,
                AccessToken = JsonUtil.Str(cmd, "access_token", ""),
                RefreshToken = JsonUtil.Str(cmd, "refresh_token", ""),
                Username = JsonUtil.Str(cmd, "username", ""),
                ApiUrl = api,
                ApiUrlV2 = v2.Length == 0 ? BleConstants.DefaultApiBase : v2,
                NoiseHost = host.Length == 0 ? BleConstants.DefaultNoiseHost : host,
                PreferredVmId = SanitizePreferredVm(cmd["preferred_vm_id"]),
                SdkToken = _sdkToken,
            };
            _verifyInFlight = true;
            SendStatus(output, "wifi_connecting");
            SendStatus(output, "wifi_connected");
        }

        internal static string SanitizePreferredVm(JsonNode? v)
        {
            string? s = JsonUtil.AsString(v);
            if (string.IsNullOrEmpty(s) || s.Length > 64)
            {
                return "";
            }
            foreach (char c in s)
            {
                if (c < 0x21 || c > 0x7E)
                {
                    return "";
                }
            }
            return s;
        }

        /// <summary>The accepted provision_v2 record, once. The app verifies + saves it, then FinishProvision.</summary>
        public PairingRecord? TakeProvisionedRecord()
        {
            PairingRecord? r = _provisioned;
            _provisioned = null;
            return r;
        }

        public List<byte[]> FinishProvision(bool authOk, bool savedOk)
        {
            var output = new List<byte[]>();
            _verifyInFlight = false;
            if (State != "provisioning")
            {
                return output;
            }
            SendStatus(output, !authOk ? "error_auth_failed" : !savedOk ? "error_storage" : "auth_ok");
            return output;
        }
    }
}
