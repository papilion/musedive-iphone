package io.github.papilion.musedive.protocol;

import java.math.BigInteger;
import java.security.SecureRandom;
import java.util.Arrays;

/**
 * Pure-Java X25519 (RFC 7748 Montgomery ladder), because platform X25519 needs API 33
 * and this app supports API 30. BigInteger arithmetic is NOT constant-time: keys here are
 * ephemeral (a fresh Noise handshake per connection, static key also generated per
 * handshake exactly as upstream does), so the practical exposure is a local timing side
 * channel against a one-connection key. Documented rather than hidden.
 */
public final class X25519 {
    private static final BigInteger P = BigInteger.ONE.shiftLeft(255).subtract(BigInteger.valueOf(19));
    private static final BigInteger A24 = BigInteger.valueOf(121665); // (486662-2)/4
    private X25519() {}

    public static byte[] generatePrivateKey() {
        byte[] k = new byte[32];
        new SecureRandom().nextBytes(k);
        return k;
    }

    public static byte[] publicKey(byte[] priv) {
        byte[] base = new byte[32]; base[0] = 9;
        return agree(priv, base);
    }

    public static byte[] agree(byte[] priv, byte[] pub) {
        if (priv.length != 32 || pub.length != 32) throw new IllegalArgumentException("x25519 key length");
        byte[] k = priv.clone();
        k[0] &= 248; k[31] &= 63; k[31] |= 64;              // clamp, RFC 7748 decodeScalar25519
        BigInteger n = le(k);
        byte[] u = pub.clone(); u[31] &= 127;                // mask top bit of u-coordinate
        BigInteger x1 = le(u).mod(P);
        BigInteger x2 = BigInteger.ONE, z2 = BigInteger.ZERO, x3 = x1, z3 = BigInteger.ONE;
        int swap = 0;
        for (int t = 254; t >= 0; t--) {
            int kt = n.testBit(t) ? 1 : 0;
            swap ^= kt;
            if (swap == 1) { BigInteger s = x2; x2 = x3; x3 = s; s = z2; z2 = z3; z3 = s; }
            swap = kt;
            BigInteger a = x2.add(z2).mod(P), aa = a.multiply(a).mod(P);
            BigInteger b = x2.subtract(z2).mod(P), bb = b.multiply(b).mod(P);
            BigInteger e = aa.subtract(bb).mod(P);
            BigInteger c = x3.add(z3).mod(P), d = x3.subtract(z3).mod(P);
            BigInteger da = d.multiply(a).mod(P), cb = c.multiply(b).mod(P);
            x3 = da.add(cb).mod(P); x3 = x3.multiply(x3).mod(P);
            BigInteger diff = da.subtract(cb).mod(P);
            z3 = x1.multiply(diff.multiply(diff).mod(P)).mod(P);
            x2 = aa.multiply(bb).mod(P);
            z2 = e.multiply(aa.add(A24.multiply(e))).mod(P);
        }
        if (swap == 1) { BigInteger s = x2; x2 = x3; x3 = s; s = z2; z2 = z3; z3 = s; }
        BigInteger r = x2.multiply(z2.modPow(P.subtract(BigInteger.TWO), P)).mod(P);
        byte[] out = new byte[32];
        byte[] be = r.toByteArray();
        for (int i = 0; i < be.length && i < 32; i++) {
            int src = be.length - 1 - i;
            if (src >= 0) out[i] = be[src];
        }
        return out;
    }

    private static BigInteger le(byte[] a) {
        byte[] be = new byte[a.length + 1];
        for (int i = 0; i < a.length; i++) be[a.length - i] = a[i];
        return new BigInteger(be);
    }
    static boolean allZero(byte[] a) { return Arrays.equals(a, new byte[a.length]); }
}
