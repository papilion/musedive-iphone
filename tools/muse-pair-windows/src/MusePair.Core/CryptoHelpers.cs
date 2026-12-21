using System;
using System.Security.Cryptography;
using System.Text;
using System.Text.Json.Nodes;

namespace MusePair.Core
{
    /// <summary>
    /// AES-256-GCM / SHA-256 / HMAC / HKDF helpers, byte-for-byte the Android
    /// Crypto. HKDF is written out (RFC 5869 over HMAC-SHA256) rather than
    /// delegated, so the test vector pins exactly this code.
    /// </summary>
    internal static class CryptoHelpers
    {
        internal static byte[] Sha256(params byte[][] parts)
        {
            using (IncrementalHash d = IncrementalHash.CreateHash(HashAlgorithmName.SHA256))
            {
                foreach (byte[] p in parts)
                {
                    d.AppendData(p);
                }
                return d.GetHashAndReset();
            }
        }

        internal static byte[] Hmac(byte[] key, byte[] data)
        {
            // Java's SecretKeySpec rejects an empty key, so the Android code
            // substitutes 32 zero bytes; HMAC treats the two identically.
            return HMACSHA256.HashData(key.Length == 0 ? new byte[32] : key, data);
        }

        /// <summary>RFC 5869 HKDF-SHA256 (extract + expand), as CryptoKit HKDF.deriveKey.</summary>
        internal static byte[] Hkdf(byte[] ikm, byte[]? salt, byte[] info, int length)
        {
            return HkdfExpand(Hmac(salt == null || salt.Length == 0 ? new byte[32] : salt, ikm), info, length);
        }

        internal static byte[] HkdfExpand(byte[] prk, byte[] info, int length)
        {
            var output = new byte[length];
            byte[] t = new byte[0];
            int done = 0;
            int counter = 1;
            while (done < length)
            {
                var input = new byte[t.Length + info.Length + 1];
                Array.Copy(t, 0, input, 0, t.Length);
                Array.Copy(info, 0, input, t.Length, info.Length);
                input[input.Length - 1] = (byte)counter;
                counter++;
                t = Hmac(prk, input);
                int n = Math.Min(t.Length, length - done);
                Array.Copy(t, 0, output, done, n);
                done += n;
            }
            return output;
        }

        /// <summary>Returns ciphertext || 16-byte tag, the layout javax GCM produces.</summary>
        internal static byte[] AesGcmEncrypt(byte[] key, byte[] nonce12, byte[] aad, byte[] plain)
        {
            var ciphertext = new byte[plain.Length];
            var tag = new byte[16];
            using (var gcm = new AesGcm(key, 16))
            {
                gcm.Encrypt(nonce12, plain, ciphertext, tag, aad);
            }
            var sealedBytes = new byte[ciphertext.Length + tag.Length];
            Array.Copy(ciphertext, 0, sealedBytes, 0, ciphertext.Length);
            Array.Copy(tag, 0, sealedBytes, ciphertext.Length, tag.Length);
            return sealedBytes;
        }

        /// <summary>Takes ciphertext || 16-byte tag. Throws CryptographicException on a bad tag.</summary>
        internal static byte[] AesGcmDecrypt(byte[] key, byte[] nonce12, byte[] aad, byte[] ctAndTag)
        {
            if (ctAndTag.Length < 16)
            {
                throw new CryptographicException("ciphertext shorter than the GCM tag");
            }
            int ctLength = ctAndTag.Length - 16;
            var ciphertext = new byte[ctLength];
            var tag = new byte[16];
            Array.Copy(ctAndTag, 0, ciphertext, 0, ctLength);
            Array.Copy(ctAndTag, ctLength, tag, 0, 16);
            var plain = new byte[ctLength];
            using (var gcm = new AesGcm(key, 16))
            {
                gcm.Decrypt(nonce12, ciphertext, tag, plain, aad);
            }
            return plain;
        }

        internal static byte[] RandomBytes(int n)
        {
            return RandomNumberGenerator.GetBytes(n);
        }

        internal static byte[] Utf8(string s)
        {
            return Encoding.UTF8.GetBytes(s);
        }

        internal static string Base64Url(byte[] d)
        {
            return Convert.ToBase64String(d).TrimEnd('=').Replace('+', '-').Replace('/', '_');
        }

        internal static byte[] Base64UrlDecode(JsonNode? v, int maxChars = 4096)
        {
            return Base64UrlDecode(JsonUtil.AsString(v), maxChars);
        }

        /// <summary>Upstream MuseBase64URL.decode: strict alphabet, length and padding rules.</summary>
        internal static byte[] Base64UrlDecode(string? s, int maxChars = 4096)
        {
            if (string.IsNullOrEmpty(s) || s.Length > maxChars || s.Length % 4 == 1)
            {
                throw new Exception("error_pairing_invalid_hello");
            }
            foreach (char c in s)
            {
                bool ok = (c >= 'A' && c <= 'Z') || (c >= 'a' && c <= 'z')
                    || (c >= '0' && c <= '9') || c == '_' || c == '-';
                if (!ok)
                {
                    throw new Exception("error_pairing_invalid_hello");
                }
            }
            string padded = s.Replace('-', '+').Replace('_', '/');
            int remainder = padded.Length % 4;
            if (remainder != 0)
            {
                padded = padded + new string('=', 4 - remainder);
            }
            try
            {
                return Convert.FromBase64String(padded);
            }
            catch (FormatException)
            {
                throw new Exception("error_pairing_invalid_hello");
            }
        }

        internal static byte[] Concat(params byte[][] parts)
        {
            int total = 0;
            foreach (byte[] p in parts)
            {
                total += p.Length;
            }
            var output = new byte[total];
            int at = 0;
            foreach (byte[] p in parts)
            {
                Array.Copy(p, 0, output, at, p.Length);
                at += p.Length;
            }
            return output;
        }
    }
}
