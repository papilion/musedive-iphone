package io.github.papilion.musedive.protocol;

import static org.junit.Assert.*;
import io.github.papilion.musedive.core.Bytes;
import io.github.papilion.musedive.core.Json;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import org.junit.Test;

/** Upstream link_pairing_v5 community_app_v5 vector values (Muse Gadget SDK, Apache-2.0),
 *  plus a full Noise transport round-trip against the test responder. */
public class ProtocolVectorTests {

    @Test public void pairingV5Vector() throws Exception {
        PairingSession s = new PairingSession("homelink-000001", "hatch-link:02:00:00:00:00:01",
                "02:00:00:00:00:01", "1.0.0", "mgst_testtoken", PairingSession.POLICY_APP);
        Map<String, Object> ready = s.handleHello(Json.obj(
                "action", "pairing_client_hello", "version", 5, "pairing_auth", "none",
                "pairing_policy", "confirm_app",
                "mobile_pub", "BGsX0fLhLEJH-Lzm5WOkQPJ3A32BLeszoPShOUXYmMKWT-NC4v4af5uO5-tKfA-eFivOM1drMV7Oy7ZAaDe_UfU",
                "mobile_nonce", "AAECAwQFBgcICQoLDA0ODw"),
                BigInteger.valueOf(2), Crypto.base64UrlDecode("EBESExQVFhcYGRobHB0eHw"));
        assertEquals("BHzyexiNA09-ilI4AwS1GsPAiWnid_IbNaYLSPxHZpl4B3dVENuO0EApPZrGn3Qw27p9reY86YIpngS3nSJ4c9E",
                ready.get("device_pub"));
        assertEquals("18Rs196tzddPGuj18pZ8rWObWYpwoDUIwocjnUASj_0", ready.get("transcript_hash"));
        assertEquals("z0eNLGw5mczvD4a1F2ubSQ", ready.get("session_id"));

        byte[][] keys = PairingSession.deriveSessionKeys(
                Bytes.unhex("7cf27b188d034f7e8a52380304b51ac3c08969e277f21b35a60b48fc47669978"),
                Crypto.base64UrlDecode("AAECAwQFBgcICQoLDA0ODw"),
                Crypto.base64UrlDecode("EBESExQVFhcYGRobHB0eHw"),
                Crypto.base64UrlDecode("18Rs196tzddPGuj18pZ8rWObWYpwoDUIwocjnUASj_0"));
        assertEquals("ee25e7f1eb3c05cc8465634e5f634deed858862b1c4c35fa434dc926f7facaeb", Bytes.hex(keys[0]));
        assertEquals("9abb2954b05e2f5f7112e9bfd41fd970602e27ed07453c1cff51f575de5d0b4e", Bytes.hex(keys[1]));

        String plain = s.decrypt(Json.obj("type", "pairing_encrypted",
                "session_id", "z0eNLGw5mczvD4a1F2ubSQ", "counter", "0",
                "ciphertext", "uwNX3KEkix5T6nWce3s2SKPPh-5E31x-UIHFSK6MpMUg562B",
                "tag", "zT4kU6XK-rM7rvt3VEITLg"));
        assertEquals("{\"action\":\"pairing_client_finished\"}", plain);
        assertTrue(s.handleClientFinished(Json.asObj(Json.parse(plain))));
        assertTrue(s.isConfirmed());
        Map<String, Object> env = s.encryptStatus("pairing_confirmed");
        byte[] opened = Crypto.aesGcmDecrypt(keys[1], PairingSession.recordNonce(1, 0),
                PairingSession.recordAad("z0eNLGw5mczvD4a1F2ubSQ", 1, 0),
                Bytes.concat(Crypto.base64UrlDecode(env.get("ciphertext")),
                        Crypto.base64UrlDecode(env.get("tag"))));
        Map<String, Object> obj = Json.asObj(Json.parse(new String(opened, StandardCharsets.UTF_8)));
        assertEquals("pairing_confirmed", obj.get("status"));
        assertEquals("mgst_testtoken", obj.get("sdk_token"));
    }

    @Test public void noiseTransportRoundTrip() throws Exception {
        Noise.Initiator ini = new Noise.Initiator();
        Noise.Responder resp = new Noise.Responder(Crypto.utf8("hi-gadget"));
        ini.initialize(); resp.initialize();
        ini.readMessage2(resp.readMessage1AndWriteMessage2(ini.writeMessage1()));
        resp.readMessage3(ini.writeMessage3());
        Noise.Transport t = ini.split();
        Noise.CipherState[] server = resp.splitCiphers();   // {send, recv}

        // Client -> server: gadget control stream open.
        Noise.Sent sent = t.startStream("POST", "/api/gadget/control", Noise.SERVICE_GADGET, null);
        Noise.FrameDecoder serverDecoder = new Noise.FrameDecoder();
        byte[] whole = serverDecoder.decode(server[1].decrypt(new byte[0], sent.frames.get(0)));
        byte[][] payload = new byte[1][];
        assertEquals(Noise.SERVICE_GADGET, Noise.serviceRequestHead(whole, payload)[0]);
        Noise.Frame req = Noise.Frame.decode(payload[0]);
        assertEquals("request", req.kind);
        assertEquals("POST", req.verb);
        assertEquals("/api/gadget/control", req.path);
        assertFalse(req.endBody);

        // Server -> client: 200 response carrying one length-prefixed link.invoke,
        // split across Noise chunks by padding it past one chunk.
        Noise.Frame r = new Noise.Frame();
        r.streamId = sent.streamId; r.kind = "response"; r.status = 200;
        r.body = Noise.encodeControl(Json.obj("method", "link.invoke", "id", "7",
                "command", "phone.screen", "params", Json.obj("pad", "x".repeat(70000))));
        Noise.Frame got = null;
        for (byte[] chunk : Noise.split(Noise.serviceResponse(r.encode())))
            got = t.decryptFrame(server[0].encrypt(new byte[0], chunk));
        assertNotNull(got);
        assertEquals(200, got.status);
        java.util.List<Map<String, Object>> msgs = new Noise.ControlDecoder().feed(got.body);
        assertEquals(1, msgs.size());
        assertEquals("phone.screen", msgs.get(0).get("command"));
    }

    @Test public void refreshFailureDetailKeepsOnlySafeCode() {
        assertEquals("네트워크 오류", MuseBridge.refreshFailureDetail(null, new byte[0]));
        assertEquals("HTTP 401, refresh_revoked", MuseBridge.refreshFailureDetail(401,
                "{\"error_code\":\"refresh_revoked\"}".getBytes(StandardCharsets.UTF_8)));
        assertEquals("HTTP 403, invalid_sdk_token", MuseBridge.refreshFailureDetail(403,
                "{\"error\":{\"code\":\"invalid_sdk_token\"}}".getBytes(StandardCharsets.UTF_8)));
        // Free-form messages (which could echo a credential) are dropped.
        assertEquals("HTTP 401", MuseBridge.refreshFailureDetail(401,
                "{\"error\":\"bad token abc def\"}".getBytes(StandardCharsets.UTF_8)));
        assertEquals("HTTP 500", MuseBridge.refreshFailureDetail(500,
                "not json".getBytes(StandardCharsets.UTF_8)));
    }

    @Test public void gateSerialisesAndTimesOut() throws Exception {
        MuseBridge.Gate g = new MuseBridge.Gate();
        MuseBridge.Gate.Ticket a = g.reserve(5), b = g.reserve(0.2);
        assertTrue(g.enter(a));
        assertFalse(g.enter(b));          // queue deadline while occupied
        g.leave();
        MuseBridge.Gate.Ticket c = g.reserve(5);
        g.expireAll();
        assertFalse(g.enter(c));
    }
}
