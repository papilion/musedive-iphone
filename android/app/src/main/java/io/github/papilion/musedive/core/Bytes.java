package io.github.papilion.musedive.core;
import java.io.ByteArrayOutputStream;
import java.util.Arrays;
public final class Bytes {
    private Bytes() {}
    public static byte[] concat(byte[]... parts) {
        ByteArrayOutputStream o = new ByteArrayOutputStream();
        for (byte[] p : parts) if (p != null) o.write(p, 0, p.length);
        return o.toByteArray();
    }
    public static byte[] slice(byte[] a, int from, int to) { return Arrays.copyOfRange(a, from, to); }
    public static boolean constantTimeEqual(byte[] a, byte[] b) {
        if (a.length != b.length) return false;
        int d = 0; for (int i = 0; i < a.length; i++) d |= a[i] ^ b[i];
        return d == 0;
    }
    public static String hex(byte[] a) {
        StringBuilder b = new StringBuilder();
        for (byte x : a) b.append(String.format("%02x", x));
        return b.toString();
    }
    public static byte[] unhex(String s) {
        byte[] o = new byte[s.length() / 2];
        for (int i = 0; i < o.length; i++) o[i] = (byte) Integer.parseInt(s.substring(2*i, 2*i+2), 16);
        return o;
    }
}
