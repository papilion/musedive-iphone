package io.github.papilion.musedive.protocol;

import io.github.papilion.musedive.core.Bytes;
import io.github.papilion.musedive.core.Json;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ThreadLocalRandom;

// Protocol constants/framing match upstream MuseDive Sources/Core/MuseNoise.swift
// (itself translated from the Muse Gadget SDK, Apache-2.0, commit 6a1630e). New code.

/** Minimal protobuf + service envelopes + Noise_XX_25519_AESGCM_SHA256 + control framing. */
public final class Noise {
    private Noise() {}
    public static final class Error extends Exception { public Error(String m) { super(m); } }

    // ---- protobuf wire ----
    static final int VARINT = 0, FIXED64 = 1, DELIM = 2, FIXED32 = 5;
    static byte[] varint(long v) {
        ByteArrayOutputStream o = new ByteArrayOutputStream();
        while (true) { int b = (int) (v & 0x7F); v >>>= 7;
            if (v != 0) o.write(b | 0x80); else { o.write(b); return o.toByteArray(); } }
    }
    static byte[] key(int f, int w) { return varint(((long) f << 3) | w); }
    static byte[] varintField(int f, long v) { return Bytes.concat(key(f, VARINT), varint(v)); }
    static byte[] delimField(int f, byte[] p) { return Bytes.concat(key(f, DELIM), varint(p.length), p); }
    static byte[] stringField(int f, String s) { return delimField(f, Crypto.utf8(s)); }

    static final class Reader {
        final byte[] d; int off;
        Reader(byte[] d) { this.d = d; }
        boolean more() { return off < d.length; }
        long varint() throws Error {
            long v = 0; int shift = 0;
            for (int i = 0; i < 10; i++) {
                if (off >= d.length) throw new Error("truncated varint");
                int b = d[off++] & 0xFF;
                if (i == 9 && (b & 0xFE) != 0) throw new Error("malformed varint");
                v |= (long) (b & 0x7F) << shift;
                if ((b & 0x80) == 0) return v;
                shift += 7;
            }
            throw new Error("malformed varint");
        }
        int[] key() throws Error {
            long k = varint(); long f = k >>> 3; int w = (int) (k & 7);
            if (f <= 0 || f > (1 << 29) - 1 || (f >= 19000 && f <= 19999)) throw new Error("invalid field " + f);
            if (w != VARINT && w != FIXED64 && w != DELIM && w != FIXED32) throw new Error("invalid wire " + w);
            return new int[]{(int) f, w};
        }
        byte[] delim() throws Error {
            long n = varint();
            if (n < 0 || n > d.length - off) throw new Error("truncated delimited");
            byte[] r = Arrays.copyOfRange(d, off, off + (int) n); off += (int) n; return r;
        }
        String string() throws Error {
            try { return new String(delim(), StandardCharsets.UTF_8); }
            catch (Exception e) { throw new Error("invalid utf-8"); }
        }
        void skip(int w) throws Error {
            if (w == VARINT) varint();
            else if (w == FIXED64) { if (off + 8 > d.length) throw new Error("fixed64"); off += 8; }
            else if (w == DELIM) delim();
            else if (w == FIXED32) { if (off + 4 > d.length) throw new Error("fixed32"); off += 4; }
            else throw new Error("wire");
        }
        void need(int w, int want, String what) throws Error { if (w != want) throw new Error(what); }
    }

    public static final int SERVICE_DAEMON = 0, SERVICE_SENTINEL = 1, SERVICE_VAULT = 2,
            SERVICE_AUTHD = 3, SERVICE_GADGET = 6;
    public static final int RESET_UNSPECIFIED = 0, RESET_CANCELLED = 1, RESET_TIMEOUT = 2,
            RESET_PROTOCOL = 3, RESET_REFUSED = 4, RESET_INTERNAL = 5, RESET_UNAVAILABLE = 6;

    public static final class Header {
        public final String key, value;
        public Header(String k, String v) { key = k; value = v; }
        byte[] encode() { ByteArrayOutputStream o = new ByteArrayOutputStream();
            if (!key.isEmpty()) write(o, stringField(1, key));
            if (!value.isEmpty()) write(o, stringField(2, value)); return o.toByteArray(); }
        static Header decode(byte[] d) throws Error { Reader r = new Reader(d); String k = "", v = "";
            while (r.more()) { int[] kw = r.key();
                if (kw[0] == 1) { r.need(kw[1], DELIM, "Header.key"); k = r.string(); }
                else if (kw[0] == 2) { r.need(kw[1], DELIM, "Header.value"); v = r.string(); }
                else r.skip(kw[1]); }
            return new Header(k, v); }
    }
    static void write(ByteArrayOutputStream o, byte[] b) { o.write(b, 0, b.length); }

    public static final class Frame {
        public long streamId;
        public String kind;              // request|response|bodyChunk|reset|null
        public String verb = "", path = "", reason = "";
        public List<Header> headers = new ArrayList<>();
        public byte[] body = new byte[0];
        public boolean endBody;
        public int status, resetCode;

        byte[] encode() {
            ByteArrayOutputStream o = new ByteArrayOutputStream();
            if (streamId != 0) write(o, varintField(1, streamId));
            if ("request".equals(kind)) {
                ByteArrayOutputStream q = new ByteArrayOutputStream();
                if (!verb.isEmpty()) write(q, stringField(1, verb));
                if (!path.isEmpty()) write(q, stringField(2, path));
                for (Header h : headers) write(q, delimField(3, h.encode()));
                if (body.length > 0) write(q, delimField(4, body));
                if (endBody) write(q, varintField(5, 1));
                write(o, delimField(2, q.toByteArray()));
            } else if ("response".equals(kind)) {
                ByteArrayOutputStream q = new ByteArrayOutputStream();
                if (status != 0) write(q, varintField(1, status));
                for (Header h : headers) write(q, delimField(2, h.encode()));
                if (body.length > 0) write(q, delimField(3, body));
                if (endBody) write(q, varintField(4, 1));
                write(o, delimField(3, q.toByteArray()));
            } else if ("bodyChunk".equals(kind)) {
                ByteArrayOutputStream q = new ByteArrayOutputStream();
                if (body.length > 0) write(q, delimField(1, body));
                if (endBody) write(q, varintField(2, 1));
                write(o, delimField(4, q.toByteArray()));
            } else if ("reset".equals(kind)) {
                ByteArrayOutputStream q = new ByteArrayOutputStream();
                if (resetCode != 0) write(q, varintField(1, resetCode));
                if (!reason.isEmpty()) write(q, stringField(2, reason));
                write(o, delimField(5, q.toByteArray()));
            }
            return o.toByteArray();
        }

        static Frame decode(byte[] d) throws Error {
            Frame f = new Frame(); Reader r = new Reader(d);
            while (r.more()) { int[] kw = r.key();
                switch (kw[0]) {
                    case 1: r.need(kw[1], VARINT, "stream_id"); f.streamId = r.varint(); break;
                    case 2: r.need(kw[1], DELIM, "request"); f.kind = "request"; decodeReq(f, r.delim()); break;
                    case 3: r.need(kw[1], DELIM, "response"); f.kind = "response"; decodeResp(f, r.delim()); break;
                    case 4: r.need(kw[1], DELIM, "chunk"); f.kind = "bodyChunk"; decodeChunk(f, r.delim()); break;
                    case 5: r.need(kw[1], DELIM, "reset"); f.kind = "reset"; decodeReset(f, r.delim()); break;
                    default: r.skip(kw[1]);
                } }
            return f;
        }
        private static void decodeReq(Frame f, byte[] d) throws Error { Reader r = new Reader(d);
            while (r.more()) { int[] k = r.key();
                switch (k[0]) { case 1: f.verb = r.string(); break; case 2: f.path = r.string(); break;
                    case 3: f.headers.add(Header.decode(r.delim())); break; case 4: f.body = r.delim(); break;
                    case 5: f.endBody = r.varint() != 0; break; default: r.skip(k[1]); } } }
        private static void decodeResp(Frame f, byte[] d) throws Error { Reader r = new Reader(d);
            while (r.more()) { int[] k = r.key();
                switch (k[0]) { case 1: long v = r.varint();
                        if (v < Integer.MIN_VALUE || v > Integer.MAX_VALUE) throw new Error("status range");
                        f.status = (int) v; break;
                    case 2: f.headers.add(Header.decode(r.delim())); break; case 3: f.body = r.delim(); break;
                    case 4: f.endBody = r.varint() != 0; break; default: r.skip(k[1]); } } }
        private static void decodeChunk(Frame f, byte[] d) throws Error { Reader r = new Reader(d);
            while (r.more()) { int[] k = r.key();
                switch (k[0]) { case 1: f.body = r.delim(); break; case 2: f.endBody = r.varint() != 0; break;
                    default: r.skip(k[1]); } } }
        private static void decodeReset(Frame f, byte[] d) throws Error { Reader r = new Reader(d);
            while (r.more()) { int[] k = r.key();
                switch (k[0]) { case 1: long v = r.varint();
                        if (v < 0 || v > 6) throw new Error("Reset.code unknown"); f.resetCode = (int) v; break;
                    case 2: f.reason = r.string(); break; default: r.skip(k[1]); } } }
    }

    static byte[] serviceRequest(int service, byte[] payload) {
        ByteArrayOutputStream o = new ByteArrayOutputStream();
        if (service != SERVICE_DAEMON) write(o, varintField(1, service));
        if (payload.length > 0) write(o, delimField(2, payload));
        return o.toByteArray();
    }
    static int[] serviceRequestHead(byte[] d, byte[][] payloadOut) throws Error {
        Reader r = new Reader(d); int svc = 0; byte[] p = new byte[0];
        while (r.more()) { int[] k = r.key();
            if (k[0] == 1) { long v = r.varint();
                if (v != 0 && v != 1 && v != 2 && v != 3 && v != 6) throw new Error("unknown service " + v);
                svc = (int) v; }
            else if (k[0] == 2) p = r.delim(); else r.skip(k[1]); }
        payloadOut[0] = p; return new int[]{svc};
    }
    static byte[] serviceResponse(byte[] payload) { return payload.length == 0 ? new byte[0] : delimField(1, payload); }
    static byte[] decodeServiceResponse(byte[] d) throws Error {
        Reader r = new Reader(d); byte[] p = new byte[0];
        while (r.more()) { int[] k = r.key(); if (k[0] == 1) p = r.delim(); else r.skip(k[1]); }
        return p;
    }

    // ---- Noise chunk framing (65489 / 256 / 16 MiB / 16 pending, 60 s) ----
    public static final int MAX_CHUNK_PAYLOAD = 65489, MAX_TOTAL_CHUNKS = 256,
            MAX_ASSEMBLY = 16 * 1024 * 1024, MAX_PENDING = 16;
    static byte[] noiseFrame(long id, long idx, long total, byte[] payload) {
        ByteArrayOutputStream o = new ByteArrayOutputStream();
        if (id != 0) write(o, varintField(1, id));
        if (idx != 0) write(o, varintField(2, idx));
        if (total != 0) write(o, varintField(3, total));
        if (payload.length > 0) write(o, delimField(4, payload));
        return o.toByteArray();
    }
    static List<byte[]> split(byte[] data) throws Error { return split(data, ThreadLocalRandom.current().nextLong()); }
    static List<byte[]> split(byte[] data, long id) throws Error {
        List<byte[]> out = new ArrayList<>();
        if (data.length == 0) { out.add(noiseFrame(id, 0, 1, data)); return out; }
        int total = (data.length + MAX_CHUNK_PAYLOAD - 1) / MAX_CHUNK_PAYLOAD;
        if (total > MAX_TOTAL_CHUNKS) throw new Error("payload too large " + data.length);
        for (int i = 0; i < total; i++)
            out.add(noiseFrame(id, i, total,
                    Arrays.copyOfRange(data, i * MAX_CHUNK_PAYLOAD, Math.min((i + 1) * MAX_CHUNK_PAYLOAD, data.length))));
        return out;
    }
    static final class FrameDecoder {
        private static final class Asm { Map<Long, byte[]> chunks = new HashMap<>(); long total; int bytes; long at; }
        private final Map<Long, Asm> pending = new HashMap<>();
        private boolean poisoned;
        byte[] decode(byte[] frameBytes) throws Error {
            if (poisoned) throw new Error("poisoned");
            try {
                Reader r = new Reader(frameBytes); long id = 0, idx = 0, total = 1; byte[] payload = new byte[0];
                while (r.more()) { int[] k = r.key();
                    switch (k[0]) { case 1: id = r.varint(); break;
                        case 2: idx = r.varint(); if (idx < 0 || idx > 0xFFFFFFFFL) throw new Error("idx range"); break;
                        case 3: total = r.varint(); if (total < 0 || total > 0xFFFFFFFFL) throw new Error("total range"); break;
                        case 4: payload = r.delim(); break; default: r.skip(k[1]); } }
                if (total < 1 || total > MAX_TOTAL_CHUNKS) throw new Error("invalid totalChunks " + total);
                if (idx >= total) throw new Error("chunkIndex out of range");
                if (payload.length > MAX_CHUNK_PAYLOAD) throw new Error("payload too large");
                long now = System.currentTimeMillis();
                pending.values().removeIf(a -> now - a.at > 60000);
                Asm a = pending.get(id);
                if (a == null) {
                    if (pending.size() >= MAX_PENDING) throw new Error("too many pending assemblies");
                    a = new Asm(); a.total = total; a.at = now;
                }
                if (a.total != total) { pending.remove(id); throw new Error("inconsistent totalChunks"); }
                if (a.chunks.containsKey(idx)) { pending.remove(id); throw new Error("duplicate chunkIndex"); }
                a.bytes += payload.length;
                if (a.bytes > MAX_ASSEMBLY) { pending.remove(id); throw new Error("assembly too large"); }
                a.chunks.put(idx, payload);
                if (a.chunks.size() < a.total) { pending.put(id, a); return null; }
                pending.remove(id);
                ByteArrayOutputStream o = new ByteArrayOutputStream();
                for (long i = 0; i < a.total; i++) { byte[] c = a.chunks.get(i); if (c != null) write(o, c); }
                return o.toByteArray();
            } catch (Error e) { poisoned = true; throw e; }
        }
    }

    // ---- Noise XX ----
    static final class CipherState {
        static final long MAX_NONCE = (1L << 53) - 1;
        byte[] key; long nonce; boolean poisoned;
        void initializeKey(byte[] k) throws Error {
            if (poisoned) throw new Error("poisoned");
            if (k.length != 32) throw new Error("AES-GCM key must be 32 bytes");
            key = k.clone(); nonce = 0;
        }
        static byte[] nonceIV(long n) {   // 4 zero bytes || big-endian u64
            byte[] iv = new byte[12];
            for (int i = 0; i < 8; i++) iv[11 - i] = (byte) (n >>> (8 * i));
            return iv;
        }
        private long next() throws Error {
            if (nonce >= MAX_NONCE) { poisoned = true; throw new Error("nonce exhausted"); }
            return nonce++;
        }
        byte[] encrypt(byte[] ad, byte[] pt) throws Error {
            if (poisoned) throw new Error("poisoned");
            if (key == null) return pt;
            try { return Crypto.aesGcmEncrypt(key, nonceIV(next()), ad, pt); }
            catch (Error e) { throw e; } catch (Exception e) { poisoned = true; throw new Error("encrypt failed"); }
        }
        byte[] decrypt(byte[] ad, byte[] ct) throws Error {
            if (poisoned) throw new Error("poisoned");
            if (key == null) return ct;
            if (ct.length < 16) { poisoned = true; throw new Error("ciphertext shorter than tag"); }
            try { return Crypto.aesGcmDecrypt(key, nonceIV(next()), ad, ct); }
            catch (Error e) { throw e; } catch (Exception e) { poisoned = true; throw new Error("decrypt failed"); }
        }
    }

    static final String PROTOCOL_NAME = "Noise_XX_25519_AESGCM_SHA256";
    private static final String[] LOW_ORDER = {
        "0000000000000000000000000000000000000000000000000000000000000000",
        "0100000000000000000000000000000000000000000000000000000000000000",
        "e0eb7a7c3b41b8ae1656e3faf19fc46ada098deb9c32b1fd866205165f49b800",
        "5f9c95bca3508c24b1d0b1559c83ef5b04445cc4581c8e86d8224eddd09f1157",
        "ecffffffffffffffffffffffffffffffffffffffffffffffffffffffffffff7f",
        "edffffffffffffffffffffffffffffffffffffffffffffffffffffffffffff7f",
        "eeffffffffffffffffffffffffffffffffffffffffffffffffffffffffffff7f"};
    static byte[] dh(byte[] priv, byte[] pub) throws Error {
        if (pub.length != 32) throw new Error("x25519 invalid public key length");
        for (String h : LOW_ORDER) if (Bytes.constantTimeEqual(Bytes.unhex(h), pub)) throw new Error("x25519 low-order");
        byte[] raw = X25519.agree(priv, pub);
        if (Bytes.constantTimeEqual(raw, new byte[32])) throw new Error("x25519 all-zeros");
        return raw;
    }

    static final class Symmetric {
        byte[] ck = new byte[32], h = new byte[32]; CipherState cipher = new CipherState();
        void initialize() {
            byte[] name = Crypto.utf8(PROTOCOL_NAME);       // 28 bytes, zero-padded to 32
            h = new byte[32]; System.arraycopy(name, 0, h, 0, name.length);
            ck = h.clone(); mixHash(new byte[0]);            // empty prologue
        }
        void mixHash(byte[] d) { h = Crypto.sha256(h, d); }
        void mixKey(byte[] ikm) throws Error {
            byte[][] o = Crypto.hkdf2(ck, ikm); ck = o[0];
            cipher = new CipherState(); cipher.initializeKey(o[1]);
        }
        byte[] encryptAndHash(byte[] pt) throws Error { byte[] ct = cipher.encrypt(h, pt); mixHash(ct); return ct; }
        byte[] decryptAndHash(byte[] ct) throws Error { byte[] pt = cipher.decrypt(h, ct); mixHash(ct); return pt; }
        CipherState[] split() throws Error {
            byte[][] o = Crypto.hkdf2(ck, new byte[0]);
            ck = new byte[32]; h = new byte[32];
            CipherState a = new CipherState(), b = new CipherState();
            a.initializeKey(o[0]); b.initializeKey(o[1]);
            return new CipherState[]{a, b};
        }
    }

    /** Initiator. Static key is generated fresh in message 3, exactly as upstream. */
    public static final class Initiator {
        private final Symmetric ss = new Symmetric();
        private byte[] e, s, re, rs; private int phase; // 0 created 1 init 2 m1 3 m2 4 m3 5 split 6 dead
        public void initialize() throws Error { if (phase != 0) throw new Error("wrong phase"); ss.initialize(); phase = 1; }
        public byte[] writeMessage1() throws Error {
            if (phase != 1) throw new Error("wrong phase");
            try { e = X25519.generatePrivateKey(); byte[] pub = X25519.publicKey(e);
                ss.mixHash(pub); ss.encryptAndHash(new byte[0]); phase = 2; return pub;
            } catch (Error x) { phase = 6; throw x; }
        }
        public byte[] readMessage2(byte[] msg) throws Error {
            if (phase != 2) throw new Error("wrong phase");
            if (msg.length < 32 + 48 + 16) { phase = 6; throw new Error("message 2 too short " + msg.length); }
            try { re = Arrays.copyOfRange(msg, 0, 32); ss.mixHash(re);
                ss.mixKey(dh(e, re));                                            // ee
                rs = ss.decryptAndHash(Arrays.copyOfRange(msg, 32, 80));
                ss.mixKey(dh(e, rs));                                            // es
                byte[] payload = ss.decryptAndHash(Arrays.copyOfRange(msg, 80, msg.length));
                phase = 3; return payload;
            } catch (Error x) { phase = 6; throw x; }
        }
        public byte[] writeMessage3() throws Error {
            if (phase != 3) throw new Error("wrong phase");
            try { s = X25519.generatePrivateKey();
                byte[] encS = ss.encryptAndHash(X25519.publicKey(s));
                ss.mixKey(dh(s, re));                                            // se
                byte[] encP = ss.encryptAndHash(new byte[0]); phase = 4;
                return Bytes.concat(encS, encP);
            } catch (Error x) { phase = 6; throw x; }
        }
        public Transport split() throws Error {
            if (phase != 4) throw new Error("wrong phase"); phase = 5;
            e = s = re = rs = null; CipherState[] c = ss.split();
            return new Transport(c[0], c[1]);
        }
        public byte[] handshakeHash() { return ss.h.clone(); }
    }

    /** Test responder only (upstream keeps one for the same reason). */
    public static final class Responder {
        private final Symmetric ss = new Symmetric(); private final byte[] payload;
        private byte[] e, s, re; private int phase;
        public Responder(byte[] payload) { this.payload = payload == null ? new byte[0] : payload; }
        public void initialize() throws Error { if (phase != 0) throw new Error("wrong phase"); ss.initialize(); phase = 1; }
        public byte[] readMessage1AndWriteMessage2(byte[] m1) throws Error {
            if (phase != 1 || m1.length < 32) { phase = 6; throw new Error("msg1"); }
            re = Arrays.copyOfRange(m1, 0, 32); ss.mixHash(re);
            ss.decryptAndHash(Arrays.copyOfRange(m1, 32, m1.length));
            e = X25519.generatePrivateKey(); byte[] ePub = X25519.publicKey(e); ss.mixHash(ePub);
            ss.mixKey(dh(e, re));
            s = X25519.generatePrivateKey();
            byte[] encS = ss.encryptAndHash(X25519.publicKey(s));
            ss.mixKey(dh(s, re));
            phase = 2; return Bytes.concat(ePub, encS, ss.encryptAndHash(payload));
        }
        public void readMessage3(byte[] m3) throws Error {
            if (phase != 2 || m3.length < 64) { phase = 6; throw new Error("msg3"); }
            byte[] rs = ss.decryptAndHash(Arrays.copyOfRange(m3, 0, 48));
            ss.mixKey(dh(e, rs));
            ss.decryptAndHash(Arrays.copyOfRange(m3, 48, m3.length)); phase = 3;
        }
        /** send/recv swapped relative to the initiator. Test helper: raw cipher pair. */
        public CipherState[] splitCiphers() throws Error {
            if (phase != 3) throw new Error("wrong phase"); phase = 5;
            CipherState[] c = ss.split(); e = s = re = null;
            return new CipherState[]{c[1], c[0]};
        }
        public byte[] handshakeHash() { return ss.h.clone(); }
    }

    public static final class Sent { public long streamId; public List<byte[]> frames; }

    public static final class Transport {
        private final CipherState send, recv; private final FrameDecoder decoder = new FrameDecoder();
        private long nextStreamId = 1; private boolean dead;
        Transport(CipherState s, CipherState r) { send = s; recv = r; }
        // Sending is called from several threads (control results, uploads, voice); the
        // cipher nonce and stream id must advance atomically, so all sends lock here.
        public synchronized Sent httpRequest(String m, String p, byte[] body, int svc, List<Header> hs) throws Error {
            return request(m, p, body == null ? new byte[0] : body, svc, hs, true);
        }
        public synchronized Sent startStream(String m, String p, int svc, List<Header> hs) throws Error {
            return request(m, p, new byte[0], svc, hs, false);
        }
        private Sent request(String m, String p, byte[] body, int svc, List<Header> hs, boolean end) throws Error {
            if (dead) throw new Error("poisoned");
            try { Frame f = new Frame(); f.streamId = nextStreamId++; f.kind = "request";
                f.verb = m; f.path = p; f.body = body; f.endBody = end;
                if (hs != null) f.headers = hs;
                Sent s = new Sent(); s.streamId = f.streamId; s.frames = encryptRequest(svc, f); return s;
            } catch (Error e) { dead = true; throw e; }
        }
        public synchronized List<byte[]> bodyChunk(long sid, byte[] data, int svc, boolean end) throws Error {
            if (dead) throw new Error("poisoned");
            try { Frame f = new Frame(); f.streamId = sid; f.kind = "bodyChunk"; f.body = data; f.endBody = end;
                return encryptRequest(svc, f);
            } catch (Error e) { dead = true; throw e; }
        }
        public synchronized List<byte[]> reset(long sid, int svc, int code, String reason) throws Error {
            if (dead) throw new Error("poisoned");
            try { Frame f = new Frame(); f.streamId = sid; f.kind = "reset"; f.resetCode = code; f.reason = reason;
                return encryptRequest(svc, f);
            } catch (Error e) { dead = true; throw e; }
        }
        private List<byte[]> encryptRequest(int svc, Frame f) throws Error {
            List<byte[]> out = new ArrayList<>();
            for (byte[] p : split(serviceRequest(svc, f.encode()))) out.add(send.encrypt(new byte[0], p));
            return out;
        }
        /** Null while a multi-chunk message is still assembling. */
        public Frame decryptFrame(byte[] ct) throws Error {
            if (dead) throw new Error("poisoned");
            try { byte[] plain = recv.decrypt(new byte[0], ct);
                byte[] whole = decoder.decode(plain); if (whole == null) return null;
                byte[] payload = decodeServiceResponse(whole);
                if (payload.length == 0) throw new Error("empty ServiceResponse");
                Frame f = Frame.decode(payload);
                if ("request".equals(f.kind)) throw new Error("unexpected request frame from server");
                return f;
            } catch (Error e) { dead = true; throw e; }
        }
    }

    // ---- /api/gadget/control: little-endian u32 length-prefixed JSON ----
    public static final int MAX_CONTROL = 256 * 1024, MAX_INBOUND = 4 * 1024 * 1024;
    public static byte[] encodeControl(Map<String, Object> o) { return encodeControlRaw(Crypto.utf8(Json.stringify(o))); }
    public static byte[] encodeControlRaw(byte[] json) {
        byte[] out = new byte[4 + json.length];
        for (int i = 0; i < 4; i++) out[i] = (byte) (json.length >>> (8 * i));
        System.arraycopy(json, 0, out, 4, json.length);
        return out;
    }
    public static final class ControlDecoder {
        private byte[] buffer = new byte[0];
        public List<Map<String, Object>> feed(byte[] data) throws Error {
            buffer = Bytes.concat(buffer, data);
            List<Map<String, Object>> out = new ArrayList<>();
            while (buffer.length >= 4) {
                long len = (buffer[0] & 0xFFL) | ((buffer[1] & 0xFFL) << 8)
                        | ((buffer[2] & 0xFFL) << 16) | ((buffer[3] & 0xFFL) << 24);
                if (len > MAX_INBOUND) throw new Error("control message too large " + len);
                if (buffer.length < 4 + len) break;
                byte[] raw = Arrays.copyOfRange(buffer, 4, 4 + (int) len);
                buffer = Arrays.copyOfRange(buffer, 4 + (int) len, buffer.length);
                if (raw.length == 0) continue;
                try { Object v = Json.parse(new String(raw, StandardCharsets.UTF_8));
                    if (v instanceof Map) out.add(Json.asObj(v)); } catch (Exception ignored) { }
            }
            return out;
        }
    }
}
