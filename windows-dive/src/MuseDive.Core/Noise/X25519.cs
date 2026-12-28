using System.Numerics;
using System.Security.Cryptography;

namespace MuseDive.Core;

/// <summary>
/// Pure C# X25519 (RFC 7748 Montgomery ladder), port of Android protocol/X25519.java.
/// BigInteger arithmetic is NOT constant-time: keys here are ephemeral (a fresh Noise
/// handshake per connection, static key also generated per handshake exactly as
/// upstream does), so the practical exposure is a local timing side channel against
/// a one-connection key. Documented rather than hidden. (.NET 8 BCL has no public
/// X25519; adding a NuGet package for it would break the zero-package rule.)
/// </summary>
public static class X25519
{
    private static readonly BigInteger P = (BigInteger.One << 255) - 19;
    private static readonly BigInteger A24 = new(121665); // (486662-2)/4

    public static byte[] GeneratePrivateKey() => RandomNumberGenerator.GetBytes(32);

    public static byte[] PublicKey(byte[] priv)
    {
        byte[] basePoint = new byte[32];
        basePoint[0] = 9;
        return Agree(priv, basePoint);
    }

    public static byte[] Agree(byte[] priv, byte[] pub)
    {
        if (priv.Length != 32 || pub.Length != 32)
            throw new ArgumentException("x25519 key length");
        byte[] k = (byte[])priv.Clone();
        k[0] &= 248; k[31] &= 63; k[31] |= 64;              // clamp, RFC 7748
        BigInteger n = Le(k);
        byte[] u = (byte[])pub.Clone(); u[31] &= 127;        // mask top bit of u
        BigInteger x1 = Le(u) % P;
        BigInteger x2 = BigInteger.One, z2 = BigInteger.Zero, x3 = x1, z3 = BigInteger.One;
        int swap = 0;
        for (int t = 254; t >= 0; t--)
        {
            int kt = ((n >> t) & BigInteger.One) == BigInteger.One ? 1 : 0;
            swap ^= kt;
            if (swap == 1) { (x2, x3) = (x3, x2); (z2, z3) = (z3, z2); }
            swap = kt;
            BigInteger a = Mod(x2 + z2), aa = Mod(a * a);
            BigInteger b = Mod(x2 - z2), bb = Mod(b * b);
            BigInteger e = Mod(aa - bb);
            BigInteger c = Mod(x3 + z3), d = Mod(x3 - z3);
            BigInteger da = Mod(d * a), cb = Mod(c * b);
            x3 = Mod(da + cb); x3 = Mod(x3 * x3);
            BigInteger diff = Mod(da - cb);
            z3 = Mod(x1 * Mod(diff * diff));
            x2 = Mod(aa * bb);
            z2 = Mod(e * Mod(aa + A24 * e));
        }
        if (swap == 1) { (x2, x3) = (x3, x2); (z2, z3) = (z3, z2); }
        BigInteger r = Mod(x2 * BigInteger.ModPow(z2, P - 2, P));
        byte[] outBytes = new byte[32];
        byte[] be = r.ToByteArray(isUnsigned: true, isBigEndian: true);
        for (int i = 0; i < be.Length && i < 32; i++)
            outBytes[i] = be[be.Length - 1 - i];
        return outBytes;
    }

    private static BigInteger Mod(BigInteger v)
    {
        BigInteger r = v % P;
        return r.Sign < 0 ? r + P : r;
    }

    private static BigInteger Le(byte[] a) =>
        new(a, isUnsigned: true, isBigEndian: false);
}
