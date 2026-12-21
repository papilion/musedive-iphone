package io.github.papilion.musedive.protocol;

import io.github.papilion.musedive.core.Bytes;
import io.github.papilion.musedive.core.Json;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * BLE pairing v5 (community, confirm_app), transport-agnostic. Upstream
 * MusePairingSession + the message routing of MuseBLEPeripheral.
 *
 * <b>API for the BLE GATT server (module C)</b>
 * <pre>
 *   PairingSession s = new PairingSession(sdkToken);   // sdkToken must start "mgst_", len&gt;=12 (C checks,
 *                                                       // as upstream peripheral does); node/mac generated
 *   s.nodeId / s.deviceId / s.mac                       // public final Strings
 *   List&lt;byte[]&gt; replies = s.handleMessage(assembledBytes);  // one whole (un-chunked) RX message in,
 *                                                       // whole TX messages out, in order. C chunks each
 *                                                       // with BleFraming.encodeChunks(msg, mtu) and notifies.
 *   PairingRecord r = s.takeProvisionedRecord();        // non-null once provision_v2 was accepted
 *                                                       // (wifi_connecting/wifi_connected already queued)
 *   // then, off the BLE thread: GET ServerHosts.apiRoot(r.api_url_v2)+"/fetch_vms" with
 *   //   Authorization: Bearer r.access_token, X-API-Version: 1.0.0  -> 200 and vm_list present?
 *   List&lt;byte[]&gt; tail = s.finishProvision(authOk, savedOk); // auth_ok / error_auth_failed / error_storage
 *   s.reset();                                          // on unsubscribe/disconnect
 *   s.isConfirmed() / s.state()                         // "idle|waitClientFinished|ready|provisioning"
 * </pre>
 * MuseBridge.verifyPairing(record) does that /fetch_vms check; bridge.importRecord(r)==null means saved.
 * Upstream stops advertising 1.2 s after auth_ok and staggers TX chunks 50 ms; that timing is C's.
 * Not thread-safe: call from one thread (finishProvision may be called from the verify thread
 * if C serialises it with handleMessage).
 */
public final class PairingSession {
    public static final int VERSION = 5;
    public static final String MODEL = "hatch_link", CIPHER_SUITE = "p256-hkdf-sha256-aes-gcm-v1",
            POLICY_APP = "confirm_app", POLICY_BUTTON = "confirm_press",
            AUTH_COMMUNITY = "none", AUTH_OFFICIAL = "fleet_ecdsa_p256_v1",
            RECORD_LABEL = "hatch-link ble setup v1";
    private static final Set<String> PLAINTEXT_STATUSES = new HashSet<>(Arrays.asList(
            "error_encryption_required", "error_pairing_invalid_hello",
            "error_pairing_unavailable", "error_pairing_decrypt"));
    private static final Set<String> SENSITIVE = new HashSet<>(Arrays.asList(
            "provision", "provision_v2", "wifi_scan", "ota", "device.ota", "unpair", "set_wifi", "set_auth"));

    public final String nodeId, deviceId, mac, firmwareVersion, sdkToken, pairingPolicy;
    private String state = "idle";
    private byte[] rxKey, txKey;
    private String sessionIdB64 = "";
    private long rxCounter, txCounter;
    private boolean plaintextBlocked, verifyInFlight;
    private PairingRecord provisioned;

    public PairingSession(String sdkToken) {
        this(sdkToken, String.format("%06x", new SecureRandom().nextInt(0x1000000)));
    }
    private PairingSession(String sdkToken, String hex6) {
        this("gadget-" + hex6, "hatch-link:02:ad:70:" + hex6.substring(0, 2) + ":"
                + hex6.substring(2, 4) + ":" + hex6.substring(4),
                "02:ad:70:" + hex6.substring(0, 2) + ":" + hex6.substring(2, 4) + ":" + hex6.substring(4),
                PairingRecord.BleConstants.FIRMWARE_VERSION, sdkToken, POLICY_APP);
    }
    public PairingSession(String nodeId, String deviceId, String mac, String firmwareVersion,
                          String sdkToken, String pairingPolicy) {
        this.nodeId = nodeId; this.deviceId = deviceId; this.mac = mac;
        this.firmwareVersion = firmwareVersion == null || firmwareVersion.isEmpty() ? "unknown" : firmwareVersion;
        this.sdkToken = sdkToken; this.pairingPolicy = pairingPolicy;
    }
    public String state() { return state; }
    public String nodeId() { return nodeId; }
    public boolean isConfirmed() { return state.equals("ready") || state.equals("provisioning"); }
    public void reset() {
        state = "idle"; rxKey = txKey = null; sessionIdB64 = "";
        rxCounter = txCounter = 0; plaintextBlocked = false; verifyInFlight = false; provisioned = null;
    }

    public Map<String, Object> deviceInfo(boolean networkReady) {
        return Json.obj("type", "device_info", "node_id", nodeId, "version", firmwareVersion,
                "firmware_version", firmwareVersion, "device_id", deviceId, "mac", mac, "model", MODEL,
                "pairing_protocol", VERSION, "pairing_auth", AUTH_COMMUNITY, "pairing_auth_epoch", 0,
                "pairing_policy", pairingPolicy, "build_sha", "", "network_ready", networkReady);
    }

    static String transcript(boolean community, int epoch, String policy, String deviceId, String nodeId,
                             String mac, String fw, String mPub, String dPub, String mNonce, String dNonce) {
        return String.join("\n", "hatch-link-pairing-v" + VERSION, "version=" + VERSION,
                "initiator_role=mobile", "responder_role=link", "device_id=" + deviceId,
                "node_id=" + nodeId, "mac=" + mac, "model=" + MODEL, "firmware_version=" + fw,
                "selected_cipher_suite=" + CIPHER_SUITE,
                "pairing_auth=" + (community ? AUTH_COMMUNITY : AUTH_OFFICIAL),
                "pairing_auth_epoch=" + epoch, "pairing_policy=" + policy,
                "confirm_timeout_seconds=" + (POLICY_BUTTON.equals(policy) ? 60 : 0),
                "mobile_pub=" + mPub, "device_pub=" + dPub,
                "mobile_nonce=" + mNonce, "device_nonce=" + dNonce);
    }
    /** @return {mobileTx, mobileRx, sessionId16} */
    static byte[][] deriveSessionKeys(byte[] ecdh, byte[] mNonce, byte[] dNonce, byte[] transcriptHash) {
        byte[] salt = Crypto.sha256(mNonce, dNonce, transcriptHash);
        byte[] secret = Crypto.hkdf(ecdh, salt, Crypto.utf8(RECORD_LABEL), 32);
        byte[] tx = Crypto.hkdfExpand(secret, Crypto.utf8("mobile->device"), 32);
        byte[] rx = Crypto.hkdfExpand(secret, Crypto.utf8("device->mobile"), 32);
        byte[] sid = Arrays.copyOf(Crypto.sha256(Crypto.utf8("hatch-link session id v1"), transcriptHash, ecdh), 16);
        return new byte[][]{tx, rx, sid};
    }
    static byte[] recordNonce(int direction, long counter) {
        byte[] n = new byte[12]; n[0] = (byte) direction;
        for (int i = 0; i < 8; i++) n[11 - i] = (byte) (counter >>> (8 * i));
        return n;
    }
    static byte[] recordAad(String sid, int direction, long counter) {
        return Crypto.utf8(RECORD_LABEL + "|" + sid + "|" + (direction == 0 ? "m2d" : "d2m") + "|" + counter);
    }

    public Map<String, Object> handleHello(Map<String, Object> msg) throws Exception {
        return handleHello(msg, null, null);
    }
    /** Fixed key/nonce only for the upstream test vector. */
    Map<String, Object> handleHello(Map<String, Object> msg, BigInteger fixedScalar, byte[] fixedNonce) throws Exception {
        Object v = msg.get("version");
        if (!(v instanceof Number) || ((Number) v).intValue() != VERSION
                || !AUTH_COMMUNITY.equals(msg.get("pairing_auth"))
                || !pairingPolicy.equals(msg.get("pairing_policy")))
            throw new Exception("error_pairing_invalid_hello");
        reset();
        byte[] mPub, mNonce; BigInteger[] peer;
        try {
            mPub = Crypto.base64UrlDecode(msg.get("mobile_pub"));
            mNonce = Crypto.base64UrlDecode(msg.get("mobile_nonce"));
            if (mPub.length != 65 || mPub[0] != 4 || mNonce.length != 16) throw new Exception("x");
            peer = P256.decode(mPub);
        } catch (Exception e) { reset(); throw new Exception("error_pairing_invalid_hello"); }
        BigInteger scalar = fixedScalar != null ? fixedScalar : P256.randomScalar();
        byte[] dPub = P256.encode(P256.multiply(scalar, P256.G));
        byte[] dNonce = fixedNonce != null ? fixedNonce : Crypto.randomBytes(16);
        String t = transcript(true, 0, pairingPolicy, deviceId, nodeId, mac, firmwareVersion,
                Crypto.base64Url(mPub), Crypto.base64Url(dPub),
                Crypto.base64Url(mNonce), Crypto.base64Url(dNonce));
        byte[] th = Crypto.sha256(Crypto.utf8(t));
        BigInteger[] shared = P256.multiply(scalar, peer);
        if (shared == null) { reset(); throw new Exception("error_pairing_invalid_hello"); }
        byte[][] keys = deriveSessionKeys(P256.fixed32(shared[0]), mNonce, dNonce, th);
        rxKey = keys[0]; txKey = keys[1]; sessionIdB64 = Crypto.base64Url(keys[2]);
        rxCounter = txCounter = 0; state = "waitClientFinished";
        Map<String, Object> reply = Json.obj("type", "pairing_ready", "version", VERSION,
                "device_id", deviceId, "node_id", nodeId, "mac", mac, "model", MODEL,
                "firmware_version", firmwareVersion, "pairing_auth", AUTH_COMMUNITY,
                "pairing_auth_epoch", 0, "pairing_policy", pairingPolicy,
                "device_pub", Crypto.base64Url(dPub), "device_nonce", Crypto.base64Url(dNonce),
                "transcript_hash", Crypto.base64Url(th), "session_id", sessionIdB64);
        if (POLICY_BUTTON.equals(pairingPolicy)) reply.put("confirm_timeout_seconds", 60);
        return reply;
    }

    public String decrypt(Map<String, Object> env) throws Exception {
        if (state.equals("idle") || rxKey == null) { reset(); throw new Exception("error_pairing_decrypt"); }
        try {
            Object cs = env.get("counter");
            if (!sessionIdB64.equals(env.get("session_id")) || !(cs instanceof String)
                    || !((String) cs).matches("[0-9]+")) throw new Exception("x");
            long counter = Long.parseLong((String) cs);
            if (counter != rxCounter) throw new Exception("x");
            byte[] ct = Crypto.base64UrlDecode(env.get("ciphertext"), 16384);
            byte[] tag = Crypto.base64UrlDecode(env.get("tag"));
            if (tag.length != 16) throw new Exception("x");
            byte[] plain = Crypto.aesGcmDecrypt(rxKey, recordNonce(0, counter),
                    recordAad(sessionIdB64, 0, counter), Bytes.concat(ct, tag));
            rxCounter++;
            return new String(plain, StandardCharsets.UTF_8);
        } catch (Exception e) { reset(); throw new Exception("error_pairing_decrypt"); }
    }

    public boolean handleClientFinished(Map<String, Object> cmd) {
        if (cmd.size() != 1 || !"pairing_client_finished".equals(cmd.get("action"))
                || !state.equals("waitClientFinished") || rxCounter != 1) { reset(); return false; }
        state = "ready"; return true;
    }
    public boolean markProvisioning() {
        if (state.equals("ready")) state = "provisioning";
        return state.equals("provisioning");
    }
    public Map<String, Object> encryptJson(String plaintext) {
        if (state.equals("idle") || txKey == null) return null;
        try {
            long c = txCounter;
            byte[] sealed = Crypto.aesGcmEncrypt(txKey, recordNonce(1, c),
                    recordAad(sessionIdB64, 1, c), Crypto.utf8(plaintext));
            txCounter++;
            return Json.obj("type", "pairing_encrypted", "session_id", sessionIdB64,
                    "counter", String.valueOf(c),
                    "ciphertext", Crypto.base64Url(Arrays.copyOf(sealed, sealed.length - 16)),
                    "tag", Crypto.base64Url(Arrays.copyOfRange(sealed, sealed.length - 16, sealed.length)));
        } catch (Exception e) { return null; }
    }
    public Map<String, Object> encryptStatus(String status) {
        Map<String, Object> m = Json.obj("type", "status", "status", status);
        if (sdkToken != null && !sdkToken.isEmpty() && status.equals("pairing_confirmed"))
            m.put("sdk_token", sdkToken);
        return encryptJson(Json.stringify(m));
    }

    // ---- message routing (upstream MuseBLEPeripheral.handleMessage) ----
    public List<byte[]> handleMessage(byte[] raw) {
        List<byte[]> out = new ArrayList<>();
        route(raw, false, out);
        return out;
    }
    private void sendJson(List<byte[]> out, Map<String, Object> o) { if (o != null) out.add(Crypto.utf8(Json.stringify(o))); }
    private void sendStatus(List<byte[]> out, String status) {
        Map<String, Object> env = encryptStatus(status);
        if (env != null) sendJson(out, env);
        else if (!plaintextBlocked && PLAINTEXT_STATUSES.contains(status)) out.add(Crypto.utf8(status));
    }
    private void route(byte[] raw, boolean decrypted, List<byte[]> out) {
        Map<String, Object> obj;
        try { Object v = Json.parse(new String(raw, StandardCharsets.UTF_8));
            if (!(v instanceof Map)) throw new Exception("x"); obj = Json.asObj(v);
        } catch (Exception e) { sendStatus(out, "error_invalid_command"); return; }
        String action = Json.str(obj, "action", "");
        // Upstream reads only "action"; tolerate the envelope's own "type" spelling too.
        if (action.isEmpty() && "pairing_encrypted".equals(obj.get("type"))) action = "pairing_encrypted";
        if (!decrypted && action.equals("pairing_client_hello")) {
            try { Map<String, Object> ready = handleHello(obj); plaintextBlocked = true; sendJson(out, ready); }
            catch (Exception e) { sendStatus(out, e.getMessage() != null && e.getMessage().startsWith("error_")
                    ? e.getMessage() : "error_pairing_invalid_hello"); }
        } else if (!decrypted && action.equals("pairing_encrypted")) {
            try { route(Crypto.utf8(decrypt(obj)), true, out); }
            catch (Exception e) { sendStatus(out, "error_pairing_decrypt"); }
        } else if (action.equals("get_device_info")) {
            sendJson(out, deviceInfo(true));
        } else if (!decrypted && plaintextBlocked) {
            // ignore plaintext after pairing started
        } else if (!decrypted && SENSITIVE.contains(action)) {
            sendStatus(out, "error_encryption_required");
        } else if (decrypted && action.equals("pairing_client_finished")) {
            sendStatus(out, handleClientFinished(obj) ? "pairing_confirmed" : "error_pairing_decrypt");
        } else if (decrypted && SENSITIVE.contains(action) && !isConfirmed()) {
            sendStatus(out, "error_pairing_confirm_required");
        } else if (decrypted && action.equals("wifi_scan")) {
            sendJson(out, encryptJson(Json.stringify(Json.obj("type", "wifi_scan_result", "networks",
                    Arrays.asList(Json.obj("ssid", "Use current connection", "rssi", -40, "secure", false))))));
        } else if (decrypted && action.equals("provision_v2")) {
            provision(obj, out);
        } else {
            sendStatus(out, "error_unknown_action");
        }
    }
    private void provision(Map<String, Object> cmd, List<byte[]> out) {
        if (!(cmd.get("ssid") instanceof String) || !(cmd.get("password") instanceof String)
                || Json.str(cmd, "access_token", "").isEmpty()
                || Json.str(cmd, "refresh_token", "").isEmpty()
                || !"device".equals(cmd.get("token_type"))) { sendStatus(out, "error_missing_credentials"); return; }
        String api = Json.str(cmd, "api_url", ""), v2 = Json.str(cmd, "api_url_v2", ""),
                host = Json.str(cmd, "noise_host", "");
        if (!PairingRecord.ServerHosts.apiAllowed(api) || !PairingRecord.ServerHosts.apiAllowed(v2)
                || !PairingRecord.ServerHosts.noiseAllowed(host)) { sendStatus(out, "error_invalid_host"); return; }
        if (verifyInFlight) { sendStatus(out, "error_operation_in_progress"); return; }
        if (!markProvisioning()) { sendStatus(out, "error_pairing_confirm_required"); return; }
        PairingRecord r = new PairingRecord();
        r.node_id = nodeId; r.access_token = Json.str(cmd, "access_token", "");
        r.refresh_token = Json.str(cmd, "refresh_token", ""); r.username = Json.str(cmd, "username", "");
        r.api_url = api;
        r.api_url_v2 = v2.isEmpty() ? PairingRecord.BleConstants.DEFAULT_API_BASE : v2;
        r.noise_host = host.isEmpty() ? PairingRecord.BleConstants.DEFAULT_NOISE_HOST : host;
        r.preferred_vm_id = PairingRecord.VmSelector.sanitizePreferredVm(cmd.get("preferred_vm_id"));
        r.sdk_token = sdkToken;
        provisioned = r; verifyInFlight = true;
        sendStatus(out, "wifi_connecting");
        sendStatus(out, "wifi_connected");
    }
    /** The accepted provision_v2 record, once. C verifies + saves it, then finishProvision. */
    public PairingRecord takeProvisionedRecord() { PairingRecord r = provisioned; provisioned = null; return r; }
    public List<byte[]> finishProvision(boolean authOk, boolean savedOk) {
        List<byte[]> out = new ArrayList<>();
        verifyInFlight = false;
        if (!state.equals("provisioning")) return out;
        sendStatus(out, !authOk ? "error_auth_failed" : !savedOk ? "error_storage" : "auth_ok");
        return out;
    }

    /** P-256 affine arithmetic for the ephemeral pairing ECDH. Not constant-time (see X25519 note);
     *  the scalar lives for one pairing attempt. Points are validated on decode. */
    static final class P256 {
        static final BigInteger P = new BigInteger("FFFFFFFF00000001000000000000000000000000FFFFFFFFFFFFFFFFFFFFFFFF", 16);
        static final BigInteger A = P.subtract(BigInteger.valueOf(3));
        static final BigInteger B = new BigInteger("5AC635D8AA3A93E7B3EBBD55769886BC651D06B0CC53B0F63BCE3C3E27D2604B", 16);
        static final BigInteger N = new BigInteger("FFFFFFFF00000000FFFFFFFFFFFFFFFFBCE6FAADA7179E84F3B9CAC2FC632551", 16);
        static final BigInteger[] G = {
            new BigInteger("6B17D1F2E12C4247F8BCE6E563A440F277037D812DEB33A0F4A13945D898C296", 16),
            new BigInteger("4FE342E2FE1A7F9B8EE7EB4A7C0F9E162BCE33576B315ECECBB6406837BF51F5", 16)};
        static BigInteger randomScalar() {
            SecureRandom r = new SecureRandom();
            while (true) { BigInteger k = new BigInteger(256, r);
                if (k.signum() > 0 && k.compareTo(N) < 0) return k; }
        }
        static BigInteger[] decode(byte[] x963) throws Exception {
            BigInteger x = new BigInteger(1, Arrays.copyOfRange(x963, 1, 33));
            BigInteger y = new BigInteger(1, Arrays.copyOfRange(x963, 33, 65));
            if (x.compareTo(P) >= 0 || y.compareTo(P) >= 0) throw new Exception("point");
            BigInteger l = y.multiply(y).mod(P);
            BigInteger r = x.pow(3).add(A.multiply(x)).add(B).mod(P);
            if (!l.equals(r)) throw new Exception("point not on curve");
            return new BigInteger[]{x, y};
        }
        static byte[] fixed32(BigInteger v) {
            byte[] b = v.toByteArray(), out = new byte[32];
            int n = Math.min(32, b.length);
            System.arraycopy(b, b.length - n, out, 32 - n, n);
            return out;
        }
        static byte[] encode(BigInteger[] p) { return Bytes.concat(new byte[]{4}, fixed32(p[0]), fixed32(p[1])); }
        static BigInteger[] add(BigInteger[] p, BigInteger[] q) {
            if (p == null) return q; if (q == null) return p;
            BigInteger m;
            if (p[0].equals(q[0])) {
                if (!p[1].equals(q[1]) || p[1].signum() == 0) return null;
                m = p[0].pow(2).multiply(BigInteger.valueOf(3)).add(A)
                        .multiply(p[1].shiftLeft(1).modInverse(P)).mod(P);
            } else {
                m = q[1].subtract(p[1]).multiply(q[0].subtract(p[0]).mod(P).modInverse(P)).mod(P);
            }
            BigInteger x = m.multiply(m).subtract(p[0]).subtract(q[0]).mod(P);
            BigInteger y = m.multiply(p[0].subtract(x)).subtract(p[1]).mod(P);
            return new BigInteger[]{x, y};
        }
        static BigInteger[] multiply(BigInteger k, BigInteger[] p) {
            BigInteger[] r = null, cur = p;
            for (int i = 0; i < k.bitLength(); i++) {
                if (k.testBit(i)) r = add(r, cur);
                cur = add(cur, cur);
            }
            return r;
        }
    }
}
