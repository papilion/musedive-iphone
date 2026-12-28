using System.Security.Cryptography;
using System.Text;
using System.Text.Json.Nodes;

namespace MuseDive.Core;

// Protocol constants/framing match upstream MuseDive Sources/Core/MuseNoise.swift
// (itself translated from the Muse Gadget SDK, Apache-2.0) via the verified Android
// port protocol/Noise.java. New C# code.

/// <summary>
/// Minimal protobuf + service envelopes + Noise_XX_25519_AESGCM_SHA256 + control
/// framing. Direct port of Android Noise.java; field numbers and limits identical.
/// </summary>
public static class Noise
{
    // ---- protobuf wire ----
    internal const int Varint = 0, Fixed64 = 1, Delim = 2, Fixed32 = 5;

    internal static byte[] VarintBytes(long v)
    {
        var o = new List<byte>();
        ulong u = (ulong)v;
        while (true)
        {
            int b = (int)(u & 0x7F);
            u >>= 7;
            if (u != 0) o.Add((byte)(b | 0x80));
            else { o.Add((byte)b); return o.ToArray(); }
        }
    }

    internal static byte[] Key(int f, int w) => VarintBytes(((long)f << 3) | (uint)w);
    internal static byte[] VarintField(int f, long v) =>
        NoiseCrypto.Concat(Key(f, Varint), VarintBytes(v));
    internal static byte[] DelimField(int f, byte[] p) =>
        NoiseCrypto.Concat(Key(f, Delim), VarintBytes(p.Length), p);
    internal static byte[] StringField(int f, string s) => DelimField(f, NoiseCrypto.Utf8(s));

    internal sealed class Reader
    {
        private readonly byte[] _d;
        private int _off;
        public Reader(byte[] d) { _d = d; }
        public bool More() => _off < _d.Length;

        public long Varint()
        {
            long v = 0;
            int shift = 0;
            for (int i = 0; i < 10; i++)
            {
                if (_off >= _d.Length) throw new NoiseException("truncated varint");
                int b = _d[_off++] & 0xFF;
                if (i == 9 && (b & 0xFE) != 0) throw new NoiseException("malformed varint");
                v |= (long)(b & 0x7F) << shift;
                if ((b & 0x80) == 0) return v;
                shift += 7;
            }
            throw new NoiseException("malformed varint");
        }

        public (int Field, int Wire) Key()
        {
            long k = Varint();
            long f = k >>> 3;
            int w = (int)(k & 7);
            if (f <= 0 || f > (1 << 29) - 1 || (f >= 19000 && f <= 19999))
                throw new NoiseException("invalid field " + f);
            if (w != Noise.Varint && w != Noise.Fixed64 && w != Noise.Delim && w != Noise.Fixed32)
                throw new NoiseException("invalid wire " + w);
            return ((int)f, w);
        }

        public byte[] Delim()
        {
            long n = Varint();
            if (n < 0 || n > _d.Length - _off) throw new NoiseException("truncated delimited");
            byte[] r = _d.AsSpan(_off, (int)n).ToArray();
            _off += (int)n;
            return r;
        }

        public string String()
        {
            try { return new UTF8Encoding(false, true).GetString(Delim()); }
            catch (Exception e) when (e is not NoiseException)
            { throw new NoiseException("invalid utf-8"); }
        }

        public void Skip(int w)
        {
            switch (w)
            {
                case Noise.Varint: Varint(); break;
                case Noise.Fixed64:
                    if (_off + 8 > _d.Length) throw new NoiseException("fixed64");
                    _off += 8; break;
                case Noise.Delim: Delim(); break;
                case Noise.Fixed32:
                    if (_off + 4 > _d.Length) throw new NoiseException("fixed32");
                    _off += 4; break;
                default: throw new NoiseException("wire");
            }
        }

        public void Need(int w, int want, string what)
        {
            if (w != want) throw new NoiseException(what);
        }
    }

    public const int ServiceDaemon = 0, ServiceSentinel = 1, ServiceVault = 2,
        ServiceAuthd = 3, ServiceGadget = 6;
    public const int ResetUnspecified = 0, ResetCancelled = 1, ResetTimeout = 2,
        ResetProtocol = 3, ResetRefused = 4, ResetInternal = 5, ResetUnavailable = 6;

    public sealed class Header
    {
        public string Key, Value;
        public Header(string k, string v) { Key = k; Value = v; }

        internal byte[] Encode()
        {
            var o = new List<byte>();
            if (Key.Length > 0) o.AddRange(StringField(1, Key));
            if (Value.Length > 0) o.AddRange(StringField(2, Value));
            return o.ToArray();
        }

        internal static Header Decode(byte[] d)
        {
            var r = new Reader(d);
            string k = "", v = "";
            while (r.More())
            {
                (int f, int w) = r.Key();
                if (f == 1) { r.Need(w, Delim, "Header.key"); k = r.String(); }
                else if (f == 2) { r.Need(w, Delim, "Header.value"); v = r.String(); }
                else r.Skip(w);
            }
            return new Header(k, v);
        }
    }

    public sealed class Frame
    {
        public long StreamId;
        public string? Kind;              // request|response|bodyChunk|reset|null
        public string Verb = "", Path = "", Reason = "";
        public List<Header> Headers = new();
        public byte[] Body = Array.Empty<byte>();
        public bool EndBody;
        public int Status, ResetCode;

        internal byte[] Encode()
        {
            var o = new List<byte>();
            if (StreamId != 0) o.AddRange(VarintField(1, StreamId));
            if (Kind == "request")
            {
                var q = new List<byte>();
                if (Verb.Length > 0) q.AddRange(StringField(1, Verb));
                if (Path.Length > 0) q.AddRange(StringField(2, Path));
                foreach (Header h in Headers) q.AddRange(DelimField(3, h.Encode()));
                if (Body.Length > 0) q.AddRange(DelimField(4, Body));
                if (EndBody) q.AddRange(VarintField(5, 1));
                o.AddRange(DelimField(2, q.ToArray()));
            }
            else if (Kind == "response")
            {
                var q = new List<byte>();
                if (Status != 0) q.AddRange(VarintField(1, Status));
                foreach (Header h in Headers) q.AddRange(DelimField(2, h.Encode()));
                if (Body.Length > 0) q.AddRange(DelimField(3, Body));
                if (EndBody) q.AddRange(VarintField(4, 1));
                o.AddRange(DelimField(3, q.ToArray()));
            }
            else if (Kind == "bodyChunk")
            {
                var q = new List<byte>();
                if (Body.Length > 0) q.AddRange(DelimField(1, Body));
                if (EndBody) q.AddRange(VarintField(2, 1));
                o.AddRange(DelimField(4, q.ToArray()));
            }
            else if (Kind == "reset")
            {
                var q = new List<byte>();
                if (ResetCode != 0) q.AddRange(VarintField(1, ResetCode));
                if (Reason.Length > 0) q.AddRange(StringField(2, Reason));
                o.AddRange(DelimField(5, q.ToArray()));
            }
            return o.ToArray();
        }

        internal static Frame Decode(byte[] d)
        {
            var f = new Frame();
            var r = new Reader(d);
            while (r.More())
            {
                (int field, int w) = r.Key();
                switch (field)
                {
                    case 1: r.Need(w, Varint, "stream_id"); f.StreamId = r.Varint(); break;
                    case 2: r.Need(w, Delim, "request"); f.Kind = "request"; DecodeReq(f, r.Delim()); break;
                    case 3: r.Need(w, Delim, "response"); f.Kind = "response"; DecodeResp(f, r.Delim()); break;
                    case 4: r.Need(w, Delim, "chunk"); f.Kind = "bodyChunk"; DecodeChunk(f, r.Delim()); break;
                    case 5: r.Need(w, Delim, "reset"); f.Kind = "reset"; DecodeReset(f, r.Delim()); break;
                    default: r.Skip(w); break;
                }
            }
            return f;
        }

        private static void DecodeReq(Frame f, byte[] d)
        {
            var r = new Reader(d);
            while (r.More())
            {
                (int field, int w) = r.Key();
                switch (field)
                {
                    case 1: f.Verb = r.String(); break;
                    case 2: f.Path = r.String(); break;
                    case 3: f.Headers.Add(Header.Decode(r.Delim())); break;
                    case 4: f.Body = r.Delim(); break;
                    case 5: f.EndBody = r.Varint() != 0; break;
                    default: r.Skip(w); break;
                }
            }
        }

        private static void DecodeResp(Frame f, byte[] d)
        {
            var r = new Reader(d);
            while (r.More())
            {
                (int field, int w) = r.Key();
                switch (field)
                {
                    case 1:
                        long v = r.Varint();
                        if (v < int.MinValue || v > int.MaxValue)
                            throw new NoiseException("status range");
                        f.Status = (int)v; break;
                    case 2: f.Headers.Add(Header.Decode(r.Delim())); break;
                    case 3: f.Body = r.Delim(); break;
                    case 4: f.EndBody = r.Varint() != 0; break;
                    default: r.Skip(w); break;
                }
            }
        }

        private static void DecodeChunk(Frame f, byte[] d)
        {
            var r = new Reader(d);
            while (r.More())
            {
                (int field, int w) = r.Key();
                switch (field)
                {
                    case 1: f.Body = r.Delim(); break;
                    case 2: f.EndBody = r.Varint() != 0; break;
                    default: r.Skip(w); break;
                }
            }
        }

        private static void DecodeReset(Frame f, byte[] d)
        {
            var r = new Reader(d);
            while (r.More())
            {
                (int field, int w) = r.Key();
                switch (field)
                {
                    case 1:
                        long v = r.Varint();
                        if (v < 0 || v > 6) throw new NoiseException("Reset.code unknown");
                        f.ResetCode = (int)v; break;
                    case 2: f.Reason = r.String(); break;
                    default: r.Skip(w); break;
                }
            }
        }
    }

    internal static byte[] ServiceRequest(int service, byte[] payload)
    {
        var o = new List<byte>();
        if (service != ServiceDaemon) o.AddRange(VarintField(1, service));
        if (payload.Length > 0) o.AddRange(DelimField(2, payload));
        return o.ToArray();
    }

    internal static byte[] DecodeServiceResponse(byte[] d)
    {
        var r = new Reader(d);
        byte[] p = Array.Empty<byte>();
        while (r.More())
        {
            (int f, int w) = r.Key();
            if (f == 1) p = r.Delim(); else r.Skip(w);
        }
        return p;
    }

    // ---- Noise chunk framing (65489 / 256 / 16 MiB / 16 pending, 60 s) ----
    public const int MaxChunkPayload = 65489, MaxTotalChunks = 256,
        MaxAssembly = 16 * 1024 * 1024, MaxPending = 16;

    internal static byte[] NoiseFrame(long id, long idx, long total, byte[] payload)
    {
        var o = new List<byte>();
        if (id != 0) o.AddRange(VarintField(1, id));
        if (idx != 0) o.AddRange(VarintField(2, idx));
        if (total != 0) o.AddRange(VarintField(3, total));
        if (payload.Length > 0) o.AddRange(DelimField(4, payload));
        return o.ToArray();
    }

    internal static List<byte[]> Split(byte[] data) =>
        Split(data, BitConverter.ToInt64(RandomNumberGenerator.GetBytes(8)));

    internal static List<byte[]> Split(byte[] data, long id)
    {
        var outList = new List<byte[]>();
        if (data.Length == 0) { outList.Add(NoiseFrame(id, 0, 1, data)); return outList; }
        int total = (data.Length + MaxChunkPayload - 1) / MaxChunkPayload;
        if (total > MaxTotalChunks) throw new NoiseException("payload too large " + data.Length);
        for (int i = 0; i < total; i++)
        {
            int from = i * MaxChunkPayload;
            int len = Math.Min((i + 1) * MaxChunkPayload, data.Length) - from;
            outList.Add(NoiseFrame(id, i, total, data.AsSpan(from, len).ToArray()));
        }
        return outList;
    }

    internal sealed class FrameDecoder
    {
        private sealed class Asm
        {
            public Dictionary<long, byte[]> Chunks = new();
            public long Total;
            public int Bytes;
            public long At;
        }

        private readonly Dictionary<long, Asm> _pending = new();
        private bool _poisoned;

        public byte[]? Decode(byte[] frameBytes)
        {
            if (_poisoned) throw new NoiseException("poisoned");
            try
            {
                var r = new Reader(frameBytes);
                long id = 0, idx = 0, total = 1;
                byte[] payload = Array.Empty<byte>();
                while (r.More())
                {
                    (int f, int w) = r.Key();
                    switch (f)
                    {
                        case 1: id = r.Varint(); break;
                        case 2:
                            idx = r.Varint();
                            if (idx < 0 || idx > 0xFFFFFFFFL) throw new NoiseException("idx range");
                            break;
                        case 3:
                            total = r.Varint();
                            if (total < 0 || total > 0xFFFFFFFFL) throw new NoiseException("total range");
                            break;
                        case 4: payload = r.Delim(); break;
                        default: r.Skip(w); break;
                    }
                }
                if (total < 1 || total > MaxTotalChunks)
                    throw new NoiseException("invalid totalChunks " + total);
                if (idx >= total) throw new NoiseException("chunkIndex out of range");
                if (payload.Length > MaxChunkPayload) throw new NoiseException("payload too large");
                long now = DateTimeOffset.UtcNow.ToUnixTimeMilliseconds();
                foreach (long stale in _pending.Where(kv => now - kv.Value.At > 60000)
                             .Select(kv => kv.Key).ToList())
                    _pending.Remove(stale);
                if (!_pending.TryGetValue(id, out Asm? a))
                {
                    if (_pending.Count >= MaxPending)
                        throw new NoiseException("too many pending assemblies");
                    a = new Asm { Total = total, At = now };
                }
                if (a.Total != total)
                {
                    _pending.Remove(id);
                    throw new NoiseException("inconsistent totalChunks");
                }
                if (a.Chunks.ContainsKey(idx))
                {
                    _pending.Remove(id);
                    throw new NoiseException("duplicate chunkIndex");
                }
                a.Bytes += payload.Length;
                if (a.Bytes > MaxAssembly)
                {
                    _pending.Remove(id);
                    throw new NoiseException("assembly too large");
                }
                a.Chunks[idx] = payload;
                if (a.Chunks.Count < a.Total) { _pending[id] = a; return null; }
                _pending.Remove(id);
                var o = new List<byte>();
                for (long i = 0; i < a.Total; i++)
                    if (a.Chunks.TryGetValue(i, out byte[]? c)) o.AddRange(c);
                return o.ToArray();
            }
            catch (NoiseException) { _poisoned = true; throw; }
        }
    }

    // ---- Noise XX ----
    internal sealed class CipherState
    {
        internal const long MaxNonce = (1L << 53) - 1;
        private byte[]? _key;
        private long _nonce;
        private bool _poisoned;

        public void InitializeKey(byte[] k)
        {
            if (_poisoned) throw new NoiseException("poisoned");
            if (k.Length != 32) throw new NoiseException("AES-GCM key must be 32 bytes");
            _key = (byte[])k.Clone();
            _nonce = 0;
        }

        internal static byte[] NonceIV(long n)   // 4 zero bytes || big-endian u64
        {
            byte[] iv = new byte[12];
            for (int i = 0; i < 8; i++) iv[11 - i] = (byte)(n >>> (8 * i));
            return iv;
        }

        private long Next()
        {
            if (_nonce >= MaxNonce) { _poisoned = true; throw new NoiseException("nonce exhausted"); }
            return _nonce++;
        }

        public byte[] Encrypt(byte[] ad, byte[] pt)
        {
            if (_poisoned) throw new NoiseException("poisoned");
            if (_key == null) return pt;
            try { return NoiseCrypto.AesGcmEncrypt(_key, NonceIV(Next()), ad, pt); }
            catch (NoiseException) { throw; }
            catch (Exception) { _poisoned = true; throw new NoiseException("encrypt failed"); }
        }

        public byte[] Decrypt(byte[] ad, byte[] ct)
        {
            if (_poisoned) throw new NoiseException("poisoned");
            if (_key == null) return ct;
            if (ct.Length < 16) { _poisoned = true; throw new NoiseException("ciphertext shorter than tag"); }
            try { return NoiseCrypto.AesGcmDecrypt(_key, NonceIV(Next()), ad, ct); }
            catch (NoiseException) { throw; }
            catch (Exception) { _poisoned = true; throw new NoiseException("decrypt failed"); }
        }
    }

    internal const string ProtocolName = "Noise_XX_25519_AESGCM_SHA256";

    private static readonly string[] LowOrder =
    {
        "0000000000000000000000000000000000000000000000000000000000000000",
        "0100000000000000000000000000000000000000000000000000000000000000",
        "e0eb7a7c3b41b8ae1656e3faf19fc46ada098deb9c32b1fd866205165f49b800",
        "5f9c95bca3508c24b1d0b1559c83ef5b04445cc4581c8e86d8224eddd09f1157",
        "ecffffffffffffffffffffffffffffffffffffffffffffffffffffffffffff7f",
        "edffffffffffffffffffffffffffffffffffffffffffffffffffffffffffff7f",
        "eeffffffffffffffffffffffffffffffffffffffffffffffffffffffffffff7f",
    };

    internal static byte[] Dh(byte[] priv, byte[] pub)
    {
        if (pub.Length != 32) throw new NoiseException("x25519 invalid public key length");
        foreach (string h in LowOrder)
            if (NoiseCrypto.ConstantTimeEqual(Convert.FromHexString(h), pub))
                throw new NoiseException("x25519 low-order");
        byte[] raw = X25519.Agree(priv, pub);
        if (NoiseCrypto.ConstantTimeEqual(raw, new byte[32]))
            throw new NoiseException("x25519 all-zeros");
        return raw;
    }

    internal sealed class Symmetric
    {
        private byte[] _ck = new byte[32], _h = new byte[32];
        private CipherState _cipher = new();

        public void Initialize()
        {
            byte[] name = NoiseCrypto.Utf8(ProtocolName);   // 28 bytes, zero-padded to 32
            _h = new byte[32];
            Array.Copy(name, _h, name.Length);
            _ck = (byte[])_h.Clone();
            MixHash(Array.Empty<byte>());                    // empty prologue
        }

        public void MixHash(byte[] d) => _h = NoiseCrypto.Sha256(_h, d);

        public void MixKey(byte[] ikm)
        {
            byte[][] o = NoiseCrypto.Hkdf2(_ck, ikm);
            _ck = o[0];
            _cipher = new CipherState();
            _cipher.InitializeKey(o[1]);
        }

        public byte[] EncryptAndHash(byte[] pt)
        {
            byte[] ct = _cipher.Encrypt(_h, pt);
            MixHash(ct);
            return ct;
        }

        public byte[] DecryptAndHash(byte[] ct)
        {
            byte[] pt = _cipher.Decrypt(_h, ct);
            MixHash(ct);
            return pt;
        }

        public CipherState[] Split()
        {
            byte[][] o = NoiseCrypto.Hkdf2(_ck, Array.Empty<byte>());
            _ck = new byte[32]; _h = new byte[32];
            var a = new CipherState(); a.InitializeKey(o[0]);
            var b = new CipherState(); b.InitializeKey(o[1]);
            return new[] { a, b };
        }

        public byte[] Hash => (byte[])_h.Clone();
    }

    /// <summary>Initiator. Static key is generated fresh in message 3, exactly as upstream.</summary>
    public sealed class Initiator
    {
        private readonly Symmetric _ss = new();
        private byte[]? _e, _s, _re, _rs;
        private int _phase; // 0 created 1 init 2 m1 3 m2 4 m3 5 split 6 dead

        public void Initialize()
        {
            if (_phase != 0) throw new NoiseException("wrong phase");
            _ss.Initialize();
            _phase = 1;
        }

        public byte[] WriteMessage1()
        {
            if (_phase != 1) throw new NoiseException("wrong phase");
            try
            {
                _e = X25519.GeneratePrivateKey();
                byte[] pub = X25519.PublicKey(_e);
                _ss.MixHash(pub);
                _ss.EncryptAndHash(Array.Empty<byte>());
                _phase = 2;
                return pub;
            }
            catch (NoiseException) { _phase = 6; throw; }
        }

        public byte[] ReadMessage2(byte[] msg)
        {
            if (_phase != 2) throw new NoiseException("wrong phase");
            if (msg.Length < 32 + 48 + 16)
            {
                _phase = 6;
                throw new NoiseException("message 2 too short " + msg.Length);
            }
            try
            {
                _re = msg.AsSpan(0, 32).ToArray();
                _ss.MixHash(_re);
                _ss.MixKey(Dh(_e!, _re));                                   // ee
                _rs = _ss.DecryptAndHash(msg.AsSpan(32, 48).ToArray());
                _ss.MixKey(Dh(_e!, _rs));                                   // es
                byte[] payload = _ss.DecryptAndHash(msg.AsSpan(80).ToArray());
                _phase = 3;
                return payload;
            }
            catch (NoiseException) { _phase = 6; throw; }
        }

        public byte[] WriteMessage3()
        {
            if (_phase != 3) throw new NoiseException("wrong phase");
            try
            {
                _s = X25519.GeneratePrivateKey();
                byte[] encS = _ss.EncryptAndHash(X25519.PublicKey(_s));
                _ss.MixKey(Dh(_s, _re!));                                   // se
                byte[] encP = _ss.EncryptAndHash(Array.Empty<byte>());
                _phase = 4;
                return NoiseCrypto.Concat(encS, encP);
            }
            catch (NoiseException) { _phase = 6; throw; }
        }

        public Transport Split()
        {
            if (_phase != 4) throw new NoiseException("wrong phase");
            _phase = 5;
            _e = _s = _re = _rs = null;
            CipherState[] c = _ss.Split();
            return new Transport(c[0], c[1]);
        }

        public byte[] HandshakeHash() => _ss.Hash;
    }

    /// <summary>Test responder only (upstream keeps one for the same reason).</summary>
    public sealed class Responder
    {
        private readonly Symmetric _ss = new();
        private readonly byte[] _payload;
        private byte[]? _e, _s, _re;
        private int _phase;

        public Responder(byte[]? payload) => _payload = payload ?? Array.Empty<byte>();

        public void Initialize()
        {
            if (_phase != 0) throw new NoiseException("wrong phase");
            _ss.Initialize();
            _phase = 1;
        }

        public byte[] ReadMessage1AndWriteMessage2(byte[] m1)
        {
            if (_phase != 1 || m1.Length < 32) { _phase = 6; throw new NoiseException("msg1"); }
            _re = m1.AsSpan(0, 32).ToArray();
            _ss.MixHash(_re);
            _ss.DecryptAndHash(m1.AsSpan(32).ToArray());
            _e = X25519.GeneratePrivateKey();
            byte[] ePub = X25519.PublicKey(_e);
            _ss.MixHash(ePub);
            _ss.MixKey(Dh(_e, _re));
            _s = X25519.GeneratePrivateKey();
            byte[] encS = _ss.EncryptAndHash(X25519.PublicKey(_s));
            _ss.MixKey(Dh(_s, _re));
            _phase = 2;
            return NoiseCrypto.Concat(ePub, encS, _ss.EncryptAndHash(_payload));
        }

        public void ReadMessage3(byte[] m3)
        {
            if (_phase != 2 || m3.Length < 64) { _phase = 6; throw new NoiseException("msg3"); }
            byte[] rs = _ss.DecryptAndHash(m3.AsSpan(0, 48).ToArray());
            _ss.MixKey(Dh(_e!, rs));
            _ss.DecryptAndHash(m3.AsSpan(48).ToArray());
            _phase = 3;
        }

        /// <summary>send/recv swapped relative to the initiator. Test helper: raw cipher pair.</summary>
        internal CipherState[] SplitCiphers()
        {
            if (_phase != 3) throw new NoiseException("wrong phase");
            _phase = 5;
            CipherState[] c = _ss.Split();
            _e = _s = _re = null;
            return new[] { c[1], c[0] };
        }

        public byte[] HandshakeHash() => _ss.Hash;
    }

    public sealed class Sent
    {
        public long StreamId;
        public List<byte[]> Frames = new();
    }

    public sealed class Transport
    {
        private readonly CipherState _send, _recv;
        private readonly FrameDecoder _decoder = new();
        private readonly object _sendLock = new();
        private long _nextStreamId = 1;
        private bool _dead;

        internal Transport(CipherState s, CipherState r) { _send = s; _recv = r; }

        // Sending is called from several threads (control results, uploads); the cipher
        // nonce and stream id must advance atomically, so all sends lock here.
        public Sent HttpRequest(string m, string p, byte[]? body, int svc, List<Header>? hs)
        {
            lock (_sendLock) return Request(m, p, body ?? Array.Empty<byte>(), svc, hs, true);
        }

        public Sent StartStream(string m, string p, int svc, List<Header>? hs)
        {
            lock (_sendLock) return Request(m, p, Array.Empty<byte>(), svc, hs, false);
        }

        private Sent Request(string m, string p, byte[] body, int svc, List<Header>? hs, bool end)
        {
            if (_dead) throw new NoiseException("poisoned");
            try
            {
                var f = new Frame
                {
                    StreamId = _nextStreamId++,
                    Kind = "request",
                    Verb = m,
                    Path = p,
                    Body = body,
                    EndBody = end,
                };
                if (hs != null) f.Headers = hs;
                var s = new Sent { StreamId = f.StreamId };
                s.Frames = EncryptRequest(svc, f);
                return s;
            }
            catch (NoiseException) { _dead = true; throw; }
        }

        public List<byte[]> BodyChunk(long sid, byte[] data, int svc, bool end)
        {
            lock (_sendLock)
            {
                if (_dead) throw new NoiseException("poisoned");
                try
                {
                    var f = new Frame
                    {
                        StreamId = sid,
                        Kind = "bodyChunk",
                        Body = data,
                        EndBody = end,
                    };
                    return EncryptRequest(svc, f);
                }
                catch (NoiseException) { _dead = true; throw; }
            }
        }

        public List<byte[]> Reset(long sid, int svc, int code, string reason)
        {
            lock (_sendLock)
            {
                if (_dead) throw new NoiseException("poisoned");
                try
                {
                    var f = new Frame
                    {
                        StreamId = sid,
                        Kind = "reset",
                        ResetCode = code,
                        Reason = reason,
                    };
                    return EncryptRequest(svc, f);
                }
                catch (NoiseException) { _dead = true; throw; }
            }
        }

        private List<byte[]> EncryptRequest(int svc, Frame f)
        {
            var outList = new List<byte[]>();
            foreach (byte[] p in Split(ServiceRequest(svc, f.Encode())))
                outList.Add(_send.Encrypt(Array.Empty<byte>(), p));
            return outList;
        }

        /// <summary>Null while a multi-chunk message is still assembling.</summary>
        public Frame? DecryptFrame(byte[] ct)
        {
            if (_dead) throw new NoiseException("poisoned");
            try
            {
                byte[] plain = _recv.Decrypt(Array.Empty<byte>(), ct);
                byte[]? whole = _decoder.Decode(plain);
                if (whole == null) return null;
                byte[] payload = DecodeServiceResponse(whole);
                if (payload.Length == 0) throw new NoiseException("empty ServiceResponse");
                Frame f = Frame.Decode(payload);
                if (f.Kind == "request")
                    throw new NoiseException("unexpected request frame from server");
                return f;
            }
            catch (NoiseException) { _dead = true; throw; }
        }

        /// <summary>
        /// Test/server-side mirror of DecryptFrame for request frames: decrypts with the
        /// receive cipher and returns the request frame. Only the test responder uses it.
        /// </summary>
        internal Frame? DecryptRequestFrame(byte[] ct)
        {
            byte[] plain = _recv.Decrypt(Array.Empty<byte>(), ct);
            byte[]? whole = _decoder.Decode(plain);
            if (whole == null) return null;
            // ServiceRequest envelope: field 1 = service, field 2 = payload.
            var r = new Reader(whole);
            byte[] payload = Array.Empty<byte>();
            while (r.More())
            {
                (int f, int w) = r.Key();
                if (f == 2) payload = r.Delim(); else r.Skip(w);
            }
            return Frame.Decode(payload);
        }

        /// <summary>Test/server-side: encrypt a response frame the initiator can decrypt.</summary>
        internal List<byte[]> EncryptResponseFrame(Frame f)
        {
            lock (_sendLock)
            {
                var outList = new List<byte[]>();
                byte[] envelope = f.Encode().Length == 0
                    ? Array.Empty<byte>()
                    : DelimField(1, f.Encode());
                foreach (byte[] p in Split(envelope))
                    outList.Add(_send.Encrypt(Array.Empty<byte>(), p));
                return outList;
            }
        }
    }

    // ---- /api/gadget/control: little-endian u32 length-prefixed JSON ----
    public const int MaxControl = 256 * 1024, MaxInbound = 4 * 1024 * 1024;

    public static byte[] EncodeControl(JsonObject o) =>
        EncodeControlRaw(NoiseCrypto.Utf8(JsonUtil.Stringify(o)));

    public static byte[] EncodeControlRaw(byte[] json)
    {
        byte[] outBytes = new byte[4 + json.Length];
        for (int i = 0; i < 4; i++) outBytes[i] = (byte)(json.Length >>> (8 * i));
        Array.Copy(json, 0, outBytes, 4, json.Length);
        return outBytes;
    }

    public sealed class ControlDecoder
    {
        private byte[] _buffer = Array.Empty<byte>();

        public List<JsonObject> Feed(byte[] data)
        {
            _buffer = NoiseCrypto.Concat(_buffer, data);
            var outList = new List<JsonObject>();
            while (_buffer.Length >= 4)
            {
                long len = (_buffer[0] & 0xFFL) | ((_buffer[1] & 0xFFL) << 8)
                    | ((_buffer[2] & 0xFFL) << 16) | ((_buffer[3] & 0xFFL) << 24);
                if (len > MaxInbound) throw new NoiseException("control message too large " + len);
                if (_buffer.Length < 4 + len) break;
                byte[] raw = _buffer.AsSpan(4, (int)len).ToArray();
                _buffer = _buffer.AsSpan(4 + (int)len).ToArray();
                if (raw.Length == 0) continue;
                try
                {
                    if (JsonNode.Parse(Encoding.UTF8.GetString(raw)) is JsonObject obj)
                        outList.Add(obj);
                }
                catch (Exception) { /* upstream try? — skip unparsable control payloads */ }
            }
            return outList;
        }
    }
}
