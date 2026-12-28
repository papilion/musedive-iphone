using System.Collections.Concurrent;
using System.Net.Http.Headers;
using System.Net.WebSockets;
using System.Text;
using System.Text.Json.Nodes;

namespace MuseDive.Core;

/// <summary>Where the pairing record lives. Windows app: DPAPI file. Never logs the record.</summary>
public interface IPairingStore
{
    PairingRecord? Load();
    void Save(PairingRecord record);
    void Clear();
}

/// <summary>
/// Connects this PC to the user's Muse VM as a Muse Gadget over Noise XX
/// WebSocket: VM discovery, token rotation, link.register, link.invoke ->
/// link.result, /fs/upload. Port of Android protocol/MuseBridge.java (voice
/// paths omitted — this gadget is screen/input only). Secrets are never logged;
/// this class logs nothing at all, status strings carry no token material.
/// </summary>
public sealed class MuseBridge
{
    public const string UserAgent = "musedive-windows/" + Commands.Version;

    private readonly IPairingStore _store;
    private readonly IAppState _state;
    private readonly Func<string, JsonObject?, JsonObject> _handler;
    private readonly HttpClient _http = new() { Timeout = TimeSpan.FromSeconds(15) };
    private readonly SemaphoreSlim _gate = new(1, 1);

    private volatile PairingRecord? _record;
    private volatile bool _connected;
    private volatile string _status = "페어링되지 않음";
    private volatile Session? _session;
    private CancellationTokenSource? _loopCts;
    private Task? _loopTask;

    public event Action<string>? StatusChanged;

    public MuseBridge(IPairingStore store, IAppState state,
        Func<string, JsonObject?, JsonObject> handler)
    {
        _store = store;
        _state = state;
        _handler = handler;
        try { _record = store.Load(); } catch (Exception) { _record = null; }
        if (_record != null) _status = "페어링됨 (연결 대기)";
    }

    public bool IsPaired => _record != null;
    public bool IsConnected => _connected;
    public string NodeId => _record?.NodeId ?? "";
    public string Status => _status;

    private void SetStatus(string s)
    {
        _status = s;
        StatusChanged?.Invoke(s);
    }

    /// <summary>Import pairing JSON (file or paste). Returns an error string or null.</summary>
    public string? ImportPairingJson(string json)
    {
        PairingRecord record;
        try { record = PairingRecord.FromJson(json); }
        catch (Exception e) { return "페어링 JSON을 읽지 못했습니다: " + e.Message; }
        return ImportRecord(record);
    }

    public string? ImportRecord(PairingRecord record)
    {
        if (string.IsNullOrEmpty(record.NodeId) ||
            string.IsNullOrEmpty(record.AccessToken) ||
            string.IsNullOrEmpty(record.RefreshToken))
            return "페어링 정보가 완전하지 않습니다 (node_id/access_token/refresh_token 필요).";
        try { _store.Save(record); }
        catch (Exception e) { return "페어링을 저장하지 못했습니다: " + e.Message; }
        bool wasConnected = _loopCts != null;
        Disconnect();
        _record = record;
        SetStatus("페어링됨 (연결 대기)");
        if (wasConnected) Connect();
        return null;
    }

    public void Forget()
    {
        Disconnect();
        _record = null;
        try { _store.Clear(); } catch (Exception) { /* already gone */ }
        SetStatus("페어링되지 않음");
    }

    public void Connect()
    {
        if (_loopCts != null) return;
        _loopCts = new CancellationTokenSource();
        CancellationToken token = _loopCts.Token;
        _loopTask = Task.Run(() => ConnectionLoop(token), token);
    }

    public void Disconnect()
    {
        _loopCts?.Cancel();
        _loopCts = null;
        _session?.Close();
        _connected = false;
    }

    public bool UploadFile(string path, byte[] data, string filename, string mimeType) =>
        _session?.UploadFile(path, data, filename, mimeType) ?? false;

    // ------------------------------------------------------------------ loop

    private async Task ConnectionLoop(CancellationToken cancel)
    {
        double backoff = 2;
        while (!cancel.IsCancellationRequested)
        {
            PairingRecord? current = _record;
            if (current == null)
            {
                _connected = false;
                SetStatus("페어링되지 않음");
                return;
            }
            SetStatus("Muse VM을 확인하는 중…");
            (List<Vm> vms, int? http) = await FetchVms(current).ConfigureAwait(false);
            if (cancel.IsCancellationRequested) break;
            if (http == 401)
            {
                SetStatus("토큰을 갱신하는 중…");
                (string Access, string Refresh)? refreshed =
                    await RefreshToken(current).ConfigureAwait(false);
                if (refreshed != null)
                {
                    current.AccessToken = refreshed.Value.Access;
                    current.RefreshToken = refreshed.Value.Refresh;
                    _record = current;
                    try { _store.Save(current); } catch (Exception) { /* next loop retries */ }
                    continue;
                }
                _connected = false;
                SetStatus("토큰이 만료됐습니다. 다시 페어링해 주세요.");
                return;
            }
            (Vm Vm, string SessionId)? selected = VmSelector.Select(vms, current.PreferredVmId);
            if (selected == null)
            {
                _connected = false;
                SetStatus("Muse VM에 연결할 수 없습니다 (곧 다시 시도)");
                await Sleep(backoff, cancel).ConfigureAwait(false);
                backoff = Math.Min(backoff * 2, 20);
                continue;
            }
            SetStatus("Muse에 연결하는 중 (" + selected.Value.SessionId + ")…");
            var session = new Session(this, ServerHosts.NoiseHost(current.NoiseHost),
                selected.Value.SessionId, selected.Value.Vm.VmAuthToken, current.NodeId);
            _session = session;
            string outcome = await session.Run(cancel).ConfigureAwait(false);
            if (_session == session) _session = null;
            bool was = _connected;
            _connected = false;
            if (cancel.IsCancellationRequested) break;
            if (outcome == "unpaired")
            {
                Forget();
                SetStatus("Muse가 이 기기를 제거했습니다");
                return;
            }
            if (outcome == "authRejected")
            {
                backoff = 2;
                SetStatus("다시 로그인하는 중…");
            }
            else if (outcome == "forbidden")
            {
                SetStatus("Muse가 거부했습니다 (곧 다시 시도)");
                await Sleep(backoff, cancel).ConfigureAwait(false);
                backoff = Math.Min(backoff * 2, 20);
            }
            else
            {
                SetStatus("연결 끊김 (" + outcome + "), 다시 연결하는 중…");
                await Sleep(backoff, cancel).ConfigureAwait(false);
                backoff = Math.Min(backoff * 2, 20);
            }
            if (was) backoff = Math.Min(backoff, 20);
        }
    }

    private static async Task Sleep(double seconds, CancellationToken cancel)
    {
        try { await Task.Delay(TimeSpan.FromSeconds(seconds), cancel).ConfigureAwait(false); }
        catch (OperationCanceledException) { /* disconnecting */ }
    }

    // ------------------------------------------------------------------ REST

    private async Task<(int? Status, byte[] Body)> Http(
        string method, string url, Dictionary<string, string> headers, byte[]? body)
    {
        try
        {
            using var request = new HttpRequestMessage(new HttpMethod(method), url);
            foreach (KeyValuePair<string, string> h in headers)
            {
                if (h.Key == "Authorization")
                    request.Headers.TryAddWithoutValidation("Authorization", h.Value);
                else if (h.Key == "Content-Type")
                    request.Content = new ByteArrayContent(body ?? Array.Empty<byte>())
                    {
                        Headers = { ContentType = MediaTypeHeaderValue.Parse(h.Value) },
                    };
                else
                    request.Headers.TryAddWithoutValidation(h.Key, h.Value);
            }
            if (body != null && request.Content == null)
                request.Content = new ByteArrayContent(body);
            using HttpResponseMessage response =
                await _http.SendAsync(request).ConfigureAwait(false);
            byte[] bytes = await response.Content.ReadAsByteArrayAsync().ConfigureAwait(false);
            return ((int)response.StatusCode, bytes);
        }
        catch (Exception)
        {
            return (null, Array.Empty<byte>());
        }
    }

    internal async Task<(List<Vm> Vms, int? Http)> FetchVms(PairingRecord rec)
    {
        (int? status, byte[] body) = await Http("GET",
            ServerHosts.ApiRoot(rec.ApiUrlV2) + "/fetch_vms",
            new Dictionary<string, string>
            {
                ["Authorization"] = "Bearer " + rec.AccessToken,
                ["X-API-Version"] = "1.0.0",
                ["User-Agent"] = UserAgent,
            }, null).ConfigureAwait(false);
        var vms = new List<Vm>();
        if (status != 200) return (vms, status);
        try
        {
            if (JsonNode.Parse(Encoding.UTF8.GetString(body)) is JsonObject json &&
                json["vm_list"] is JsonArray list)
            {
                foreach (JsonNode? e in list)
                {
                    if (e is not JsonObject m) continue;
                    var vm = new Vm
                    {
                        VmUrl = JsonUtil.Str(m, "vm_ws_url", JsonUtil.Str(m, "vm_url", "")),
                        VmAuthToken = JsonUtil.Str(m, "vm_auth_token", ""),
                        VmId = JsonUtil.Str(m, "vm_id", ""),
                        VmName = JsonUtil.Str(m, "vm_name", ""),
                        IsDefault = m["default"] is JsonValue dv &&
                                    dv.TryGetValue(out bool d) && d,
                    };
                    if (vm.VmUrl.Length == 0 || vm.VmAuthToken.Length == 0) continue;
                    vms.Add(vm);
                }
            }
        }
        catch (Exception) { /* malformed body: no VMs, loop backs off */ }
        return (vms, status);
    }

    /// <summary>BLE provision / import check: 200 and a vm_list, with the server's reason.</summary>
    public async Task<(bool Ok, string Reason)> VerifyPairing(PairingRecord rec)
    {
        (int? status, byte[] body) = await Http("GET",
            ServerHosts.ApiRoot(rec.ApiUrlV2) + "/fetch_vms",
            new Dictionary<string, string>
            {
                ["Authorization"] = "Bearer " + rec.AccessToken,
                ["X-API-Version"] = "1.0.0",
                ["User-Agent"] = UserAgent,
            }, null).ConfigureAwait(false);
        if (status == null) return (false, "요청 자체가 실패했습니다 (네트워크/프록시 확인)");
        if (status != 200) return (false, "HTTP " + status + ServerReason(body));
        try
        {
            if (JsonNode.Parse(Encoding.UTF8.GetString(body)) is JsonObject json &&
                json["vm_list"] is JsonArray list)
                return (true, "HTTP 200, vm_list " + list.Count + "개");
            return (false, "HTTP 200이지만 vm_list 배열이 없습니다" + ServerReason(body));
        }
        catch (Exception e)
        {
            return (false, "HTTP 200이지만 JSON이 아닙니다: " + e.Message);
        }
    }

    /// <summary>Server reason code/message only, never the whole body, never a token.</summary>
    internal static string ServerReason(byte[] body)
    {
        try
        {
            if (JsonNode.Parse(Encoding.UTF8.GetString(body)) is not JsonObject json) return "";
            var parts = new List<string>();
            foreach (string key in new[] { "error", "code", "reason", "message", "detail" })
            {
                string s = JsonUtil.Str(json, key, "");
                if (s.Length > 0)
                    parts.Add(key + "=" + (s.Length > 160 ? s.Substring(0, 160) + "…" : s));
            }
            return parts.Count > 0 ? " (" + string.Join(", ", parts) + ")" : "";
        }
        catch (Exception) { return ""; }
    }

    private async Task<(string, string)?> RefreshToken(PairingRecord rec)
    {
        string raw = rec.RefreshToken.Contains(':')
            ? rec.RefreshToken.Substring(rec.RefreshToken.LastIndexOf(':') + 1)
            : rec.RefreshToken;
        var bodyObj = new JsonObject { ["device_id"] = rec.NodeId };
        if (!string.IsNullOrEmpty(rec.SdkToken)) bodyObj["sdk_token"] = rec.SdkToken;
        (int? status, byte[] body) = await Http("POST",
            ServerHosts.ApiRoot(rec.ApiUrlV2) + "/device_token/refresh",
            new Dictionary<string, string>
            {
                ["Authorization"] = "Bearer hatch_refresh:" + raw,
                ["Content-Type"] = "application/json",
                ["User-Agent"] = UserAgent,
            }, NoiseCrypto.Utf8(JsonUtil.Stringify(bodyObj))).ConfigureAwait(false);
        if (status != 200) return null;
        try
        {
            if (JsonNode.Parse(Encoding.UTF8.GetString(body)) is not JsonObject o) return null;
            if (o["payload"] is JsonObject payload) o = payload;
            string a = JsonUtil.Str(o, "access_token", "");
            string f = JsonUtil.Str(o, "refresh_token", "");
            return a.Length == 0 || f.Length == 0 ? null : (a, f);
        }
        catch (Exception) { return null; }
    }

    // ------------------------------------------------------------------ session

    private sealed class Session
    {
        private readonly MuseBridge _bridge;
        private readonly string _host, _vmId, _vmAuthToken, _nodeId;
        private readonly ClientWebSocket _ws = new();
        private readonly Noise.ControlDecoder _decoder = new();
        private readonly ConcurrentDictionary<long, Response> _responses = new();
        private readonly SemaphoreSlim _sendLock = new(1, 1);
        private Noise.Transport? _transport;
        private long _controlStreamId;
        private string _registerId = "";
        private volatile bool _closed;

        private sealed class Response
        {
            public readonly TaskCompletionSource<bool> Done =
                new(TaskCreationOptions.RunContinuationsAsynchronously);
            public int Status;
            public readonly MemoryStream Data = new();
            public bool Failed;
        }

        public Session(MuseBridge bridge, string host, string vmId, string token, string nodeId)
        {
            _bridge = bridge;
            _host = host;
            _vmId = vmId;
            _vmAuthToken = token;
            _nodeId = nodeId;
        }

        public void Close()
        {
            _closed = true;
            try { _ws.Abort(); } catch (Exception) { /* already closed */ }
            foreach (long id in _responses.Keys) Finish(id, true);
        }

        public async Task<string> Run(CancellationToken cancel)
        {
            try
            {
                try
                {
                    _ws.Options.KeepAliveInterval = TimeSpan.FromSeconds(20);
                    _ws.Options.SetRequestHeader("Authorization", "Bearer " + _vmAuthToken);
                    _ws.Options.SetRequestHeader("User-Agent", UserAgent);
                    var uri = new Uri("wss://" + _host + "/v1/noise?vm_id=" +
                                      Uri.EscapeDataString(_vmId));
                    using var connectCts = CancellationTokenSource.CreateLinkedTokenSource(cancel);
                    connectCts.CancelAfter(TimeSpan.FromSeconds(20));
                    await _ws.ConnectAsync(uri, connectCts.Token).ConfigureAwait(false);
                    var initiator = new Noise.Initiator();
                    initiator.Initialize();
                    await SendBinary(initiator.WriteMessage1(), cancel).ConfigureAwait(false);
                    byte[]? msg2 = await ReceiveBinary(cancel).ConfigureAwait(false);
                    if (msg2 == null) return "handshake: closed";
                    initiator.ReadMessage2(msg2);
                    await SendBinary(initiator.WriteMessage3(), cancel).ConfigureAwait(false);
                    _transport = initiator.Split();
                }
                catch (OperationCanceledException) { return "cancelled"; }
                catch (Exception e) { return "handshake: " + Brief(e); }

                try
                {
                    Noise.Sent opened = _transport!.StartStream(
                        "POST", "/api/gadget/control", Noise.ServiceGadget, null);
                    _controlStreamId = opened.StreamId;
                    foreach (byte[] f in opened.Frames)
                        await SendBinary(f, cancel).ConfigureAwait(false);
                    _registerId = Guid.NewGuid().ToString();
                    await SendControl(new JsonObject
                    {
                        ["type"] = "req",
                        ["id"] = _registerId,
                        ["method"] = "link.register",
                        ["params"] = new JsonObject
                        {
                            ["node_id"] = _nodeId,
                            ["display_name"] = Commands.DisplayName,
                            ["platform"] = Commands.Platform,
                            ["version"] = Commands.Version,
                            ["device_family"] = "gadget",
                            ["model_id"] = Commands.ModelId,
                            ["metadata"] = new JsonObject
                            {
                                ["model_name"] = Commands.DisplayName,
                            },
                            ["is_wakeup_supported"] = false,
                            ["commands_v2"] = Commands.Registered(),
                        },
                    }, cancel).ConfigureAwait(false);
                }
                catch (Exception e) { return "register: " + Brief(e); }

                while (!_closed && !cancel.IsCancellationRequested)
                {
                    byte[]? raw;
                    try { raw = await ReceiveBinary(cancel).ConfigureAwait(false); }
                    catch (OperationCanceledException) { return "cancelled"; }
                    catch (Exception e) { return Brief(e); }
                    if (raw == null) return "closed";
                    Noise.Frame? frame;
                    try { frame = _transport!.DecryptFrame(raw); }
                    catch (Exception e) { return "decrypt: " + Brief(e); }
                    if (frame == null) continue;
                    if (frame.StreamId != _controlStreamId)
                    {
                        Auxiliary(frame);
                        continue;
                    }
                    if (frame.Kind == "reset") return "stream reset: " + frame.Reason;
                    if (frame.Kind == "response")
                    {
                        if (frame.Status < 200 || frame.Status >= 300)
                            return frame.Status == 403 ? "forbidden"
                                : "control HTTP " + frame.Status;
                        string? o = ControlBytes(frame.Body, cancel);
                        if (o != null) return o;
                        if (frame.EndBody) return "control ended";
                    }
                    else if (frame.Kind == "bodyChunk")
                    {
                        string? o = ControlBytes(frame.Body, cancel);
                        if (o != null) return o;
                        if (frame.EndBody) return "control ended";
                    }
                }
                return "cancelled";
            }
            finally { Close(); }
        }

        private static string Brief(Exception e) =>
            string.IsNullOrEmpty(e.Message) ? e.GetType().Name : e.Message;

        private string? ControlBytes(byte[] data, CancellationToken cancel)
        {
            List<JsonObject> msgs;
            try { msgs = _decoder.Feed(data); }
            catch (Exception) { return null; }
            foreach (JsonObject msg in msgs)
            {
                if (JsonUtil.Str(msg, "id", "") == _registerId && msg["method"] == null)
                {
                    if (msg["error"] != null ||
                        (msg["ok"] is JsonValue ok && ok.TryGetValue(out bool b) && !b))
                        return "forbidden";
                    _bridge._connected = true;
                    _bridge.SetStatus("Muse에 연결됨 (지시 대기 중)");
                    continue;
                }
                string ev = JsonUtil.Str(msg, "event", "");
                if (ev is "link.unpaired" or "node.unpaired") return "unpaired";
                if (JsonUtil.Str(msg, "method", "") == "link.invoke")
                    _ = Invoke(msg, cancel);
            }
            return null;
        }

        private async Task Invoke(JsonObject msg, CancellationToken cancel)
        {
            string id = JsonUtil.Str(msg, "id", "");
            if (id.Length == 0) return;
            if (msg["command"] is not JsonValue cv || !cv.TryGetValue(out string? command) ||
                command == null)
            {
                await Quietly(new JsonObject
                {
                    ["method"] = "link.result",
                    ["id"] = id,
                    ["ok"] = false,
                    ["error"] = "command must be a string",
                }, cancel).ConfigureAwait(false);
                return;
            }
            JsonObject? parameters = msg["params"] as JsonObject;
            if (command == "device.guide")
            {
                await Quietly(new JsonObject
                {
                    ["method"] = "link.result",
                    ["id"] = id,
                    ["ok"] = true,
                    ["payload"] = new JsonObject
                    {
                        ["format"] = "markdown",
                        ["guide"] = Commands.Guide,
                    },
                }, cancel).ConfigureAwait(false);
                return;
            }
            bool gated = command != "device.health";
            bool acquired = false;
            JsonObject result;
            try
            {
                if (gated)
                {
                    double limit = Commands.QueueLimit(
                        Commands.TimeoutSeconds(command), command);
                    acquired = await _bridge._gate.WaitAsync(
                        TimeSpan.FromSeconds(limit), cancel).ConfigureAwait(false);
                    if (!acquired)
                    {
                        await Reply(id, new JsonObject
                        {
                            ["ok"] = false,
                            ["error"] = "another desktop action is still running (queue timeout)",
                        }, cancel).ConfigureAwait(false);
                        return;
                    }
                }
                result = await Task.Run(() => Dispatch(command, parameters), cancel)
                    .ConfigureAwait(false);
            }
            catch (OperationCanceledException)
            {
                return;
            }
            finally
            {
                if (acquired) _bridge._gate.Release();
            }
            await Reply(id, result, cancel).ConfigureAwait(false);
        }

        private JsonObject Dispatch(string command, JsonObject? parameters)
        {
            // The user's arm switch, checked after the queue so Stop blocks
            // commands that were already waiting. Health and guide always answer.
            if (!_bridge._state.Armed && command != "device.health")
                return new JsonObject
                {
                    ["ok"] = false,
                    ["error"] = "MuseDive is not armed on the PC. Ask the user to arm it; "
                        + "do not retry in a loop.",
                };
            try
            {
                return _bridge._handler(command, parameters)
                    ?? new JsonObject
                    {
                        ["ok"] = false,
                        ["error"] = "handler returned nothing",
                    };
            }
            catch (Exception e)
            {
                return new JsonObject
                {
                    ["ok"] = false,
                    ["error"] = "command failed: " + Brief(e),
                };
            }
        }

        private async Task Reply(string id, JsonObject result, CancellationToken cancel)
        {
            result = (JsonObject)result.DeepClone();
            result["method"] = "link.result";
            result["id"] = id;
            if (Noise.EncodeControl(result).Length > Noise.MaxControl &&
                result["payload"] is JsonObject payload)
            {
                payload.Remove("data_base64");
                payload["image_omitted"] = "exceeded_256kb_budget";
            }
            if (Noise.EncodeControl(result).Length > Noise.MaxControl)
                result = new JsonObject
                {
                    ["method"] = "link.result",
                    ["id"] = id,
                    ["ok"] = false,
                    ["error"] = "result exceeded the 256 KiB control budget",
                };
            await Quietly(result, cancel).ConfigureAwait(false);
        }

        private async Task Quietly(JsonObject o, CancellationToken cancel)
        {
            try { await SendControl(o, cancel).ConfigureAwait(false); }
            catch (Exception) { /* link is going away; loop will reconnect */ }
        }

        private async Task SendControl(JsonObject o, CancellationToken cancel)
        {
            if (_transport == null) throw new NoiseException("not connected");
            byte[] framed = Noise.EncodeControl(o);
            if (framed.Length > Noise.MaxControl)
                throw new NoiseException("payload too large " + framed.Length);
            foreach (byte[] f in _transport.BodyChunk(
                         _controlStreamId, framed, Noise.ServiceGadget, false))
                await SendBinary(f, cancel).ConfigureAwait(false);
        }

        private void Auxiliary(Noise.Frame frame)
        {
            if (!_responses.TryGetValue(frame.StreamId, out Response? r)) return;
            if (frame.Kind == "response")
            {
                r.Status = frame.Status;
                r.Data.Write(frame.Body, 0, frame.Body.Length);
                if (frame.EndBody) Finish(frame.StreamId, false);
            }
            else if (frame.Kind == "bodyChunk")
            {
                r.Data.Write(frame.Body, 0, frame.Body.Length);
                if (frame.EndBody) Finish(frame.StreamId, false);
            }
            else if (frame.Kind == "reset")
            {
                Finish(frame.StreamId, true);
            }
        }

        private void Finish(long id, bool failed)
        {
            if (_responses.TryRemove(id, out Response? r))
            {
                r.Failed = failed;
                r.Done.TrySetResult(true);
            }
        }

        public bool UploadFile(string path, byte[] data, string filename, string mimeType)
        {
            if (_transport == null) return false;
            string boundary = "musedive-" + Guid.NewGuid().ToString("N");
            using var body = new MemoryStream();
            void Write(string s)
            {
                byte[] b = NoiseCrypto.Utf8(s);
                body.Write(b, 0, b.Length);
            }
            foreach ((string name, string value) in new[]
                     { ("path", path), ("overwrite", "true"), ("create_parent", "true") })
                Write("--" + boundary + "\r\nContent-Disposition: form-data; name=\"" + name
                      + "\"\r\n\r\n" + value + "\r\n");
            Write("--" + boundary + "\r\nContent-Disposition: form-data; name=\"file\"; "
                  + "filename=\"" + filename + "\"\r\nContent-Type: " + mimeType + "\r\n\r\n");
            body.Write(data, 0, data.Length);
            Write("\r\n--" + boundary + "--\r\n");
            try
            {
                Noise.Sent sent = _transport.HttpRequest("POST", "/fs/upload",
                    body.ToArray(), Noise.ServiceDaemon,
                    new List<Noise.Header>
                    {
                        new("content-type", "multipart/form-data; boundary=" + boundary),
                    });
                var response = new Response();
                _responses[sent.StreamId] = response;
                foreach (byte[] f in sent.Frames)
                    SendBinary(f, CancellationToken.None).GetAwaiter().GetResult();
                bool done = response.Done.Task.Wait(TimeSpan.FromSeconds(8));
                if (!done) Finish(sent.StreamId, true);
                return done && !response.Failed &&
                       response.Status >= 200 && response.Status < 300;
            }
            catch (Exception) { return false; }
        }

        private async Task SendBinary(byte[] data, CancellationToken cancel)
        {
            await _sendLock.WaitAsync(cancel).ConfigureAwait(false);
            try
            {
                await _ws.SendAsync(data, WebSocketMessageType.Binary, true, cancel)
                    .ConfigureAwait(false);
            }
            finally { _sendLock.Release(); }
        }

        /// <summary>Next whole binary message; text skipped, null on close.</summary>
        private async Task<byte[]?> ReceiveBinary(CancellationToken cancel)
        {
            byte[] buffer = new byte[64 * 1024];
            while (true)
            {
                using var message = new MemoryStream();
                WebSocketReceiveResult result;
                do
                {
                    result = await _ws.ReceiveAsync(buffer, cancel).ConfigureAwait(false);
                    if (result.MessageType == WebSocketMessageType.Close) return null;
                    message.Write(buffer, 0, result.Count);
                    if (message.Length > 4 * 1024 * 1024)
                        throw new NoiseException("message too large");
                } while (!result.EndOfMessage);
                if (result.MessageType == WebSocketMessageType.Binary)
                    return message.ToArray();
                // text: skipped, as upstream receiveBinary does
            }
        }
    }
}
