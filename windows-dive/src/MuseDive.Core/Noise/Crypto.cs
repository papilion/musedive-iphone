using System.Security.Cryptography;
using System.Text;

namespace MuseDive.Core;

/// <summary>
/// AES-256-GCM / SHA-256 / HMAC / HKDF helpers for Noise. Port of Android
/// protocol/Crypto.java (upstream Noise is AESGCM, not ChaChaPoly:
/// Noise_XX_25519_AESGCM_SHA256). BCL only.
/// </summary>
public static class NoiseCrypto
{
    public static byte[] Sha256(params byte[][] parts)
    {
        using var h = IncrementalHash.CreateHash(HashAlgorithmName.SHA256);
        foreach (byte[] p in parts) h.AppendData(p);
        return h.GetHashAndReset();
    }

    public static byte[] Hmac(byte[] key, byte[] data)
    {
        using var m = new HMACSHA256(key.Length == 0 ? new byte[32] : key);
        return m.ComputeHash(data);
    }

    /// <summary>Noise HKDF(chaining_key, ikm, 2 outputs).</summary>
    public static byte[][] Hkdf2(byte[] ck, byte[] ikm)
    {
        byte[] temp = Hmac(ck, ikm);
        byte[] o1 = Hmac(temp, new byte[] { 1 });
        byte[] input = new byte[33];
        Array.Copy(o1, input, 32);
        input[32] = 2;
        return new[] { o1, Hmac(temp, input) };
    }

    /// <returns>ciphertext || 16-byte tag, matching javax GCM output shape.</returns>
    public static byte[] AesGcmEncrypt(byte[] key, byte[] nonce12, byte[] aad, byte[] plain)
    {
        using var gcm = new AesGcm(key, 16);
        byte[] ct = new byte[plain.Length];
        byte[] tag = new byte[16];
        gcm.Encrypt(nonce12, plain, ct, tag, aad.Length == 0 ? null : aad);
        byte[] outBytes = new byte[ct.Length + 16];
        Array.Copy(ct, outBytes, ct.Length);
        Array.Copy(tag, 0, outBytes, ct.Length, 16);
        return outBytes;
    }

    public static byte[] AesGcmDecrypt(byte[] key, byte[] nonce12, byte[] aad, byte[] ctAndTag)
    {
        if (ctAndTag.Length < 16) throw new NoiseException("ciphertext shorter than tag");
        using var gcm = new AesGcm(key, 16);
        byte[] ct = ctAndTag.AsSpan(0, ctAndTag.Length - 16).ToArray();
        byte[] tag = ctAndTag.AsSpan(ctAndTag.Length - 16).ToArray();
        byte[] pt = new byte[ct.Length];
        gcm.Decrypt(nonce12, ct, tag, pt, aad.Length == 0 ? null : aad);
        return pt;
    }

    public static byte[] Utf8(string s) => Encoding.UTF8.GetBytes(s);

    public static bool ConstantTimeEqual(byte[] a, byte[] b) =>
        a.Length == b.Length && CryptographicOperations.FixedTimeEquals(a, b);

    public static byte[] Concat(params byte[][] parts)
    {
        int n = 0;
        foreach (byte[] p in parts) if (p != null) n += p.Length;
        byte[] outBytes = new byte[n];
        int at = 0;
        foreach (byte[] p in parts)
        {
            if (p == null) continue;
            Array.Copy(p, 0, outBytes, at, p.Length);
            at += p.Length;
        }
        return outBytes;
    }
}

public sealed class NoiseException : Exception
{
    public NoiseException(string message) : base(message) { }
}
