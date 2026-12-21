package io.github.papilion.musedive.protocol;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/** BLE chunk framing, upstream MuseBLEFraming/MuseBLEChunkAssembler: 0xFE, index, total. */
public final class BleFraming {
    public static final int CHUNK_MAGIC = 0xFE, HEADER = 3, MAX_PACKET = 160,
            MAX_CHUNKS = 255, MAX_MESSAGE = 8192;
    private BleFraming() {}

    public static List<byte[]> encodeChunks(byte[] data, int mtu) throws Exception {
        int notifyMax = Math.min(mtu > 3 ? mtu - 3 : 20, MAX_PACKET);
        int usable = Math.max(1, notifyMax - HEADER);
        List<byte[]> out = new ArrayList<>();
        if (data.length == 0) { out.add(new byte[]{(byte) CHUNK_MAGIC, 0, 1}); return out; }
        int total = (data.length + usable - 1) / usable;
        if (total > MAX_CHUNKS) throw new Exception("error_payload_too_large");
        for (int i = 0; i < total; i++) {
            byte[] part = Arrays.copyOfRange(data, i * usable, Math.min((i + 1) * usable, data.length));
            byte[] p = new byte[HEADER + part.length];
            p[0] = (byte) CHUNK_MAGIC; p[1] = (byte) i; p[2] = (byte) total;
            System.arraycopy(part, 0, p, HEADER, part.length);
            out.add(p);
        }
        return out;
    }

    public static final class Assembler {
        private final int maxBytes; private byte[] buf = new byte[0]; private int total, next;
        public Assembler() { this(MAX_MESSAGE); }
        public Assembler(int maxBytes) { this.maxBytes = maxBytes; }
        public void reset() { buf = new byte[0]; total = 0; next = 0; }
        /** Complete message, the packet itself if unframed, or null while assembling/invalid. */
        public byte[] feed(byte[] packet) {
            if (packet.length < HEADER || (packet[0] & 0xFF) != CHUNK_MAGIC) return packet;
            int index = packet[1] & 0xFF, tot = packet[2] & 0xFF;
            byte[] frag = Arrays.copyOfRange(packet, HEADER, packet.length);
            if (tot == 0) { reset(); return null; }
            if (index == 0 || tot != total) { reset(); total = tot; }
            if (index != next || index >= total) { reset(); return null; }
            if (buf.length + frag.length > maxBytes) { reset(); return null; }
            byte[] n = Arrays.copyOf(buf, buf.length + frag.length);
            System.arraycopy(frag, 0, n, buf.length, frag.length); buf = n;
            next = index + 1;
            if (next < total) return null;
            byte[] msg = buf; reset(); return msg;
        }
    }
}
