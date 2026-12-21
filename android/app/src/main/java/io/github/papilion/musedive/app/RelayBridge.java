package io.github.papilion.musedive.app;

import android.content.Context;
import android.content.SharedPreferences;
import android.security.keystore.KeyGenParameterSpec;
import android.security.keystore.KeyProperties;
import android.util.Base64;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.security.KeyStore;
import java.util.Map;

import javax.crypto.Cipher;
import javax.crypto.KeyGenerator;
import javax.crypto.SecretKey;
import javax.crypto.spec.GCMParameterSpec;

import io.github.papilion.musedive.core.AppState;
import io.github.papilion.musedive.core.Json;

/**
 * Optional instruction relay, the Android equivalent of upstream's RelayBridge and
 * docs/API-REFERENCE.md. The relay service itself is not part of this repository.
 *
 * <p>Off unless the user configures an origin and pairs. Upstream takes the origin
 * and gateway header name from build settings; a sideloaded Android build has no
 * such step, so they are settings fields here. Everything on the wire is the same:
 * POST JSON only, no redirects, 200 and under 12,000 bytes or it is refused,
 * /phone/pair with a 48-hex one-time code, /phone/next once a second while armed
 * and once with armed=false on stop, /phone/result with verified / not_verified /
 * blocked. Only a plan (or the one fixed battery sentence) is ever run; any other
 * goal text, or a job with 10 s or less left, is answered blocked without acting.
 * Screen images and screen text are never sent to the relay.
 *
 * <p>Deliberate differences: https only, no localhost exception (task decision;
 * upstream allowed localhost for development), and the fixed battery sentence maps
 * to an Android settings plan instead of the iPhone one.
 *
 * <p>Keys are stored AES-GCM encrypted under an AndroidKeyStore key, the closest
 * equivalent of upstream's this-device-only keychain item. Nothing is logged.
 */
public final class RelayBridge {

    public interface PlanRunner {
        /** Run a plan locally; returns the phone.run result body. Blocking. */
        Map<String, Object> run(String planText);
    }

    public interface Listener {
        void onRelayStatus(String status);
    }

    static final String BATTERY_GOAL =
            "Show the Battery screen in iPhone Settings. Do not change settings.";
    private static final String BATTERY_PLAN =
            "ADVPILOT 1; OPEN 설정 | Settings; TAP 배터리 | Battery; "
                    + "SEE 배터리 사용량 | Battery usage | 절전 모드 | Battery Saver; END";

    private static final String PREFS = "relay";
    private static final String KEY_ALIAS = "musedive-relay-keys";
    private static final int MAX_RESPONSE = 12000;

    private final Context ctx;
    private final SharedPreferences prefs;
    private volatile PlanRunner runner;
    private volatile Listener listener;
    private volatile boolean polling;
    private Thread pollThread;
    private volatile String label = "연결 안 됨";

    public RelayBridge(Context ctx) {
        this.ctx = ctx.getApplicationContext();
        prefs = this.ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        if (paired()) label = "페어링됨 (대기 중 아님)";
    }

    public void setPlanRunner(PlanRunner r) { runner = r; }
    public void setListener(Listener l) { listener = l; }
    public String label() { return label; }
    public String origin() { return prefs.getString("origin", ""); }
    public String gatewayHeader() { return prefs.getString("header", ""); }
    public boolean configured() { return !origin().isEmpty() && !gatewayHeader().isEmpty(); }
    public boolean paired() { return configured() && prefs.contains("keys"); }

    /**
     * Pair with a relay. Blocking network call; returns null on success, else a
     * Korean error for the screen.
     */
    public String pair(String origin, String header, String gatewayKey, String code) {
        origin = trim(origin);
        header = trim(header);
        gatewayKey = trim(gatewayKey);
        code = trim(code);
        while (origin.endsWith("/")) origin = origin.substring(0, origin.length() - 1);
        if (!origin.startsWith("https://") || origin.length() < 12 || hasWhitespace(origin)) {
            return "릴레이 주소는 https:// 로 시작해야 합니다.";
        }
        if (!header.matches("[A-Za-z0-9-]{1,64}")) {
            return "게이트웨이 헤더 이름 형식을 확인해 주세요.";
        }
        if (gatewayKey.length() < 20 || gatewayKey.length() > 2048 || hasWhitespace(gatewayKey)
                || !code.matches("[0-9a-f]{48}")) {
            return "연결 키와 페어링 코드(16진수 48자리) 형식을 확인해 주세요.";
        }
        try {
            Map<String, Object> answer = post(origin, header, "phone/pair",
                    gatewayKey, null, Json.obj("code", code));
            String device = Json.str(answer, "device_token", "");
            if (!device.matches("[0-9a-f]{64}")) {
                return "서비스가 예상과 다른 응답을 보냈습니다.";
            }
            String sealed = seal(Json.stringify(Json.obj("gateway", gatewayKey, "device", device)));
            if (sealed == null) return "키를 저장하지 못했습니다.";
            prefs.edit().putString("origin", origin).putString("header", header)
                    .putString("keys", sealed).apply();
            setLabel("페어링됨 (대기 중 아님)");
            return null;
        } catch (Exception e) {
            return "릴레이에 연결하지 못했습니다: " + safeMessage(e);
        }
    }

    public void forget() {
        stopPolling(false);
        prefs.edit().remove("keys").apply();
        setLabel("연결 안 됨");
    }

    /** Start the 1 s poll. No-op unless paired; the loop itself checks armed. */
    public synchronized void startPolling() {
        if (polling || !paired()) return;
        polling = true;
        pollThread = new Thread(this::pollLoop, "musedive-relay");
        pollThread.start();
    }

    /**
     * Stop polling. When tellRelay, one last /phone/next with armed=false goes out
     * so the relay knows nobody is waiting, as upstream does on stop.
     */
    public synchronized void stopPolling(boolean tellRelay) {
        boolean was = polling;
        polling = false;
        Thread t = pollThread;
        pollThread = null;
        if (t != null) t.interrupt();
        if (was && tellRelay && paired()) {
            new Thread(() -> {
                try { next(false); } catch (Exception ignored) { }
            }, "musedive-relay-bye").start();
        }
        if (paired()) setLabel("페어링됨 (대기 중 아님)");
    }

    private void pollLoop() {
        setLabel("릴레이 지시 대기 중");
        while (polling && AppState.isArmed()) {
            try {
                Map<String, Object> job = next(true);
                if (job != null) {
                    handle(job);
                    continue;
                }
            } catch (Exception e) {
                setLabel("릴레이 응답 없음: " + safeMessage(e));
            }
            try { Thread.sleep(1000); } catch (InterruptedException e) { break; }
        }
        polling = false;
    }

    private void handle(Map<String, Object> job) {
        String id = Json.str(job, "id", "");
        String goal = Json.str(job, "goal", "");
        double left = Json.num(job, "expires", 0) - System.currentTimeMillis() / 1000.0;
        String plan = null;
        if (BATTERY_GOAL.equals(goal)) {
            plan = BATTERY_PLAN;
        } else if (goal.trim().startsWith("ADVPILOT 1")) {
            plan = goal;
        }
        // 10 s: below this not even the shortest plan can finish and still report.
        if (id.isEmpty() || plan == null || left <= 10 || runner == null || !AppState.isArmed()) {
            if (!id.isEmpty()) report(id, "blocked");
            return;
        }
        String state = "blocked";
        try {
            Map<String, Object> result = runner.run(plan);
            state = outcomeOf(result);
        } catch (RuntimeException e) {
            state = "not_verified";
        }
        report(id, state);
    }

    /**
     * phone.run result body to relay state. A refused/invalid plan (ok=false with
     * no outcome) is blocked, matching upstream's parse-failure path.
     */
    static String outcomeOf(Map<String, Object> result) {
        if (result == null) return "blocked";
        Map<String, Object> payload = Json.asObj(result.get("payload"));
        String outcome = Json.str(payload, "outcome", Json.str(result, "outcome", ""));
        if ("verified".equals(outcome) || "not_verified".equals(outcome)
                || "blocked".equals(outcome)) {
            return outcome;
        }
        return Json.bool(result, "ok", false) ? "not_verified" : "blocked";
    }

    private Map<String, Object> next(boolean armed) throws Exception {
        String[] keys = keys();
        if (keys == null) throw new Exception("먼저 페어링해 주세요");
        Map<String, Object> poll = post(origin(), gatewayHeader(), "phone/next",
                keys[0], keys[1], Json.obj("armed", armed));
        Object task = poll.get("task");
        return task instanceof Map ? Json.asObj(task) : null;
    }

    private void report(String id, String state) {
        try {
            String[] keys = keys();
            if (keys == null) return;
            Map<String, Object> ack = post(origin(), gatewayHeader(), "phone/result",
                    keys[0], keys[1], Json.obj("id", id, "state", state));
            setLabel(Json.bool(ack, "ok", false)
                    ? "릴레이에 결과를 보냈습니다 (" + state + ")"
                    : "릴레이가 결과를 받지 못했습니다");
        } catch (Exception e) {
            setLabel("릴레이에 결과를 보내지 못했습니다");
        }
    }

    private static Map<String, Object> post(String origin, String header, String path,
            String gateway, String device, Map<String, Object> body) throws Exception {
        if (!origin.startsWith("https://")) throw new Exception("릴레이가 설정되지 않았습니다");
        HttpURLConnection c = (HttpURLConnection) new URL(origin + "/" + path).openConnection();
        try {
            c.setRequestMethod("POST");
            c.setConnectTimeout(6000);
            c.setReadTimeout(9000);
            c.setInstanceFollowRedirects(false);
            c.setUseCaches(false);
            c.setRequestProperty("Content-Type", "application/json");
            c.setRequestProperty(header, "Bearer " + gateway);
            if (device != null) c.setRequestProperty("Authorization", "Bearer " + device);
            c.setDoOutput(true);
            try (OutputStream out = c.getOutputStream()) {
                out.write(Json.stringify(body).getBytes(StandardCharsets.UTF_8));
            }
            int code = c.getResponseCode();
            ByteArrayOutputStream buf = new ByteArrayOutputStream();
            InputStream in = code == 200 ? c.getInputStream() : c.getErrorStream();
            if (in != null) {
                byte[] chunk = new byte[4096];
                int n;
                while ((n = in.read(chunk)) > 0) {
                    buf.write(chunk, 0, n);
                    if (buf.size() >= MAX_RESPONSE) break;
                }
                in.close();
            }
            if (code != 200 || buf.size() >= MAX_RESPONSE) {
                throw new Exception("서비스가 응답하지 않습니다 (" + code + ")");
            }
            Object parsed = Json.parse(new String(buf.toByteArray(), StandardCharsets.UTF_8));
            if (!(parsed instanceof Map)) throw new Exception("서비스 응답 형식이 다릅니다");
            return Json.asObj(parsed);
        } finally {
            c.disconnect();
        }
    }

    // ------------------------------------------------------------- key store

    private String[] keys() {
        String sealed = prefs.getString("keys", null);
        if (sealed == null) return null;
        String plain = unseal(sealed);
        if (plain == null) return null;
        Map<String, Object> m = Json.asObj(Json.parse(plain));
        String g = Json.str(m, "gateway", "");
        String d = Json.str(m, "device", "");
        return g.isEmpty() || d.isEmpty() ? null : new String[] {g, d};
    }

    private static SecretKey storeKey() throws Exception {
        KeyStore ks = KeyStore.getInstance("AndroidKeyStore");
        ks.load(null);
        if (ks.containsAlias(KEY_ALIAS)) {
            return ((KeyStore.SecretKeyEntry) ks.getEntry(KEY_ALIAS, null)).getSecretKey();
        }
        KeyGenerator gen = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore");
        gen.init(new KeyGenParameterSpec.Builder(KEY_ALIAS,
                KeyProperties.PURPOSE_ENCRYPT | KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .build());
        return gen.generateKey();
    }

    private static String seal(String plain) {
        try {
            Cipher c = Cipher.getInstance("AES/GCM/NoPadding");
            c.init(Cipher.ENCRYPT_MODE, storeKey());
            byte[] iv = c.getIV();
            byte[] body = c.doFinal(plain.getBytes(StandardCharsets.UTF_8));
            byte[] all = new byte[iv.length + body.length];
            System.arraycopy(iv, 0, all, 0, iv.length);
            System.arraycopy(body, 0, all, iv.length, body.length);
            return iv.length + ":" + Base64.encodeToString(all, Base64.NO_WRAP);
        } catch (Exception e) {
            return null;
        }
    }

    private static String unseal(String sealed) {
        try {
            int colon = sealed.indexOf(':');
            int ivLen = Integer.parseInt(sealed.substring(0, colon));
            byte[] all = Base64.decode(sealed.substring(colon + 1), Base64.NO_WRAP);
            Cipher c = Cipher.getInstance("AES/GCM/NoPadding");
            c.init(Cipher.DECRYPT_MODE, storeKey(),
                    new GCMParameterSpec(128, all, 0, ivLen));
            return new String(c.doFinal(all, ivLen, all.length - ivLen), StandardCharsets.UTF_8);
        } catch (Exception e) {
            return null;
        }
    }

    private void setLabel(String s) {
        label = s;
        Listener l = listener;
        if (l != null) l.onRelayStatus(s);
    }

    private static String trim(String s) { return s == null ? "" : s.trim(); }

    private static boolean hasWhitespace(String s) {
        for (int i = 0; i < s.length(); i++) if (Character.isWhitespace(s.charAt(i))) return true;
        return false;
    }

    private static String safeMessage(Exception e) {
        String m = e.getMessage();
        return m == null || m.isEmpty() ? e.getClass().getSimpleName() : m;
    }
}
