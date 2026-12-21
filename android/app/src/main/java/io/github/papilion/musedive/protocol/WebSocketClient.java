package io.github.papilion.musedive.protocol;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.Map;
import javax.net.ssl.SSLParameters;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.SSLSocketFactory;

/** Minimal RFC 6455 client over SSLSocket (no dependencies): binary messages, masked
 *  client frames, fragmented receive, ping/pong, close, 4 MiB message cap (upstream's
 *  maximumMessageSize). Text messages are skipped, as upstream receiveBinary does. */
public final class WebSocketClient {
    public static final class HttpStatus extends IOException {
        public final int status; HttpStatus(int s) { super("HTTP " + s); status = s; }
    }
    private static final int MAX_MESSAGE = 4 * 1024 * 1024;
    private SSLSocket socket; private InputStream in; private OutputStream out;
    private final SecureRandom random = new SecureRandom();
    private volatile boolean closed;

    public void connect(String host, String pathAndQuery, Map<String, String> headers) throws Exception {
        socket = (SSLSocket) SSLSocketFactory.getDefault().createSocket();
        SSLParameters p = socket.getSSLParameters();
        p.setEndpointIdentificationAlgorithm("HTTPS");   // hostname verification
        socket.setSSLParameters(p);
        socket.connect(new InetSocketAddress(host, 443), 20000);
        socket.setSoTimeout(90000);   // our 20 s pings should draw pongs; 90 s of silence = dead
        socket.setTcpNoDelay(true);
        socket.startHandshake();
        in = new BufferedInputStream(socket.getInputStream());
        out = socket.getOutputStream();
        byte[] nonce = new byte[16]; random.nextBytes(nonce);
        String key = Base64.getEncoder().encodeToString(nonce);
        StringBuilder q = new StringBuilder("GET " + pathAndQuery + " HTTP/1.1\r\nHost: " + host
                + "\r\nUpgrade: websocket\r\nConnection: Upgrade\r\nSec-WebSocket-Key: " + key
                + "\r\nSec-WebSocket-Version: 13\r\n");
        for (Map.Entry<String, String> h : headers.entrySet())
            q.append(h.getKey()).append(": ").append(h.getValue()).append("\r\n");
        out.write(q.append("\r\n").toString().getBytes(StandardCharsets.US_ASCII));
        out.flush();
        String statusLine = readLine();
        String accept = null; String line;
        while (!(line = readLine()).isEmpty())
            if (line.toLowerCase().startsWith("sec-websocket-accept:"))
                accept = line.substring(line.indexOf(':') + 1).trim();
        int status = 0;
        try { status = Integer.parseInt(statusLine.split(" ")[1]); } catch (Exception ignored) { }
        if (status != 101) { close(); throw new HttpStatus(status); }
        String want = Base64.getEncoder().encodeToString(MessageDigest.getInstance("SHA-1")
                .digest((key + "258EAFA5-E914-47DA-95CA-C5AB0DC85B11").getBytes(StandardCharsets.US_ASCII)));
        if (!want.equals(accept)) { close(); throw new IOException("bad Sec-WebSocket-Accept"); }
    }
    public static String queryValue(String s) throws Exception {
        return URLEncoder.encode(s, "UTF-8").replace("+", "%20");
    }
    private String readLine() throws IOException {
        ByteArrayOutputStream b = new ByteArrayOutputStream(); int c;
        while ((c = in.read()) >= 0) {
            if (c == '\n') break;
            if (c != '\r') b.write(c);
            if (b.size() > 16384) throw new IOException("header too long");
        }
        if (c < 0 && b.size() == 0) throw new IOException("eof in handshake");
        return new String(b.toByteArray(), StandardCharsets.US_ASCII);
    }

    public synchronized void sendBinary(byte[] data) throws IOException { sendFrame(2, data); }
    public synchronized void ping() { try { sendFrame(9, new byte[0]); } catch (Exception ignored) { } }
    private synchronized void sendFrame(int opcode, byte[] data) throws IOException {
        if (closed) throw new IOException("closed");
        ByteArrayOutputStream f = new ByteArrayOutputStream();
        f.write(0x80 | opcode);
        long n = data.length;
        if (n < 126) f.write(0x80 | (int) n);
        else if (n <= 0xFFFF) { f.write(0x80 | 126); f.write((int) (n >> 8)); f.write((int) n); }
        else { f.write(0x80 | 127); for (int i = 7; i >= 0; i--) f.write((int) (n >> (8 * i))); }
        byte[] mask = new byte[4]; random.nextBytes(mask); f.write(mask);
        byte[] masked = new byte[data.length];
        for (int i = 0; i < data.length; i++) masked[i] = (byte) (data[i] ^ mask[i % 4]);
        f.write(masked);
        out.write(f.toByteArray()); out.flush();
    }

    /** Next whole binary message; answers pings, skips text/pongs, throws on close/EOF. */
    public byte[] receiveBinary() throws IOException {
        ByteArrayOutputStream message = null; boolean binary = false;
        while (true) {
            int b0 = read(); int b1 = read();
            boolean fin = (b0 & 0x80) != 0; int op = b0 & 0x0F;
            boolean masked = (b1 & 0x80) != 0; long n = b1 & 0x7F;
            if (n == 126) n = ((long) read() << 8) | read();
            else if (n == 127) { n = 0; for (int i = 0; i < 8; i++) n = (n << 8) | read(); }
            if (n < 0 || n > MAX_MESSAGE) throw new IOException("frame too large");
            byte[] mask = masked ? readFully(4) : null;
            byte[] payload = readFully((int) n);
            if (mask != null) for (int i = 0; i < payload.length; i++) payload[i] ^= mask[i % 4];
            if (op == 9) { try { sendFrame(10, payload); } catch (Exception ignored) { } continue; }
            if (op == 10) continue;
            if (op == 8) throw new IOException("websocket closed by server");
            if (op == 1 || op == 2) { message = new ByteArrayOutputStream(); binary = op == 2; }
            if (message == null) throw new IOException("continuation without start");
            message.write(payload);
            if (message.size() > MAX_MESSAGE) throw new IOException("message too large");
            if (fin) {
                byte[] whole = message.toByteArray(); message = null;
                if (binary) return whole;
            }
        }
    }
    private int read() throws IOException { int c = in.read(); if (c < 0) throw new IOException("eof"); return c; }
    private byte[] readFully(int n) throws IOException {
        byte[] b = new byte[n]; int got = 0;
        while (got < n) { int r = in.read(b, got, n - got); if (r < 0) throw new IOException("eof"); got += r; }
        return b;
    }
    public void close() {
        closed = true;
        try { if (socket != null) socket.close(); } catch (Exception ignored) { }
    }
}
