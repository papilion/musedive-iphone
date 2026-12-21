using System;
using System.Collections.Generic;
using System.Globalization;
using System.Numerics;
using System.Text;
using System.Text.Json.Nodes;
using MusePair.Core;

namespace MusePair.Core.Tests
{
    /// <summary>
    /// Console test runner, no NuGet packages. Prints one line per test and
    /// exits 1 on any failure. The v5 values are the upstream
    /// link_pairing_v5 community_app_v5 vector (Muse Gadget SDK, Apache-2.0),
    /// the same ones the Android ProtocolVectorTests pin. All tokens here are
    /// test fakes.
    /// </summary>
    internal static class Program
    {
        private const string MobilePub =
            "BGsX0fLhLEJH-Lzm5WOkQPJ3A32BLeszoPShOUXYmMKWT-NC4v4af5uO5-tKfA-eFivOM1drMV7Oy7ZAaDe_UfU";
        private const string MobileNonce = "AAECAwQFBgcICQoLDA0ODw";
        private const string DeviceNonce = "EBESExQVFhcYGRobHB0eHw";
        private const string TranscriptHash = "18Rs196tzddPGuj18pZ8rWObWYpwoDUIwocjnUASj_0";
        private const string SessionId = "z0eNLGw5mczvD4a1F2ubSQ";
        private const string EcdhHex = "7cf27b188d034f7e8a52380304b51ac3c08969e277f21b35a60b48fc47669978";

        private static int Main()
        {
            var tests = new List<(string Name, Action Run)>
            {
                ("pairing v5 vector (hello, keys, finished, confirmed + sdk_token)", PairingV5Vector),
                ("numbers stay numbers in outgoing JSON", NumbersStayNumbers),
                ("string version in hello is rejected", StringVersionRejected),
                ("plaintext sensitive actions require encryption", PlaintextSensitiveRejected),
                ("plaintext ignored once pairing started, device_info still answered", PlaintextBlockedAfterHello),
                ("decrypted unknown action", UnknownAction),
                ("wifi_scan stub offers the current connection", WifiScanStub),
                ("provision_v2 flow, record, auth_ok", ProvisionFlow),
                ("provision_v2 with a disallowed host", ProvisionInvalidHost),
                ("finishProvision auth failure", FinishProvisionAuthFailed),
                ("replayed counter resets the session", ReplayedCounter),
                ("pairing record JSON keys", RecordJsonKeys),
                ("server host allow-list and ApiRoot", ServerHostRules),
                ("generated node id / device id / mac shape", GeneratedIdentity),
                ("framing round-trip across sizes and MTUs", FramingRoundTrip),
                ("framing boundaries and invalid packets", FramingBoundaries),
            };

            int failures = 0;
            foreach ((string name, Action run) in tests)
            {
                try
                {
                    run();
                    Console.WriteLine("PASS " + name);
                }
                catch (Exception e)
                {
                    failures++;
                    Console.WriteLine("FAIL " + name + ": " + e.Message);
                }
            }
            Console.WriteLine(
                (tests.Count - failures).ToString(CultureInfo.InvariantCulture)
                + "/" + tests.Count.ToString(CultureInfo.InvariantCulture) + " passed");
            return failures == 0 ? 0 : 1;
        }

        // ---- vector / protocol ----

        private static void PairingV5Vector()
        {
            PairingSession s = VectorSession();
            JsonObject ready = s.HandleHello(
                HelloObject(), new BigInteger(2), CryptoHelpers.Base64UrlDecode(DeviceNonce));
            Eq(
                "BHzyexiNA09-ilI4AwS1GsPAiWnid_IbNaYLSPxHZpl4B3dVENuO0EApPZrGn3Qw27p9reY86YIpngS3nSJ4c9E",
                JsonUtil.GetString(ready, "device_pub"),
                "device_pub");
            Eq(TranscriptHash, JsonUtil.GetString(ready, "transcript_hash"), "transcript_hash");
            Eq(SessionId, JsonUtil.GetString(ready, "session_id"), "session_id");
            Eq("pairing_ready", JsonUtil.GetString(ready, "type"), "type");
            Eq("waitClientFinished", s.State, "state after hello");

            byte[][] keys = VectorKeys();
            Eq("ee25e7f1eb3c05cc8465634e5f634deed858862b1c4c35fa434dc926f7facaeb", Hex(keys[0]), "mobile->device key");
            Eq("9abb2954b05e2f5f7112e9bfd41fd970602e27ed07453c1cff51f575de5d0b4e", Hex(keys[1]), "device->mobile key");
            Eq(SessionId, CryptoHelpers.Base64Url(keys[2]), "derived session id");

            string plain = s.Decrypt(FinishedEnvelope());
            Eq("{\"action\":\"pairing_client_finished\"}", plain, "client_finished plaintext");
            JsonObject? cmd = JsonNode.Parse(plain) as JsonObject;
            Check(cmd != null, "finished plaintext is an object");
            Check(s.HandleClientFinished(cmd!), "handleClientFinished accepts");
            Check(s.IsConfirmed, "confirmed");
            Eq("ready", s.State, "state after finished");

            JsonObject? env = s.EncryptStatus("pairing_confirmed");
            Check(env != null, "pairing_confirmed envelope");
            byte[] opened = CryptoHelpers.AesGcmDecrypt(
                keys[1],
                PairingSession.RecordNonce(1, 0),
                PairingSession.RecordAad(SessionId, 1, 0),
                CryptoHelpers.Concat(
                    CryptoHelpers.Base64UrlDecode(env!["ciphertext"]),
                    CryptoHelpers.Base64UrlDecode(env["tag"])));
            JsonObject? obj = JsonNode.Parse(Encoding.UTF8.GetString(opened)) as JsonObject;
            Check(obj != null, "confirmed plaintext is an object");
            Eq("pairing_confirmed", JsonUtil.GetString(obj!, "status"), "status");
            Eq("mgst_testtoken", JsonUtil.GetString(obj, "sdk_token"), "sdk_token in pairing_confirmed");
            Eq("0", JsonUtil.GetString(env, "counter"), "first TX counter");
        }

        private static void NumbersStayNumbers()
        {
            PairingSession s = VectorSession();
            JsonObject ready = s.HandleHello(
                HelloObject(), new BigInteger(2), CryptoHelpers.Base64UrlDecode(DeviceNonce));
            string json = JsonUtil.Stringify(ready);
            Check(json.Contains("\"version\":5"), "version is a JSON number: " + json);
            Check(json.Contains("\"pairing_auth_epoch\":0"), "epoch is a JSON number");
            Check(!json.Contains("\"version\":\"5\""), "version is not a string");

            string info = JsonUtil.Stringify(s.DeviceInfo(true));
            Check(info.Contains("\"pairing_protocol\":5"), "pairing_protocol is a JSON number: " + info);
            Check(info.Contains("\"network_ready\":true"), "network_ready is a JSON boolean");
            Check(info.Contains("\"version\":\"1.0.0\""), "firmware version stays a string");
        }

        private static void StringVersionRejected()
        {
            JsonObject hello = HelloObject();
            hello["version"] = "5";
            List<byte[]> replies = VectorSession().HandleMessage(CryptoHelpers.Utf8(JsonUtil.Stringify(hello)));
            EqInt(1, replies.Count, "one plaintext error");
            Eq("error_pairing_invalid_hello", Encoding.UTF8.GetString(replies[0]), "raw status text");
        }

        private static void PlaintextSensitiveRejected()
        {
            foreach (string action in new[] { "provision_v2", "wifi_scan", "ota", "unpair", "set_auth" })
            {
                PairingSession s = VectorSession();
                List<byte[]> replies = s.HandleMessage(
                    CryptoHelpers.Utf8("{\"action\":\"" + action + "\"}"));
                EqInt(1, replies.Count, action + " reply count");
                Eq("error_encryption_required", Encoding.UTF8.GetString(replies[0]), action);
                Eq("idle", s.State, action + " leaves the session idle");
            }
        }

        private static void PlaintextBlockedAfterHello()
        {
            // Random device scalar here: only the routing rules are under test.
            PairingSession s = VectorSession();
            List<byte[]> ready = s.HandleMessage(CryptoHelpers.Utf8(JsonUtil.Stringify(HelloObject())));
            EqInt(1, ready.Count, "pairing_ready");
            JsonObject? obj = JsonNode.Parse(Encoding.UTF8.GetString(ready[0])) as JsonObject;
            Check(obj != null, "ready is an object");
            Eq("pairing_ready", JsonUtil.GetString(obj!, "type"), "ready type");
            Eq("waitClientFinished", s.State, "state");

            EqInt(0, s.HandleMessage(CryptoHelpers.Utf8("{\"action\":\"provision_v2\"}")).Count,
                "plaintext provision ignored after hello");
            EqInt(1, s.HandleMessage(CryptoHelpers.Utf8("{\"action\":\"get_device_info\"}")).Count,
                "device_info still answered");
        }

        private static void UnknownAction()
        {
            byte[][] keys;
            PairingSession s = ConfirmedSession(out keys);
            List<byte[]> replies = s.HandleMessage(ClientMessage(
                keys[0], 1, new JsonObject { ["action"] = "bogus_action" }));
            EqInt(1, replies.Count, "one encrypted reply");
            Eq("error_unknown_action", JsonUtil.GetString(OpenServer(replies[0], keys[1]), "status"), "status");
        }

        private static void WifiScanStub()
        {
            byte[][] keys;
            PairingSession s = ConfirmedSession(out keys);
            List<byte[]> replies = s.HandleMessage(ClientMessage(
                keys[0], 1, new JsonObject { ["action"] = "wifi_scan" }));
            EqInt(1, replies.Count, "one encrypted reply");
            JsonObject result = OpenServer(replies[0], keys[1]);
            Eq("wifi_scan_result", JsonUtil.GetString(result, "type"), "type");
            JsonArray? networks = result["networks"] as JsonArray;
            Check(networks != null && networks.Count == 1, "exactly one network");
            JsonObject? network = networks![0] as JsonObject;
            Check(network != null, "network is an object");
            Eq("Use current connection", JsonUtil.GetString(network!, "ssid"), "ssid");
            double rssi;
            Check(JsonUtil.TryGetNumber(network["rssi"], out rssi) && (int)rssi == -40, "rssi is the number -40");
            Check(JsonUtil.Stringify(result).Contains("\"secure\":false"), "secure is a JSON boolean");
        }

        private static void ProvisionFlow()
        {
            byte[][] keys;
            PairingSession s = ConfirmedSession(out keys);
            List<byte[]> replies = s.HandleMessage(ClientMessage(keys[0], 1, ProvisionCommand()));
            EqInt(2, replies.Count, "wifi_connecting + wifi_connected");
            Eq("wifi_connecting", JsonUtil.GetString(OpenServer(replies[0], keys[1]), "status"), "first status");
            Eq("wifi_connected", JsonUtil.GetString(OpenServer(replies[1], keys[1]), "status"), "second status");
            Eq("provisioning", s.State, "state");
            Check(s.IsConfirmed, "still confirmed");

            PairingRecord? r = s.TakeProvisionedRecord();
            Check(r != null, "record handed over");
            Eq("homelink-000001", r!.NodeId, "node id");
            Eq("파피", r.Username, "Korean username survives JSON");
            Eq("https://api.muse.ai", r.ApiUrl, "api_url kept");
            Eq(BleConstants.DefaultApiBase, r.ApiUrlV2, "empty api_url_v2 defaults");
            Eq(BleConstants.DefaultNoiseHost, r.NoiseHost, "empty noise_host defaults");
            Eq("vm-1", r.PreferredVmId, "preferred vm");
            Eq("mgst_testtoken", r.SdkToken, "sdk token carried into the record");
            Check(s.TakeProvisionedRecord() == null, "record is handed over once only");

            List<byte[]> tail = s.FinishProvision(true, true);
            EqInt(1, tail.Count, "auth_ok reply");
            Eq("auth_ok", JsonUtil.GetString(OpenServer(tail[0], keys[1]), "status"), "auth_ok");
        }

        private static void ProvisionInvalidHost()
        {
            byte[][] keys;
            PairingSession s = ConfirmedSession(out keys);
            JsonObject cmd = ProvisionCommand();
            cmd["api_url"] = "https://evil.example";
            List<byte[]> replies = s.HandleMessage(ClientMessage(keys[0], 1, cmd));
            EqInt(1, replies.Count, "one reply");
            Eq("error_invalid_host", JsonUtil.GetString(OpenServer(replies[0], keys[1]), "status"), "status");
            Check(s.TakeProvisionedRecord() == null, "no record");
            Eq("ready", s.State, "still ready, not provisioning");
        }

        private static void FinishProvisionAuthFailed()
        {
            byte[][] keys;
            PairingSession s = ConfirmedSession(out keys);
            s.HandleMessage(ClientMessage(keys[0], 1, ProvisionCommand()));
            Check(s.TakeProvisionedRecord() != null, "record");
            List<byte[]> tail = s.FinishProvision(false, false);
            EqInt(1, tail.Count, "one reply");
            Eq("error_auth_failed", JsonUtil.GetString(OpenServer(tail[0], keys[1]), "status"),
                "auth failure wins over storage");
            EqInt(0, VectorSession().FinishProvision(true, true).Count, "idle session finishes nothing");
        }

        private static void ReplayedCounter()
        {
            byte[][] keys;
            PairingSession s = ConfirmedSession(out keys);
            byte[] scan = ClientMessage(keys[0], 1, new JsonObject { ["action"] = "wifi_scan" });
            EqInt(1, s.HandleMessage(scan).Count, "first use accepted");
            List<byte[]> replay = s.HandleMessage(scan);
            EqInt(1, replay.Count, "replay answered with a plaintext error");
            Eq("error_pairing_decrypt", Encoding.UTF8.GetString(replay[0]), "replay status");
            Eq("idle", s.State, "session reset");
        }

        // ---- record / hosts / identity ----

        private static void RecordJsonKeys()
        {
            var r = new PairingRecord
            {
                NodeId = "gadget-00aa11",
                AccessToken = "at-test",
                RefreshToken = "rt-test",
                Username = "파피 \"인용\"",
                ApiUrl = "https://api.muse.ai",
                PreferredVmId = "vm-1",
                SdkToken = "mgst_testtoken",
            };
            JsonObject? obj = JsonNode.Parse(r.ToJson()) as JsonObject;
            Check(obj != null, "record JSON is an object");
            Eq(
                "access_token,api_url,api_url_v2,node_id,noise_host,preferred_vm_id,refresh_token,sdk_token,username",
                SortedKeys(obj!),
                "keys with sdk_token");
            Eq("파피 \"인용\"", JsonUtil.GetString(obj, "username"), "escaping round-trip");

            PairingRecord back = PairingRecord.FromJson(r.ToJson());
            Eq(r.NodeId, back.NodeId, "node id round-trip");
            Eq(r.Username, back.Username, "username round-trip");
            Eq(r.SdkToken, back.SdkToken, "sdk token round-trip");

            r.SdkToken = null;
            JsonObject? without = JsonNode.Parse(r.ToJson()) as JsonObject;
            Check(without != null, "object");
            Check(!SortedKeys(without!).Contains("sdk_token"), "sdk_token omitted when absent");
            Check(!r.ToString().Contains("at-test") && !r.ToString().Contains("rt-test"),
                "ToString carries no secret");
            Eq("PairingRecord(gadget-00aa11)", r.ToString(), "ToString");
        }

        private static void ServerHostRules()
        {
            Eq("https://api.muse.ai", ServerHosts.ApiRoot(null), "null defaults");
            Eq("https://api.muse.ai", ServerHosts.ApiRoot(""), "empty defaults");
            Eq("https://api.muse.ai", ServerHosts.ApiRoot("https://api.muse.ai"), "allowed kept");
            Eq("https://hatch-api.meta.ai", ServerHosts.ApiRoot("https://hatch-api.meta.ai"), "second allowed kept");
            Eq("https://api.muse.ai", ServerHosts.ApiRoot("https://evil.example"), "disallowed falls back");
            Eq("https://api.muse.ai", ServerHosts.ApiRoot("https://api.muse.ai/"), "trailing slash not allow-listed");
        }

        private static void GeneratedIdentity()
        {
            var s = new PairingSession("mgst_testtoken");
            Check(s.NodeId.StartsWith("gadget-", StringComparison.Ordinal) && s.NodeId.Length == 13,
                "node id shape: " + s.NodeId);
            Check(s.Mac.StartsWith("02:ad:70:", StringComparison.Ordinal) && s.Mac.Length == 17,
                "mac shape: " + s.Mac);
            Eq("hatch-link:" + s.Mac, s.DeviceId, "device id is hatch-link:<mac>");
            Eq(PairingSession.PolicyApp, s.PairingPolicy, "default policy");
            Eq("idle", s.State, "starts idle");
            Check(!s.IsConfirmed, "not confirmed");
        }

        // ---- framing ----

        private static void FramingRoundTrip()
        {
            int[] sizes = { 0, 1, 17, 18, 20, 157, 158, 314, 1000, 8192 };
            int[] mtus = { 0, 3, 23, 185, 247, 512 };
            foreach (int mtu in mtus)
            {
                foreach (int size in sizes)
                {
                    // 255 chunks is the ceiling: a 23-byte MTU cannot carry 8192 bytes.
                    int usable = Math.Max(1, Math.Min(mtu > 3 ? mtu - 3 : 20, BleFraming.MaxPacket) - BleFraming.Header);
                    if (size > usable * BleFraming.MaxChunks)
                    {
                        continue;
                    }
                    byte[] data = Pattern(size);
                    List<byte[]> chunks = BleFraming.EncodeChunks(data, mtu);
                    foreach (byte[] chunk in chunks)
                    {
                        Check(chunk.Length <= BleFraming.MaxPacket, "packet within MaxPacket");
                        Check(chunk[0] == (byte)BleFraming.ChunkMagic, "magic");
                    }
                    var assembler = new BleFraming.Assembler();
                    byte[]? message = null;
                    for (int i = 0; i < chunks.Count; i++)
                    {
                        message = assembler.Feed(chunks[i]);
                        if (i < chunks.Count - 1)
                        {
                            Check(message == null, "null while assembling");
                        }
                    }
                    Check(message != null, "complete message, size " + size + " mtu " + mtu);
                    Check(BytesEqual(data, message!), "round-trip, size " + size + " mtu " + mtu);
                }
            }
        }

        private static void FramingBoundaries()
        {
            var a = new BleFraming.Assembler();

            byte[] unframed = CryptoHelpers.Utf8("{\"action\":\"get_device_info\"}");
            Check(BytesEqual(unframed, a.Feed(unframed)!), "unframed packet passes through");
            byte[] shortPacket = { 0xFE, 0 };
            Check(BytesEqual(shortPacket, a.Feed(shortPacket)!), "packet shorter than the header passes through");
            Check(a.Feed(new byte[] { 0xFE, 0, 0, 1 }) == null, "total 0 rejected");
            Check(a.Feed(new byte[] { 0xFE, 1, 2, 1 }) == null, "first packet not index 0 rejected");
            Check(a.Feed(new byte[] { 0xFE, 2, 2, 1 }) == null, "index past total rejected");

            // Out of order mid-message resets, and the next whole message still lands.
            List<byte[]> chunks = BleFraming.EncodeChunks(Pattern(400), 247);
            Check(chunks.Count == 3, "three chunks");
            Check(a.Feed(chunks[0]) == null, "chunk 0 held");
            Check(a.Feed(chunks[2]) == null, "skipped chunk resets");
            byte[]? message = null;
            foreach (byte[] chunk in chunks)
            {
                message = a.Feed(chunk);
            }
            Check(message != null && BytesEqual(Pattern(400), message), "message after reset");

            // A new index 0 abandons a partial message.
            List<byte[]> other = BleFraming.EncodeChunks(Pattern(50), 247);
            Check(a.Feed(chunks[0]) == null, "partial held");
            Check(BytesEqual(Pattern(50), a.Feed(other[0])!), "new message wins");

            // Over the assembler's byte cap.
            var small = new BleFraming.Assembler(10);
            Check(small.Feed(BleFraming.EncodeChunks(Pattern(11), 247)[0]) == null, "over cap rejected");
            Check(BytesEqual(Pattern(10), small.Feed(BleFraming.EncodeChunks(Pattern(10), 247)[0])!),
                "exactly at cap accepted");

            // Encode ceiling: 255 chunks of 17 usable bytes at MTU 23.
            EqInt(255, BleFraming.EncodeChunks(Pattern(17 * 255), 23).Count, "255 chunks allowed");
            Throws(() => BleFraming.EncodeChunks(Pattern(17 * 255 + 1), 23), "256 chunks refused");
            EqInt(1, BleFraming.EncodeChunks(new byte[0], 23).Count, "empty message is one header");
        }

        // ---- helpers ----

        private static PairingSession VectorSession()
        {
            return new PairingSession(
                "homelink-000001", "hatch-link:02:00:00:00:00:01", "02:00:00:00:00:01",
                "1.0.0", "mgst_testtoken", PairingSession.PolicyApp);
        }

        private static JsonObject HelloObject()
        {
            return new JsonObject
            {
                ["action"] = "pairing_client_hello",
                ["version"] = 5,
                ["pairing_auth"] = "none",
                ["pairing_policy"] = "confirm_app",
                ["mobile_pub"] = MobilePub,
                ["mobile_nonce"] = MobileNonce,
            };
        }

        private static JsonObject FinishedEnvelope()
        {
            return new JsonObject
            {
                ["type"] = "pairing_encrypted",
                ["session_id"] = SessionId,
                ["counter"] = "0",
                ["ciphertext"] = "uwNX3KEkix5T6nWce3s2SKPPh-5E31x-UIHFSK6MpMUg562B",
                ["tag"] = "zT4kU6XK-rM7rvt3VEITLg",
            };
        }

        private static byte[][] VectorKeys()
        {
            return PairingSession.DeriveSessionKeys(
                Convert.FromHexString(EcdhHex),
                CryptoHelpers.Base64UrlDecode(MobileNonce),
                CryptoHelpers.Base64UrlDecode(DeviceNonce),
                CryptoHelpers.Base64UrlDecode(TranscriptHash));
        }

        /// <summary>Vector session taken through hello + client_finished; next RX counter is 1.</summary>
        private static PairingSession ConfirmedSession(out byte[][] keys)
        {
            keys = VectorKeys();
            PairingSession s = VectorSession();
            s.HandleHello(HelloObject(), new BigInteger(2), CryptoHelpers.Base64UrlDecode(DeviceNonce));
            List<byte[]> replies = s.HandleMessage(CryptoHelpers.Utf8(JsonUtil.Stringify(FinishedEnvelope())));
            EqInt(1, replies.Count, "pairing_confirmed reply");
            Eq("pairing_confirmed", JsonUtil.GetString(OpenServer(replies[0], keys[1]), "status"), "confirmed");
            return s;
        }

        private static JsonObject ProvisionCommand()
        {
            return new JsonObject
            {
                ["action"] = "provision_v2",
                ["ssid"] = "Use current connection",
                ["password"] = "",
                ["access_token"] = "at-test",
                ["refresh_token"] = "rt-test",
                ["token_type"] = "device",
                ["username"] = "파피",
                ["api_url"] = "https://api.muse.ai",
                ["api_url_v2"] = "",
                ["noise_host"] = "",
                ["preferred_vm_id"] = "vm-1",
            };
        }

        /// <summary>The mobile side: seal a command the way the Muse app does.</summary>
        private static byte[] ClientMessage(byte[] mobileToDevice, long counter, JsonObject command)
        {
            byte[] sealedBytes = CryptoHelpers.AesGcmEncrypt(
                mobileToDevice,
                PairingSession.RecordNonce(0, counter),
                PairingSession.RecordAad(SessionId, 0, counter),
                CryptoHelpers.Utf8(JsonUtil.Stringify(command)));
            var ct = new byte[sealedBytes.Length - 16];
            var tag = new byte[16];
            Array.Copy(sealedBytes, 0, ct, 0, ct.Length);
            Array.Copy(sealedBytes, ct.Length, tag, 0, 16);
            var env = new JsonObject
            {
                ["type"] = "pairing_encrypted",
                ["session_id"] = SessionId,
                ["counter"] = counter.ToString(CultureInfo.InvariantCulture),
                ["ciphertext"] = CryptoHelpers.Base64Url(ct),
                ["tag"] = CryptoHelpers.Base64Url(tag),
            };
            return CryptoHelpers.Utf8(JsonUtil.Stringify(env));
        }

        /// <summary>The mobile side again: open one device envelope, counter taken from the envelope.</summary>
        private static JsonObject OpenServer(byte[] message, byte[] deviceToMobile)
        {
            JsonObject? env = JsonNode.Parse(Encoding.UTF8.GetString(message)) as JsonObject;
            Check(env != null, "envelope is an object");
            Eq("pairing_encrypted", JsonUtil.GetString(env!, "type"), "envelope type");
            Eq(SessionId, JsonUtil.GetString(env, "session_id"), "envelope session");
            long counter = long.Parse(JsonUtil.GetString(env, "counter")!, CultureInfo.InvariantCulture);
            byte[] plain = CryptoHelpers.AesGcmDecrypt(
                deviceToMobile,
                PairingSession.RecordNonce(1, counter),
                PairingSession.RecordAad(SessionId, 1, counter),
                CryptoHelpers.Concat(
                    CryptoHelpers.Base64UrlDecode(env["ciphertext"]),
                    CryptoHelpers.Base64UrlDecode(env["tag"])));
            JsonObject? obj = JsonNode.Parse(Encoding.UTF8.GetString(plain)) as JsonObject;
            Check(obj != null, "plaintext is an object");
            return obj!;
        }

        private static byte[] Pattern(int size)
        {
            var data = new byte[size];
            for (int i = 0; i < size; i++)
            {
                data[i] = (byte)(i * 31 + 7);
            }
            return data;
        }

        private static string SortedKeys(JsonObject obj)
        {
            var keys = new List<string>();
            foreach (KeyValuePair<string, JsonNode?> pair in obj)
            {
                keys.Add(pair.Key);
            }
            keys.Sort(StringComparer.Ordinal);
            return string.Join(",", keys);
        }

        private static string Hex(byte[] bytes)
        {
            return Convert.ToHexString(bytes).ToLowerInvariant();
        }

        private static bool BytesEqual(byte[] a, byte[] b)
        {
            if (a.Length != b.Length)
            {
                return false;
            }
            for (int i = 0; i < a.Length; i++)
            {
                if (a[i] != b[i])
                {
                    return false;
                }
            }
            return true;
        }

        private static void Check(bool condition, string what)
        {
            if (!condition)
            {
                throw new Exception(what);
            }
        }

        private static void Eq(string? expected, string? actual, string what)
        {
            if (!string.Equals(expected, actual, StringComparison.Ordinal))
            {
                throw new Exception(what + ": expected <" + (expected ?? "null") + "> got <" + (actual ?? "null") + ">");
            }
        }

        private static void EqInt(int expected, int actual, string what)
        {
            if (expected != actual)
            {
                throw new Exception(
                    what + ": expected " + expected.ToString(CultureInfo.InvariantCulture)
                    + " got " + actual.ToString(CultureInfo.InvariantCulture));
            }
        }

        private static void Throws(Action run, string what)
        {
            try
            {
                run();
            }
            catch (Exception)
            {
                return;
            }
            throw new Exception(what + ": no exception");
        }
    }
}
