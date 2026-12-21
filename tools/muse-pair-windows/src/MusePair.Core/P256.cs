using System;
using System.Globalization;
using System.Numerics;

namespace MusePair.Core
{
    /// <summary>
    /// P-256 affine arithmetic for the ephemeral pairing ECDH, ported from
    /// the Android PairingSession.P256. Hand-rolled on BigInteger (rather
    /// than ECDiffieHellman) so the fixed-scalar upstream test vector runs
    /// through the same code as production. Not constant-time; the scalar
    /// lives for one pairing attempt. Points are validated on decode.
    /// A null point is the point at infinity.
    /// </summary>
    internal static class P256
    {
        internal static readonly BigInteger P = Hex("FFFFFFFF00000001000000000000000000000000FFFFFFFFFFFFFFFFFFFFFFFF");
        internal static readonly BigInteger A = P - 3;
        internal static readonly BigInteger B = Hex("5AC635D8AA3A93E7B3EBBD55769886BC651D06B0CC53B0F63BCE3C3E27D2604B");
        internal static readonly BigInteger N = Hex("FFFFFFFF00000000FFFFFFFFFFFFFFFFBCE6FAADA7179E84F3B9CAC2FC632551");
        internal static readonly BigInteger[] G =
        {
            Hex("6B17D1F2E12C4247F8BCE6E563A440F277037D812DEB33A0F4A13945D898C296"),
            Hex("4FE342E2FE1A7F9B8EE7EB4A7C0F9E162BCE33576B315ECECBB6406837BF51F5"),
        };

        private static BigInteger Hex(string hex)
        {
            // Leading zero: BigInteger hex parsing is two's-complement, so a
            // value starting with F would otherwise come back negative.
            return BigInteger.Parse("0" + hex, NumberStyles.HexNumber, CultureInfo.InvariantCulture);
        }

        /// <summary>Java BigInteger.mod: always in [0, m). C# % keeps the dividend's sign.</summary>
        internal static BigInteger Mod(BigInteger a, BigInteger m)
        {
            BigInteger r = a % m;
            return r.Sign < 0 ? r + m : r;
        }

        /// <summary>Modular inverse by the extended Euclidean algorithm (m prime here).</summary>
        internal static BigInteger ModInverse(BigInteger a, BigInteger m)
        {
            a = Mod(a, m);
            if (a.IsZero)
            {
                throw new Exception("not invertible");
            }
            BigInteger t = BigInteger.Zero;
            BigInteger newT = BigInteger.One;
            BigInteger r = m;
            BigInteger newR = a;
            while (!newR.IsZero)
            {
                BigInteger q = r / newR;
                BigInteger nextT = t - q * newT;
                t = newT;
                newT = nextT;
                BigInteger nextR = r - q * newR;
                r = newR;
                newR = nextR;
            }
            if (r > BigInteger.One)
            {
                throw new Exception("not invertible");
            }
            return t.Sign < 0 ? t + m : t;
        }

        internal static BigInteger RandomScalar()
        {
            while (true)
            {
                // Uniform over 256 bits, then rejected outside [1, N), as Java.
                var k = new BigInteger(CryptoHelpers.RandomBytes(32), isUnsigned: true, isBigEndian: true);
                if (k.Sign > 0 && k < N)
                {
                    return k;
                }
            }
        }

        internal static BigInteger[] Decode(byte[] x963)
        {
            var xBytes = new byte[32];
            var yBytes = new byte[32];
            Array.Copy(x963, 1, xBytes, 0, 32);
            Array.Copy(x963, 33, yBytes, 0, 32);
            var x = new BigInteger(xBytes, isUnsigned: true, isBigEndian: true);
            var y = new BigInteger(yBytes, isUnsigned: true, isBigEndian: true);
            if (x >= P || y >= P)
            {
                throw new Exception("point");
            }
            BigInteger left = Mod(y * y, P);
            BigInteger right = Mod(BigInteger.Pow(x, 3) + A * x + B, P);
            if (left != right)
            {
                throw new Exception("point not on curve");
            }
            return new BigInteger[] { x, y };
        }

        internal static byte[] Fixed32(BigInteger v)
        {
            byte[] b = v.ToByteArray(isUnsigned: true, isBigEndian: true);
            var output = new byte[32];
            int n = Math.Min(32, b.Length);
            Array.Copy(b, b.Length - n, output, 32 - n, n);
            return output;
        }

        internal static byte[] Encode(BigInteger[] p)
        {
            return CryptoHelpers.Concat(new byte[] { 4 }, Fixed32(p[0]), Fixed32(p[1]));
        }

        internal static BigInteger[]? Add(BigInteger[]? p, BigInteger[]? q)
        {
            if (p == null)
            {
                return q;
            }
            if (q == null)
            {
                return p;
            }
            BigInteger m;
            if (p[0] == q[0])
            {
                if (p[1] != q[1] || p[1].Sign == 0)
                {
                    return null;
                }
                m = Mod((3 * BigInteger.Pow(p[0], 2) + A) * ModInverse(p[1] << 1, P), P);
            }
            else
            {
                m = Mod((q[1] - p[1]) * ModInverse(Mod(q[0] - p[0], P), P), P);
            }
            BigInteger x = Mod(m * m - p[0] - q[0], P);
            BigInteger y = Mod(m * (p[0] - x) - p[1], P);
            return new BigInteger[] { x, y };
        }

        internal static BigInteger[]? Multiply(BigInteger k, BigInteger[] p)
        {
            BigInteger[]? r = null;
            BigInteger[]? cur = p;
            long bits = k.GetBitLength();
            for (int i = 0; i < bits; i++)
            {
                if (!((k >> i) & BigInteger.One).IsZero)
                {
                    r = Add(r, cur);
                }
                cur = Add(cur, cur);
            }
            return r;
        }
    }
}
