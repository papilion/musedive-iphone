package io.github.papilion.musedive;

import static org.junit.Assert.*;
import io.github.papilion.musedive.core.Bytes;
import io.github.papilion.musedive.core.Json;
import io.github.papilion.musedive.protocol.*;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import org.junit.Test;

// Test vectors for pairing v5 / VM selection are the values in upstream Tests/MuseProtocolTests.swift
// (Muse Gadget SDK link_pairing_v5.json, vm-select-v1.json, Apache-2.0); assertions are new.
public class ProtocolTests {

    @Test public void x25519Rfc7748() {
        byte[] priv = Bytes.unhex("77076d0a7318a57d3c16c17251b26645df4c2f87ebc0992ab177fba51db92c2a");
        assertEquals("8520f0098930a754748b7ddcb43ef75a0dbf3a0d26381af4eba4a98eaa9b4e6a",
                Bytes.hex(X25519.publicKey(priv)));
        byte[] a = X25519.generatePrivateKey(), b = X25519.generatePrivateKey();
        assertArrayEquals(X25519.agree(a, X25519.publicKey(b)), X25519.agree(b, X25519.publicKey(a)));
    }

    @Test public void aesGcmRoundTripAndTamper() throws Exception {
        byte[] k = Crypto.randomBytes(32), n = new byte[12], ad = Crypto.utf8("ad");
        byte[] ct = Crypto.aesGcmEncrypt(k, n, ad, Crypto.utf8("hello"));
        assertEquals("hello", new String(Crypto.aesGcmDecrypt(k, n, ad, ct), StandardCharsets.UTF_8));
        ct[0] ^= 1;
        try { Crypto.aesGcmDecrypt(k, n, ad, ct); fail("tamper accepted"); } catch (Exception expected) { }
    }

    @Test public void jsonRoundTrip() {
        Object v = Json.parse("{\"b\":[1,2.5,true,null,\"한\\u00e9\\ud83d\\ude00\"],\"a\":{\"x\":\"y\"}}");
        Map<String, Object> m = Json.asObj(v);
        assertEquals("y", Json.str(Json.asObj(m.get("a")), "x", ""));
        assertEquals(2.5, (Double) Json.asList(m.get("b")).get(1), 0.0);
        String s = Json.stringify(v);
        assertTrue(s.startsWith("{\"a\":"));            // sorted keys
        assertTrue(s.contains("[1,2.5,true,null,"));    // integral double without .0
        assertEquals(s, Json.stringify(Json.parse(s)));
        assertEquals(5, Json.integer(Json.asObj(Json.parse("{\"v\":5}")), "v", 0));
    }

    @Test public void noiseHandshakeAndTransport() throws Exception {
        Noise.Initiator ini = new Noise.Initiator();
        Noise.Responder resp = new Noise.Responder(Crypto.utf8("hi-gadget"));
        ini.initialize(); resp.initialize();
        byte[] m1 = ini.writeMessage1(); assertEquals(32, m1.length);
        byte[] payload = ini.readMessage2(resp.readMessage1AndWriteMessage2(m1));
        assertEquals("hi-gadget", new String(payload, StandardCharsets.UTF_8));
        byte[] m3 = ini.writeMessage3(); assertEquals(64, m3.length);
        resp.readMessage3(m3);
        assertArrayEquals(ini.handshakeHash(), resp.handshakeHash());
        Noise.Transport t = ini.split();
        Noise.Sent sent = t.startStream("POST", "/api/gadget/control", Noise.SERVICE_GADGET, null);
        assertEquals(1, sent.streamId);
        assertEquals(1, sent.frames.size());
        // 80 KB body splits into 2 Noise chunks (65489-byte payload cap), as upstream.
        Noise.Sent big = t.httpRequest("POST", "/fs/upload", new byte[80000], Noise.SERVICE_DAEMON, null);
        assertEquals(2, big.streamId);
        assertEquals(2, big.frames.size());
    }

    @Test public void controlFraming() throws Exception {
        byte[] a = Noise.encodeControl(Json.obj("method", "link.invoke", "command", "phone.screen", "id", "1"));
        assertEquals(a.length - 4, (a[0] & 0xFF) | ((a[1] & 0xFF) << 8));   // little-endian u32
        Noise.ControlDecoder d = new Noise.ControlDecoder();
        assertTrue(d.feed(Arrays.copyOf(a, 7)).isEmpty());                  // partial
        List<Map<String, Object>> msgs = d.feed(Bytes.concat(
                Arrays.copyOfRange(a, 7, a.length), Noise.encodeControl(Json.obj("event", "x"))));
        assertEquals(2, msgs.size());
        assertEquals("phone.screen", msgs.get(0).get("command"));
        try { new Noise.ControlDecoder().feed(new byte[]{(byte) 0xFF, (byte) 0xFF, (byte) 0xFF, 0x7F});
            fail("oversize accepted"); } catch (Noise.Error expected) { }
        assertEquals(256 * 1024, Noise.MAX_CONTROL);
    }

    @Test public void bleChunking() throws Exception {
        byte[] payload = new byte[400];
        for (int i = 0; i < 400; i++) payload[i] = (byte) i;
        List<byte[]> chunks = BleFraming.encodeChunks(payload, 23);
        assertTrue(chunks.size() > 10);
        assertEquals(0xFE, chunks.get(0)[0] & 0xFF);
        BleFraming.Assembler asm = new BleFraming.Assembler();
        byte[] result = null;
        for (byte[] c : chunks) result = asm.feed(c);
        assertArrayEquals(payload, result);
        assertArrayEquals(Crypto.utf8("plain"), new BleFraming.Assembler().feed(Crypto.utf8("plain")));
        assertNull(new BleFraming.Assembler().feed(new byte[]{(byte) 0xFE, 3, 2, 1}));
    }

    @Test public void pairingRecordAndHosts() throws Exception {
        PairingRecord r = PairingRecord.fromJson(
                "{\"node_id\":\"gadget-1\",\"access_token\":\"a\",\"refresh_token\":\"r\"}");
        assertEquals("https://api.muse.ai", r.api_url_v2);
        assertEquals("hatch.metaaivm.com", r.noise_host);
        assertNull(r.sdk_token);
        assertEquals("gadget-1", PairingRecord.fromJson(r.toJson()).node_id);
        assertFalse(PairingRecord.ServerHosts.apiAllowed("https://evil.example"));
        assertEquals("https://api.muse.ai", PairingRecord.ServerHosts.apiRoot("https://evil.example"));
        assertEquals("hatch.metaaivm.com", PairingRecord.ServerHosts.noiseHost("evil.example"));
        try { PairingRecord.fromJson("{\"node_id\":\"x\"}"); fail(); } catch (Exception expected) { }
    }

    @Test public void vmSelection() {
        PairingRecord.Vm a = vm("default", "Primary", "wss://default.example/", true);
        PairingRecord.Vm b = vm("", "Kitchen", "wss://vm-two.example/", false);
        List<PairingRecord.Vm> vms = Arrays.asList(a, b);
        assertEquals("vm-two", PairingRecord.VmSelector.select(vms, "vm-two")[1]);
        assertEquals("default", PairingRecord.VmSelector.select(vms, "Kitchen")[1]);
        assertEquals("default", PairingRecord.VmSelector.select(vms, "gone")[1]);
        assertEquals("", PairingRecord.VmSelector.sanitizePreferredVm("a b"));
    }
    private PairingRecord.Vm vm(String id, String name, String url, boolean def) {
        PairingRecord.Vm v = new PairingRecord.Vm();
        v.vmId = id; v.vmName = name; v.vmUrl = url; v.vmAuthToken = "t"; v.isDefault = def; return v;
    }

    @Test public void voiceRowsAndTurn() {
        VoiceProtocol.Turn turn = new VoiceProtocol.Turn("s1");
        // Reply before the ack waits; other sessions are dropped.
        assertNull(turn.accept(row("message.assistant", "m1", "n1", "답변", "s1")));
        assertNull(turn.accept(row("message.assistant", "mX", "n1", "남의 것", "other")));
        VoiceProtocol.Ack ack = VoiceProtocol.Ack.parse(
                Crypto.utf8("{\"result\":{\"message_id\":\"n1\",\"reply_to_message_id\":\"p1\"}}"));
        assertEquals(Arrays.asList("답변"), turn.acknowledged(ack));
        assertNull(turn.accept(row("message.assistant", "m1", "n1", "답변", "s1")));   // once only
        turn.accept(row("message.user", "n1", "", "안녕하세요\n[file: voice_note.wav]", "s1"));
        assertEquals("안녕하세요", turn.heard);
        turn.accept(row("delta.message_start", "m2", "n1", "", "s1"));
        turn.accept(row("delta.text_append", "m2", "", "두 ", "s1"));
        turn.accept(row("delta.text_append", "m2", "", "번째", "s1"));
        assertEquals("두 번째", turn.accept(row("delta.message_done", "m2", "", "", "s1")));
        assertNull(turn.accept(row("message.assistant", "m3", "someone-else", "x", "s1")));
        byte[] wav = VoiceProtocol.wav(new short[]{0, 1000, -1000});
        assertEquals(44 + 6, wav.length);
        assertEquals("RIFF", new String(wav, 0, 4, StandardCharsets.US_ASCII));
        assertEquals(16000, (wav[24] & 0xFF) | ((wav[25] & 0xFF) << 8));
    }
    private VoiceProtocol.Row row(String event, String id, String replyTo, String text, String session) {
        return VoiceProtocol.Row.parse(Json.stringify(Json.obj("type", "event", "event", event,
                "payload", Json.obj("message_id", id, "reply_to_message_id", replyTo,
                        "display_text", text, "session_id", session))));
    }

    @Test public void commandsAndQueueLimit() {
        Map<String, Object> c = Commands.registered();
        assertEquals(13, c.size()); // + device.wait_for (v0.3.21)
        assertEquals(120000, Json.integer(Json.asObj(c.get("phone.run")), "timeout_ms", 0));
        assertEquals(60000, Json.integer(Json.asObj(c.get("phone.type")), "timeout_ms", 0));
        assertEquals(20.0, Commands.queueLimit(null, "phone.tap"), 0.0);
        assertEquals(20.0, Commands.queueLimit(45.0, "phone.tap"), 0.0);
        assertEquals(13.0, Commands.queueLimit(60.0, "phone.type"), 0.0);
        assertEquals(1.0, Commands.queueLimit(15.0, "phone.run"), 0.0);
        assertEquals(90000, Json.integer(Json.asObj(c.get("device.wait_for")), "timeout_ms", 0));
    }

    @Test public void pairingSessionRouting() {
        PairingSession s = new PairingSession("mgst_testtoken");
        assertTrue(s.nodeId.startsWith("gadget-"));
        List<byte[]> info = s.handleMessage(Crypto.utf8("{\"action\":\"get_device_info\"}"));
        Map<String, Object> m = Json.asObj(Json.parse(new String(info.get(0), StandardCharsets.UTF_8)));
        assertEquals("device_info", m.get("type"));
        assertEquals("hatch_link", m.get("model"));
        assertEquals(5, Json.integer(m, "pairing_protocol", 0));
        // Plaintext sensitive action before pairing -> plaintext error status.
        List<byte[]> e = s.handleMessage(Crypto.utf8("{\"action\":\"provision_v2\"}"));
        assertEquals("error_encryption_required", new String(e.get(0), StandardCharsets.UTF_8));
        assertNull(s.takeProvisionedRecord());
    }
}
