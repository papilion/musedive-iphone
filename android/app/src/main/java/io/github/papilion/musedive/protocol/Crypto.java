package io.github.papilion.musedive.protocol;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.Arrays;
import java.util.Base64;
import javax.crypto.Cipher;
import javax.crypto.Mac;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;

/** AES-256-GCM / SHA-256 / HMAC / HKDF helpers. Upstream Noise is AESGCM, not ChaChaPoly
 *  (Noise_XX_25519_AESGCM_SHA256), and pairing records are AES-GCM too. */
public final class Crypto {
    private Crypto() {}
    public static byte[] sha256(byte[]... parts) {
        try { MessageDigest d = MessageDigest.getInstance("SHA-256");
            for (byte[] p : parts) d.update(p); return d.digest();
        } catch (Exception e) { throw new IllegalStateException(e); }
    }
    public static byte[] hmac(byte[] key, byte[] data) {
        try { Mac m = Mac.getInstance("HmacSHA256");
            m.init(new SecretKeySpec(key.length == 0 ? new byte[32] : key, "HmacSHA256"));
            return m.doFinal(data);
        } catch (Exception e) { throw new IllegalStateException(e); }
    }
    /** Noise HKDF(chaining_key, ikm, 2 outputs). */
    public static byte[][] hkdf2(byte[] ck, byte[] ikm) {
        byte[] temp = hmac(ck, ikm);
        byte[] o1 = hmac(temp, new byte[]{1});
        byte[] in = Arrays.copyOf(o1, 33); in[32] = 2;
        return new byte[][]{o1, hmac(temp, in)};
    }
    /** RFC 5869 HKDF-SHA256 (extract+expand), as CryptoKit HKDF.deriveKey. */
    public static byte[] hkdf(byte[] ikm, byte[] salt, byte[] info, int len) {
        return hkdfExpand(hmac(salt == null || salt.length == 0 ? new byte[32] : salt, ikm), info, len);
    }
    public static byte[] hkdfExpand(byte[] prk, byte[] info, int len) {
        byte[] out = new byte[len]; byte[] t = new byte[0]; int done = 0, c = 1;
        while (done < len) {
            byte[] in = new byte[t.length + info.length + 1];
            System.arraycopy(t, 0, in, 0, t.length);
            System.arraycopy(info, 0, in, t.length, info.length);
            in[in.length - 1] = (byte) c++;
            t = hmac(prk, in);
            int n = Math.min(t.length, len - done);
            System.arraycopy(t, 0, out, done, n); done += n;
        }
        return out;
    }
    /** Returns ciphertext||16-byte tag (javax GCM already appends the tag). */
    public static byte[] aesGcmEncrypt(byte[] key, byte[] nonce12, byte[] aad, byte[] plain) throws Exception {
        Cipher c = Cipher.getInstance("AES/GCM/NoPadding");
        c.init(Cipher.ENCRYPT_MODE, new SecretKeySpec(key, "AES"), new GCMParameterSpec(128, nonce12));
        if (aad != null && aad.length > 0) c.updateAAD(aad);
        return c.doFinal(plain);
    }
    public static byte[] aesGcmDecrypt(byte[] key, byte[] nonce12, byte[] aad, byte[] ctAndTag) throws Exception {
        Cipher c = Cipher.getInstance("AES/GCM/NoPadding");
        c.init(Cipher.DECRYPT_MODE, new SecretKeySpec(key, "AES"), new GCMParameterSpec(128, nonce12));
        if (aad != null && aad.length > 0) c.updateAAD(aad);
        return c.doFinal(ctAndTag);
    }
    public static byte[] randomBytes(int n) { byte[] b = new byte[n]; new SecureRandom().nextBytes(b); return b; }
    public static byte[] utf8(String s) { return s.getBytes(StandardCharsets.UTF_8); }

    public static String base64Url(byte[] d) { return Base64.getUrlEncoder().withoutPadding().encodeToString(d); }
    /** Upstream MuseBase64URL.decode: strict alphabet, length and padding rules. */
    public static byte[] base64UrlDecode(Object v, int maxChars) throws Exception {
        if (!(v instanceof String)) throw new Exception("error_pairing_invalid_hello");
        String s = (String) v;
        if (s.isEmpty() || s.length() > maxChars || s.length() % 4 == 1
                || !s.matches("[A-Za-z0-9_-]+")) throw new Exception("error_pairing_invalid_hello");
        try { return Base64.getUrlDecoder().decode(s); }
        catch (Exception e) { throw new Exception("error_pairing_invalid_hello"); }
    }
    public static byte[] base64UrlDecode(Object v) throws Exception { return base64UrlDecode(v, 4096); }
}
