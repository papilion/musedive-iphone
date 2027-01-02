package io.github.papilion.musedive.protocol;

import android.content.Context;
import io.github.papilion.musedive.core.AppState;
import io.github.papilion.musedive.core.Bytes;
import io.github.papilion.musedive.core.CommandHandler;
import io.github.papilion.musedive.core.Json;
import io.github.papilion.musedive.core.StatusListener;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Deque;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

// Flow/constants match upstream MuseBridge.swift + MuseBridge+Voice.swift (Muse Gadget SDK,
// Apache-2.0). New code. Secrets are never logged; this class logs nothing at all.

/** Connects this phone to the user's Muse VM as a Muse Gadget over Noise XX WebSocket:
 *  VM discovery, token rotation, link.register, link.invoke -> link.result, /fs/upload,
 *  and voice-note turns. Status callbacks come from a background thread. */
public final class MuseBridge {
    public static final String VERSION = "0.2.0", USER_AGENT = "musedive-android/" + VERSION;
    public interface VoiceCallbacks { void onHeard(String text); void onReply(String text); }

    private final SecureStore store;
    private final StatusListener listener;
    private volatile CommandHandler handler;
    private volatile PairingRecord record;
    private volatile boolean connected, wantConnected;
    private volatile String status = "페어링되지 않음";
    private volatile Session session;
    private Thread loopThread;
    private final Gate gate = new Gate();

    public MuseBridge(Context ctx, StatusListener listener) {
        this.store = new SecureStore(ctx.getApplicationContext());
        this.listener = listener;
        String saved = store.load();
        if (saved != null) {
            try { record = PairingRecord.fromJson(saved); status = "페어링됨 (연결 안 됨)"; }
            catch (Exception ignored) { record = null; }
        }
    }
    public void setCommandHandler(CommandHandler h) { handler = h; }
    public boolean isPaired() { return record != null; }
    public boolean isConnected() { return connected; }

    /** Waits up to {@code ms} for the live session; true once connected. */
    public boolean awaitConnected(long ms) {
        long until = System.currentTimeMillis() + ms;
        while (!connected && session == null && System.currentTimeMillis() < until) {
            try { Thread.sleep(20); } catch (InterruptedException e) {
                Thread.currentThread().interrupt(); return false;
            }
        }
        return connected && session != null;
    }
    public String nodeId() { PairingRecord r = record; return r == null ? "" : r.node_id; }
    public String status() { return status; }
    private void setStatus(String s) {
        status = s;
        if (listener != null) { try { listener.onStatus(s, connected); } catch (Exception ignored) { } }
    }

    public String importPairingJson(String json) {
        try { return importRecord(PairingRecord.fromJson(json == null ? "" : json.trim())); }
        catch (Exception e) { return "페어링 JSON 형식이 맞지 않습니다"; }
    }
    public String importRecord(PairingRecord r) {
        if (r == null || r.node_id.isEmpty() || r.access_token.isEmpty() || r.refresh_token.isEmpty())
            return "페어링 JSON 형식이 맞지 않습니다";
        if (!store.save(r.toJson())) return "보안 저장소에 저장하지 못했습니다";
        record = r; setStatus("페어링됨 (연결 안 됨)");
        return null;
    }
    public void forget() {
        disconnect(); store.clear(); record = null; setStatus("페어링되지 않음");
    }

    public synchronized void connect() {
        if (record == null || (loopThread != null && loopThread.isAlive())) return;
        wantConnected = true;
        loopThread = new Thread(this::connectionLoop, "musedive-bridge");
        loopThread.setDaemon(true); loopThread.start();
    }
    public synchronized void disconnect() {
        wantConnected = false;
        Session s = session; session = null;
        if (s != null) s.close();
        connected = false; gate.expireAll();
        if (record != null) setStatus("페어링됨 (연결 안 됨)");
    }

    /** Blocking; call off the UI thread. */
    public boolean uploadFile(String path, byte[] data, String filename, String mimeType) {
        Session s = session;
        return s != null && s.uploadFile(path, data, filename, mimeType);
    }
    /** Blocking; call off the UI thread. Callbacks may arrive on the network thread.
     *  @return null if a reply arrived, "no_reply", or a Korean error. */
    public String voiceTurn(short[] pcm16k, VoiceCallbacks cb) {
        Session s = session;
        if (s == null || !connected) return "Muse에 연결되어 있지 않습니다";
        byte[] body = VoiceProtocol.noteBody(nodeId(), pcm16k, VoiceProtocol.SIDE_CHAT_SESSION_ID);
        // The connection may have dropped and reconnected while the user
        // was speaking: the session object changed but Muse is connected
        // again, and the main screen rightly says so. Send on the live
        // session instead of reporting "not connected" from the stale one.
        if (!connected) return "Muse에 연결되어 있지 않습니다";
        if (session != s) {
            s = session;
            if (s == null) return "Muse에 연결되어 있지 않습니다";
        }
        return s.voiceTurn(body, VoiceProtocol.SIDE_CHAT_SESSION_ID, cb);
    }

    // ---- voice-only connection for a realtime call (RealtimeProtocol) ----

    /** Why a voice connection could not be opened. {@code code} is one of
     *  not_paired, needs_wait (device token expired; the normal connection
     *  refreshes it), vm, noise; {@code status} is the HTTP status when one
     *  was seen, else 0. Never carries a token or a server message. */
    public static final class VoiceOpenException extends Exception {
        public final String code;
        public final int status;
        VoiceOpenException(String code, int status) { super(code); this.code = code; this.status = status; }
    }

    /** One dedicated Noise connection for one realtime voice call, following
     *  the SDK's voice-only transport (linux/README.md "Realtime voice") and
     *  the upstream admission probe: the upgrade query carries
     *  {@code app_id=hatch-web}, and the connection never opens the control
     *  stream or sends {@code link.register}, so it cannot replace the normal
     *  gadget connection for the same device identity. The identity is used
     *  only for call attribution. Credentials stay inside this class; callers
     *  get streams and frames, never tokens. All sends hold one lock, so
     *  Noise nonce order is wire order even with a microphone thread and a
     *  hang-up racing. */
    public static final class VoiceConnection {
        private final WebSocketClient ws;
        private final Noise.Transport transport;
        private final String deviceId;
        private final Object sendLock = new Object();

        private VoiceConnection(WebSocketClient ws, Noise.Transport t, String deviceId) {
            this.ws = ws; this.transport = t; this.deviceId = deviceId;
        }
        public String deviceId() { return deviceId; }

        private List<Noise.Header> requestHeaders(String content, String accept) {
            return Arrays.asList(
                    new Noise.Header("x-request-id",
                            "musedive-" + UUID.randomUUID().toString().toLowerCase()),
                    new Noise.Header("x-app-id", RealtimeProtocol.APP_ID),
                    new Noise.Header("content-type", content),
                    new Noise.Header("accept", accept));
        }
        /** Open the call's NDJSON stream (request body stays open). */
        public long startNdjsonStream(String path) throws Exception {
            synchronized (sendLock) {
                Noise.Sent sent = transport.startStream("POST", path, Noise.SERVICE_DAEMON,
                        requestHeaders("application/x-ndjson; charset=utf-8", "application/x-ndjson"));
                for (byte[] f : sent.frames) ws.sendBinary(f);
                return sent.streamId;
            }
        }
        public void sendStreamBody(long streamId, byte[] data, boolean endBody) throws Exception {
            synchronized (sendLock) {
                for (byte[] f : transport.bodyChunk(streamId, data, Noise.SERVICE_DAEMON, endBody))
                    ws.sendBinary(f);
            }
        }
        /** One complete JSON request on its own stream; returns the stream id. */
        public long postJson(String path, byte[] body) throws Exception {
            synchronized (sendLock) {
                Noise.Sent sent = transport.httpRequest("POST", path, body, Noise.SERVICE_DAEMON,
                        requestHeaders("application/json", "application/json"));
                for (byte[] f : sent.frames) ws.sendBinary(f);
                return sent.streamId;
            }
        }
        public void resetStream(long streamId) {
            try {
                synchronized (sendLock) {
                    for (byte[] f : transport.reset(streamId, Noise.SERVICE_DAEMON,
                            Noise.RESET_CANCELLED, "call over")) ws.sendBinary(f);
                }
            } catch (Exception ignored) { }
        }
        /** Blocking. Null for a frame with nothing to deliver yet (keep reading). */
        public Noise.Frame receive() throws Exception {
            return transport.decryptFrame(ws.receiveBinary());
        }
        public void ping() { ws.ping(); }
        public void close() { ws.close(); }
    }

    /** Blocking; call off the UI thread. Does a fresh VM lookup with the
     *  stored pairing (the live control session is untouched) and completes
     *  the Noise handshake. An expired device token is reported as needs_wait
     *  rather than refreshed here: the normal connection owns rotation, as in
     *  the SDK ("let the normal service refresh it first"). */
    public VoiceConnection openVoiceConnection() throws VoiceOpenException {
        PairingRecord current = record;
        if (current == null) throw new VoiceOpenException("not_paired", 0);
        Object[] fetched = fetchVms(current);
        @SuppressWarnings("unchecked") List<PairingRecord.Vm> vms = (List<PairingRecord.Vm>) fetched[0];
        Integer http = (Integer) fetched[1];
        if (http != null && http == 401) throw new VoiceOpenException("needs_wait", 401);
        Object[] selected = PairingRecord.VmSelector.select(vms, current.preferred_vm_id);
        if (selected == null) throw new VoiceOpenException("vm", http == null ? 0 : http);
        PairingRecord.Vm vm = (PairingRecord.Vm) selected[0];
        String sessionId = (String) selected[1];
        WebSocketClient ws = new WebSocketClient();
        try {
            ws.connect(PairingRecord.ServerHosts.noiseHost(current.noise_host),
                    "/v1/noise?vm_id=" + WebSocketClient.queryValue(sessionId)
                            + "&app_id=" + RealtimeProtocol.APP_ID,
                    headers("Authorization", "Bearer " + vm.vmAuthToken, "User-Agent", USER_AGENT));
            Noise.Initiator ini = new Noise.Initiator();
            ini.initialize();
            ws.sendBinary(ini.writeMessage1());
            ini.readMessage2(ws.receiveBinary());
            ws.sendBinary(ini.writeMessage3());
            PairingRecord now = record;
            if (now == null || !now.node_id.equals(current.node_id)) {
                ws.close();
                throw new VoiceOpenException("not_paired", 0);
            }
            return new VoiceConnection(ws, ini.split(), current.node_id);
        } catch (VoiceOpenException e) {
            throw e;
        } catch (WebSocketClient.HttpStatus e) {
            ws.close();
            throw new VoiceOpenException("noise", e.status);
        } catch (Exception e) {
            ws.close();
            throw new VoiceOpenException("noise", 0);
        }
    }

    private void connectionLoop() {
        double backoff = 2;
        while (wantConnected) {
            PairingRecord current = record;
            if (current == null) { connected = false; setStatus("페어링되지 않음"); return; }
            setStatus("Muse VM을 확인하는 중…");
            Object[] fetched = fetchVms(current);
            @SuppressWarnings("unchecked") List<PairingRecord.Vm> vms = (List<PairingRecord.Vm>) fetched[0];
            Integer http = (Integer) fetched[1];
            if (!wantConnected) break;
            if (http != null && http == 401) {
                setStatus("토큰을 갱신하는 중…");
                Object[] refreshed = refreshToken(current);
                String[] tokens = (String[]) refreshed[0];
                if (tokens != null) {
                    current.access_token = tokens[0]; current.refresh_token = tokens[1];
                    record = current; store.save(current.toJson());
                    continue;
                }
                // Keep the failure reason visible: a revoked/rotated refresh
                // token (4xx) needs re-pairing, while a network error or 5xx
                // is transient and worth retrying instead of giving up.
                String detail = (String) refreshed[1];
                Integer refreshHttp = (Integer) refreshed[2];
                connected = false;
                if (refreshHttp == null || refreshHttp >= 500) {
                    setStatus("토큰 갱신 실패 (" + detail + "), 다시 시도하는 중…");
                    sleep(backoff); backoff = Math.min(backoff * 2, 20); continue;
                }
                setStatus("토큰이 만료됐습니다 (갱신 실패: " + detail + "). 다시 페어링해 주세요.");
                return;
            }
            Object[] selected = PairingRecord.VmSelector.select(vms, current.preferred_vm_id);
            if (selected == null) {
                connected = false; setStatus("Muse VM에 연결할 수 없습니다 (곧 다시 시도)");
                sleep(backoff); backoff = Math.min(backoff * 2, 20); continue;
            }
            PairingRecord.Vm vm = (PairingRecord.Vm) selected[0];
            String sessionId = (String) selected[1];
            setStatus("Muse에 연결하는 중 (" + sessionId + ")…");
            Session s = new Session(PairingRecord.ServerHosts.noiseHost(current.noise_host),
                    sessionId, vm.vmAuthToken, current.node_id);
            session = s;
            String outcome;
            try {
                outcome = s.run();
            } catch (Throwable e) {
                // A dead loop thread never reconnects and connect() will
                // not restart it while wantConnected stands; isolate and
                // fall through to the normal backoff/reconnect below.
                outcome = "session error (" + e.getClass().getSimpleName() + ")";
            }
            if (session == s) session = null;
            boolean was = connected; connected = false; gate.expireAll();
            if (!wantConnected) break;
            if (outcome.equals("unpaired")) { forget(); setStatus("Muse가 이 기기를 제거했습니다"); return; }
            if (outcome.equals("authRejected")) { backoff = 2; setStatus("다시 로그인하는 중…"); }
            else if (outcome.equals("forbidden")) {
                setStatus("Muse가 거부했습니다 (곧 다시 시도)"); sleep(backoff); backoff = Math.min(backoff * 2, 20);
            } else {
                setStatus("연결 끊김 (" + outcome + "), 다시 연결하는 중…");
                sleep(backoff); backoff = Math.min(backoff * 2, 20);
            }
            if (was) backoff = Math.min(backoff, 20);
        }
    }
    private void sleep(double seconds) {
        long end = System.currentTimeMillis() + (long) (seconds * 1000);
        while (wantConnected && System.currentTimeMillis() < end)
            try { Thread.sleep(100); } catch (InterruptedException e) { return; }
    }

    // ---- REST ----
    private static Object[] http(String method, String url, Map<String, String> headers, byte[] body) {
        try {
            HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
            c.setRequestMethod(method); c.setConnectTimeout(15000); c.setReadTimeout(15000);
            c.setUseCaches(false); c.setInstanceFollowRedirects(false);
            for (Map.Entry<String, String> h : headers.entrySet()) c.setRequestProperty(h.getKey(), h.getValue());
            if (body != null) { c.setDoOutput(true);
                try (OutputStream o = c.getOutputStream()) { o.write(body); } }
            int code = c.getResponseCode();
            InputStream in = code >= 400 ? c.getErrorStream() : c.getInputStream();
            ByteArrayOutputStream b = new ByteArrayOutputStream();
            if (in != null) { byte[] buf = new byte[8192]; int n;
                while ((n = in.read(buf)) > 0) b.write(buf, 0, n); in.close(); }
            c.disconnect();
            return new Object[]{code, b.toByteArray()};
        } catch (Exception e) { return new Object[]{null, new byte[0]}; }
    }
    private static Map<String, String> headers(String... kv) {
        Map<String, String> m = new LinkedHashMap<>();
        for (int i = 0; i + 1 < kv.length; i += 2) m.put(kv[i], kv[i + 1]);
        return m;
    }
    static Object[] fetchVms(PairingRecord rec) {
        Object[] r = http("GET", PairingRecord.ServerHosts.apiRoot(rec.api_url_v2) + "/fetch_vms",
                headers("Authorization", "Bearer " + rec.access_token, "X-API-Version", "1.0.0",
                        "User-Agent", USER_AGENT), null);
        List<PairingRecord.Vm> vms = new ArrayList<>();
        if (r[0] == null || (Integer) r[0] != 200) return new Object[]{vms, r[0]};
        try {
            Map<String, Object> json = Json.asObj(Json.parse(new String((byte[]) r[1], StandardCharsets.UTF_8)));
            for (Object e : Json.asList(json.get("vm_list"))) {
                Map<String, Object> m = Json.asObj(e);
                PairingRecord.Vm vm = new PairingRecord.Vm();
                vm.vmUrl = Json.str(m, "vm_ws_url", Json.str(m, "vm_url", ""));
                vm.vmAuthToken = Json.str(m, "vm_auth_token", "");
                if (vm.vmUrl.isEmpty() || vm.vmAuthToken.isEmpty()) continue;
                vm.vmId = Json.str(m, "vm_id", ""); vm.vmName = Json.str(m, "vm_name", "");
                vm.isDefault = Json.bool(m, "default", false);
                vms.add(vm);
            }
        } catch (Exception ignored) { }
        return new Object[]{vms, r[0]};
    }
    /** BLE provision check (upstream peripheral): 200 and a vm_list. Blocking. */
    public static boolean verifyPairing(PairingRecord rec) {
        Object[] r = http("GET", PairingRecord.ServerHosts.apiRoot(rec.api_url_v2) + "/fetch_vms",
                headers("Authorization", "Bearer " + rec.access_token, "X-API-Version", "1.0.0",
                        "User-Agent", USER_AGENT), null);
        if (r[0] == null || (Integer) r[0] != 200) return false;
        try { return Json.asObj(Json.parse(new String((byte[]) r[1], StandardCharsets.UTF_8)))
                .get("vm_list") instanceof List; }
        catch (Exception e) { return false; }
    }
    /** @return {String[]{access, refresh} or null, failure detail, HTTP status or null}.
     *  The detail never carries a token or a free-form server message. */
    private Object[] refreshToken(PairingRecord rec) {
        String raw = rec.refresh_token.contains(":")
                ? rec.refresh_token.substring(rec.refresh_token.lastIndexOf(':') + 1) : rec.refresh_token;
        Map<String, Object> body = Json.obj("device_id", rec.node_id);
        if (rec.sdk_token != null && !rec.sdk_token.isEmpty()) body.put("sdk_token", rec.sdk_token);
        Object[] r = http("POST", PairingRecord.ServerHosts.apiRoot(rec.api_url_v2) + "/device_token/refresh",
                headers("Authorization", "Bearer hatch_refresh:" + raw,
                        "Content-Type", "application/json", "User-Agent", USER_AGENT),
                Crypto.utf8(Json.stringify(body)));
        Integer code = (Integer) r[0];
        if (code == null || code != 200)
            return new Object[]{null, refreshFailureDetail(code, (byte[]) r[1]), code};
        try {
            Map<String, Object> o = Json.asObj(Json.parse(new String((byte[]) r[1], StandardCharsets.UTF_8)));
            if (o.get("payload") instanceof Map) o = Json.asObj(o.get("payload"));
            String a = Json.str(o, "access_token", ""), f = Json.str(o, "refresh_token", "");
            if (a.isEmpty() || f.isEmpty())
                return new Object[]{null, "HTTP 200, 응답에 토큰 없음", code};
            return new Object[]{new String[]{a, f}, null, code};
        } catch (Exception e) {
            return new Object[]{null, "HTTP 200, 응답 형식 오류", code};
        }
    }
    /** "네트워크 오류", or "HTTP 401" plus a short machine-readable error
     *  code when the body carries one. Free-form messages are dropped so a
     *  server echo can never leak a credential into the status line. */
    static String refreshFailureDetail(Integer code, byte[] body) {
        if (code == null) return "네트워크 오류";
        String detail = "HTTP " + code;
        try {
            Map<String, Object> o = Json.asObj(Json.parse(new String(body, StandardCharsets.UTF_8)));
            for (String key : new String[]{"error_code", "code", "error"}) {
                Object v = o.get(key);
                if (v instanceof Map) v = Json.asObj(v).get("code");
                if (v instanceof String && ((String) v).matches("[A-Za-z0-9_.\\-]{1,64}"))
                    return detail + ", " + v;
            }
        } catch (Exception ignored) { }
        return detail;
    }

    /** FIFO command gate (upstream CommandGate): tickets in arrival order, queue deadline,
     *  expireAll when Muse goes away. device.health/device.guide never take a ticket. */
    static final class Gate {
        static final class Ticket { final long deadline; boolean expired;
            Ticket(double limitSeconds) { deadline = System.currentTimeMillis() + (long) (limitSeconds * 1000); } }
        private final Deque<Ticket> pending = new ArrayDeque<>();
        private boolean occupied;
        synchronized Ticket reserve(double limitSeconds) { Ticket t = new Ticket(limitSeconds); pending.add(t); return t; }
        synchronized boolean enter(Ticket t) {
            while (!t.expired && (occupied || pending.peek() != t)) {
                long left = t.deadline - System.currentTimeMillis();
                if (left <= 0) break;
                try { wait(left); } catch (InterruptedException e) { break; }
            }
            if (occupied || pending.peek() != t || System.currentTimeMillis() >= t.deadline || t.expired) {
                pending.remove(t); notifyAll(); return false;
            }
            pending.poll(); occupied = true; return true;
        }
        synchronized void expireAll() { for (Ticket t : pending) t.expired = true; pending.clear(); notifyAll(); }
        synchronized void leave() { occupied = false; notifyAll(); }
    }

    // ---- one Noise WebSocket session ----
    private final class Session {
        private final String host, vmId, vmAuthToken, nodeId;
        private final WebSocketClient ws = new WebSocketClient();
        private volatile Noise.Transport transport;
        private volatile long controlStreamId;
        private String registerId = "";
        private final Noise.ControlDecoder decoder = new Noise.ControlDecoder();
        private volatile boolean closed;
        private final Map<Long, Response> responses = new ConcurrentHashMap<>();
        private final Map<Long, Consumer<Noise.Frame>> streamHandlers = new ConcurrentHashMap<>();

        private final class Response {
            final CountDownLatch done = new CountDownLatch(1);
            volatile int status; final ByteArrayOutputStream data = new ByteArrayOutputStream();
            volatile boolean failed;
        }
        Session(String host, String vmId, String token, String nodeId) {
            this.host = host; this.vmId = vmId; this.vmAuthToken = token; this.nodeId = nodeId;
        }
        void close() {
            closed = true; ws.close();
            for (Long id : new ArrayList<>(responses.keySet())) finish(id, true);
            streamHandlers.clear();
        }

        String run() {
            try {
                try {
                    ws.connect(host, "/v1/noise?vm_id=" + WebSocketClient.queryValue(vmId),
                            headers("Authorization", "Bearer " + vmAuthToken, "User-Agent", USER_AGENT));
                    Noise.Initiator ini = new Noise.Initiator();
                    ini.initialize();
                    ws.sendBinary(ini.writeMessage1());
                    ini.readMessage2(ws.receiveBinary());
                    ws.sendBinary(ini.writeMessage3());
                    transport = ini.split();
                } catch (WebSocketClient.HttpStatus e) {
                    if (e.status == 401) return "authRejected";
                    if (e.status == 403) return "forbidden";
                    return "handshake: HTTP " + e.status;
                } catch (Exception e) { return "handshake: " + brief(e); }

                try {
                    Noise.Sent opened = transport.startStream("POST", "/api/gadget/control",
                            Noise.SERVICE_GADGET, null);
                    controlStreamId = opened.streamId;
                    for (byte[] f : opened.frames) ws.sendBinary(f);
                    registerId = UUID.randomUUID().toString().toLowerCase();
                    sendControl(Json.obj("type", "req", "id", registerId, "method", "link.register",
                            "params", Json.obj("node_id", nodeId, "display_name", Commands.DISPLAY_NAME,
                                    "platform", Commands.PLATFORM, "version", VERSION,
                                    "device_family", "gadget", "model_id", Commands.MODEL_ID,
                                    "metadata", Json.obj("model_name", Commands.DISPLAY_NAME),
                                    "is_wakeup_supported", false, "commands_v2", Commands.registered())));
                } catch (Exception e) { return "register: " + brief(e); }

                Thread ping = new Thread(() -> {
                    while (!closed) {
                        try { Thread.sleep(20000); } catch (InterruptedException e) { return; }
                        if (!closed) ws.ping();
                    }
                }, "musedive-ping");
                ping.setDaemon(true); ping.start();

                while (!closed && wantConnected) {
                    byte[] raw;
                    try { raw = ws.receiveBinary(); } catch (Exception e) { return brief(e); }
                    Noise.Frame frame;
                    try { frame = transport.decryptFrame(raw); }
                    catch (Exception e) { return "decrypt: " + brief(e); }
                    if (frame == null) continue;
                    if (frame.streamId != controlStreamId) { auxiliary(frame); continue; }
                    if ("reset".equals(frame.kind)) return "stream reset: " + frame.reason;
                    if ("response".equals(frame.kind)) {
                        if (frame.status < 200 || frame.status >= 300)
                            return frame.status == 403 ? "forbidden" : "control HTTP " + frame.status;
                        String o = controlBytes(frame.body); if (o != null) return o;
                        if (frame.endBody) return "control ended";
                    } else if ("bodyChunk".equals(frame.kind)) {
                        String o = controlBytes(frame.body); if (o != null) return o;
                        if (frame.endBody) return "control ended";
                    }
                }
                return "cancelled";
            } finally { close(); }
        }
        private String brief(Exception e) {
            String m = e.getMessage();
            return (m == null || m.isEmpty() ? e.getClass().getSimpleName() : m);
        }

        private String controlBytes(byte[] data) {
            List<Map<String, Object>> msgs;
            try { msgs = decoder.feed(data); } catch (Exception e) { return null; }  // upstream try?
            for (Map<String, Object> msg : msgs) {
                if (registerId.equals(msg.get("id")) && msg.get("method") == null) {
                    if (msg.get("error") != null || Boolean.FALSE.equals(msg.get("ok"))) return "forbidden";
                    connected = true; setStatus("Muse에 연결됨 (지시 대기 중)");
                    continue;
                }
                Object event = msg.get("event");
                if ("link.unpaired".equals(event) || "node.unpaired".equals(event)) return "unpaired";
                if ("link.invoke".equals(msg.get("method"))) invoke(msg);
            }
            return null;
        }

        private void invoke(Map<String, Object> msg) {
            String id = Json.str(msg, "id", "");
            if (id.isEmpty()) return;
            if (!(msg.get("command") instanceof String)) {
                quietly(Json.obj("method", "link.result", "id", id, "ok", false,
                        "error", "command must be a string"));
                return;
            }
            String command = (String) msg.get("command");
            Map<String, Object> params = Json.asObj(msg.get("params"));
            if (command.equals("device.guide")) {
                quietly(Json.obj("method", "link.result", "id", id, "ok", true,
                        "payload", Json.obj("format", "markdown", "guide", Commands.GUIDE)));
                return;
            }
            // Reserve in WebSocket order, before the next invocation can be dispatched.
            Gate.Ticket ticket = command.equals("device.health") ? null
                    : gate.reserve(Commands.queueLimit(Commands.timeoutSeconds(command), command));
            Thread t = new Thread(() -> {
                Map<String, Object> result = null;
                boolean acquired = false;
                try {
                    if (ticket != null) {
                        acquired = gate.enter(ticket);
                        if (!acquired) {
                            reply(id, Json.obj("ok", false,
                                    "error", "another phone action is still running (queue timeout)"));
                            return;
                        }
                    }
                    result = dispatch(command, params);
                } catch (Throwable e) {
                    // An Error in a command must still produce a reply;
                    // a dead invoke thread reads as a dead gadget.
                    result = Json.obj("ok", false,
                            "error", "command failed (" + e.getClass().getSimpleName() + ")");
                } finally { if (acquired) gate.leave(); }
                reply(id, result);
            }, "musedive-invoke");
            t.setDaemon(true); t.start();
        }
        private Map<String, Object> dispatch(String command, Map<String, Object> params) {
            AppState.lastCommand = command;
            // Stricter than upstream (which gates on capture+HID readiness): the user's arm
            // switch is the Android equivalent, checked again after the queue so Stop blocks
            // commands that were already waiting. Health and guide always answer.
            if (!AppState.isArmed() && !command.equals("device.health"))
                return Json.obj("ok", false, "error",
                        "MuseDive is not armed on the phone. Ask the user to arm it; do not retry in a loop.");
            CommandHandler h = handler;
            if (h == null) return Json.obj("ok", false, "error", "no command handler installed");
            try {
                Map<String, Object> r = h.handle(command, params);
                return r == null ? Json.obj("ok", false, "error", "handler returned nothing") : r;
            } catch (Throwable e) {
                return Json.obj("ok", false, "error",
                        "command failed (" + e.getClass().getSimpleName() + ")");
            }
        }
        private void reply(String id, Map<String, Object> result) {
            result = new LinkedHashMap<>(result);
            result.put("method", "link.result"); result.put("id", id);
            if (Noise.encodeControl(result).length > Noise.MAX_CONTROL) {
                if (result.get("payload") instanceof Map) {
                    Map<String, Object> p = new LinkedHashMap<>(Json.asObj(result.get("payload")));
                    p.remove("data_base64"); p.put("image_omitted", "exceeded_256kb_budget");
                    result.put("payload", p);
                }
            }
            if (Noise.encodeControl(result).length > Noise.MAX_CONTROL)
                result = Json.obj("method", "link.result", "id", id, "ok", false,
                        "error", "result exceeded the 256 KiB control budget");
            quietly(result);
        }
        private void quietly(Map<String, Object> o) { try { sendControl(o); } catch (Exception ignored) { } }
        private void sendControl(Map<String, Object> o) throws Exception {
            if (transport == null) throw new Noise.Error("not connected");
            byte[] framed = Noise.encodeControl(o);
            if (framed.length > Noise.MAX_CONTROL) throw new Noise.Error("payload too large " + framed.length);
            for (byte[] f : transport.bodyChunk(controlStreamId, framed, Noise.SERVICE_GADGET, false))
                ws.sendBinary(f);
        }

        private void auxiliary(Noise.Frame frame) {
            Consumer<Noise.Frame> h = streamHandlers.get(frame.streamId);
            if (h != null) { h.accept(frame); return; }
            Response r = responses.get(frame.streamId);
            if (r == null) return;
            if ("response".equals(frame.kind)) {
                r.status = frame.status; r.data.write(frame.body, 0, frame.body.length);
                if (frame.endBody) finish(frame.streamId, false);
            } else if ("bodyChunk".equals(frame.kind)) {
                r.data.write(frame.body, 0, frame.body.length);
                if (frame.endBody) finish(frame.streamId, false);
            } else if ("reset".equals(frame.kind)) finish(frame.streamId, true);
        }
        private void finish(long id, boolean failed) {
            Response r = responses.remove(id);
            if (r != null) { r.failed = failed; r.done.countDown(); }
        }
        /** Register before sending: a reply can arrive while the last frame is still going out. */
        private Object[] exchange(Noise.Sent sent, double timeoutSeconds) {
            Response r = new Response();
            responses.put(sent.streamId, r);
            try { for (byte[] f : sent.frames) ws.sendBinary(f); }
            catch (Exception e) { finish(sent.streamId, true); return new Object[]{0, new byte[0]}; }
            try {
                if (!r.done.await((long) (timeoutSeconds * 1000), TimeUnit.MILLISECONDS))
                    finish(sent.streamId, true);
            } catch (InterruptedException e) { finish(sent.streamId, true); }
            return r.failed ? new Object[]{0, new byte[0]} : new Object[]{r.status, r.data.toByteArray()};
        }

        boolean uploadFile(String path, byte[] data, String filename, String mimeType) {
            if (transport == null) return false;
            String boundary = "musedive-" + UUID.randomUUID().toString().replace("-", "");
            ByteArrayOutputStream body = new ByteArrayOutputStream();
            for (String[] f : new String[][]{{"path", path}, {"overwrite", "true"}, {"create_parent", "true"}})
                write(body, "--" + boundary + "\r\nContent-Disposition: form-data; name=\"" + f[0]
                        + "\"\r\n\r\n" + f[1] + "\r\n");
            write(body, "--" + boundary + "\r\nContent-Disposition: form-data; name=\"file\"; filename=\""
                    + filename + "\"\r\nContent-Type: " + mimeType + "\r\n\r\n");
            body.write(data, 0, data.length);
            write(body, "\r\n--" + boundary + "--\r\n");
            try {
                Noise.Sent sent = transport.httpRequest("POST", "/fs/upload", body.toByteArray(),
                        Noise.SERVICE_DAEMON, Arrays.asList(new Noise.Header("content-type",
                                "multipart/form-data; boundary=" + boundary)));
                int status = (Integer) exchange(sent, 8)[0];
                return status >= 200 && status < 300;
            } catch (Exception e) { return false; }
        }
        private void write(ByteArrayOutputStream o, String s) {
            byte[] b = Crypto.utf8(s); o.write(b, 0, b.length);
        }

        // ---- voice turn: subscribe first, then the note (upstream timings) ----
        String voiceTurn(byte[] body, String sessionId, VoiceCallbacks cb) {
            if (transport == null) return "Muse에 연결되어 있지 않습니다";
            VoiceProtocol.Turn turn = new VoiceProtocol.Turn(sessionId);
            final byte[][] pending = {new byte[0]};
            final boolean[] subscribed = {false};
            final Long[] activeSub = {null};
            final long[] lastReply = {0};
            final String[] heardShown = {""};

            Consumer<byte[]> take = data -> {
                synchronized (pending) {
                    pending[0] = Bytes.concat(pending[0], data);
                    int nl;
                    while ((nl = indexOf(pending[0], (byte) 0x0A)) >= 0) {
                        String line = new String(pending[0], 0, nl, StandardCharsets.UTF_8);
                        pending[0] = Arrays.copyOfRange(pending[0], nl + 1, pending[0].length);
                        VoiceProtocol.Row row = VoiceProtocol.Row.parse(line);
                        if (row == null) continue;
                        String reply = turn.accept(row);
                        if (reply != null) { lastReply[0] = System.currentTimeMillis(); cb.onReply(reply); }
                        if (!turn.heard.isEmpty() && !turn.heard.equals(heardShown[0])) {
                            heardShown[0] = turn.heard; cb.onHeard(turn.heard);
                        }
                    }
                }
            };
            Runnable closeSub = () -> {
                if (activeSub[0] == null) return;
                long sub = activeSub[0]; activeSub[0] = null; subscribed[0] = false;
                streamHandlers.remove(sub);
                try { for (byte[] f : transport.reset(sub, Noise.SERVICE_DAEMON,
                        Noise.RESET_CANCELLED, "turn over")) ws.sendBinary(f); }
                catch (Exception ignored) { }
            };
            java.util.function.IntSupplier openSub = () -> {
                closeSub.run();
                synchronized (pending) { pending[0] = new byte[0]; }
                Noise.Sent sub;
                try { sub = transport.httpRequest("POST", "/chat/subscribe",
                        VoiceProtocol.subscribeBody(sessionId), Noise.SERVICE_DAEMON,
                        voiceHeaders("application/x-ndjson")); }
                catch (Exception e) { return 0; }
                activeSub[0] = sub.streamId; subscribed[0] = true;
                final int[] code = {-1}; final CountDownLatch latch = new CountDownLatch(1);
                streamHandlers.put(sub.streamId, frame -> {
                    if ("response".equals(frame.kind)) {
                        boolean ok = frame.status >= 200 && frame.status < 300;
                        if (!ok) subscribed[0] = false;
                        if (code[0] < 0) { code[0] = frame.status; latch.countDown(); }
                        if (ok) take.accept(frame.body);
                        if (frame.endBody) subscribed[0] = false;
                    } else if ("bodyChunk".equals(frame.kind)) {
                        take.accept(frame.body);
                        if (frame.endBody) subscribed[0] = false;
                    } else if ("reset".equals(frame.kind)) {
                        subscribed[0] = false;
                        if (code[0] < 0) { code[0] = 0; latch.countDown(); }
                    }
                });
                try { for (byte[] f : sub.frames) ws.sendBinary(f); }
                catch (Exception e) { closeSub.run(); return 0; }
                try { latch.await(10, TimeUnit.SECONDS); } catch (InterruptedException ignored) { }
                int c = code[0] < 0 ? 0 : code[0];
                if (c < 200 || c >= 300) closeSub.run();
                return c;
            };

            try {
                int initial = openSub.getAsInt();
                boolean fresh = !sessionId.isEmpty() && initial == 404;
                if ((initial < 200 || initial >= 300) && !fresh) return "답변 수신을 시작할 수 없습니다";
                Noise.Sent note;
                try { note = transport.httpRequest("POST", "/chat/stream", body,
                        Noise.SERVICE_DAEMON, voiceHeaders("application/json")); }
                catch (Exception e) { return "음성을 보낼 수 없습니다"; }
                Object[] ackR = exchange(note, 20);
                int status = (Integer) ackR[0];
                VoiceProtocol.Ack ack = VoiceProtocol.Ack.parse((byte[]) ackR[1]);
                if (status < 200 || status >= 300 || ack == null)
                    return status == 0 ? "Muse 응답이 없습니다" : "Muse가 받지 않았습니다 (" + status + ")";
                List<String> early = turn.acknowledged(ack);
                if (!turn.heard.isEmpty() && !turn.heard.equals(heardShown[0])) {
                    heardShown[0] = turn.heard; cb.onHeard(turn.heard);
                }
                for (String r : early) { lastReply[0] = System.currentTimeMillis(); cb.onReply(r); }
                if (fresh) {
                    int reopened = openSub.getAsInt();
                    if (reopened < 200 || reopened >= 300) return "답변 수신을 시작할 수 없습니다";
                }
                long began = System.currentTimeMillis();
                while (subscribed[0] && !closed) {
                    try { Thread.sleep(200); } catch (InterruptedException e) { break; }
                    if (lastReply[0] != 0) {
                        if (System.currentTimeMillis() - lastReply[0] >= 4000) break;   // settleAfterReply
                    } else if (System.currentTimeMillis() - began >= 60000) break;      // replyTimeout
                }
                return turn.replies.isEmpty() ? "no_reply" : null;
            } finally { closeSub.run(); }
        }
        private List<Noise.Header> voiceHeaders(String accept) {
            return Arrays.asList(
                    new Noise.Header("x-request-id", "musedive-" + UUID.randomUUID().toString().toLowerCase()),
                    new Noise.Header("x-app-id", "hatch-web"),
                    new Noise.Header("content-type", "application/json"),
                    new Noise.Header("accept", accept));
        }
        private int indexOf(byte[] a, byte b) {
            for (int i = 0; i < a.length; i++) if (a[i] == b) return i;
            return -1;
        }
    }
}
