package io.github.papilion.musedive.protocol;

import io.github.papilion.musedive.core.Json;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Voice-note formats, upstream MuseVoice.swift: 16 kHz WAV note, ack, NDJSON rows, turn rules. */
public final class VoiceProtocol {
    public static final int RATE = 16000;
    /** Dedicated side chat reused by all MuseDive voice turns (upstream constant). */
    public static final String SIDE_CHAT_SESSION_ID = "7a4d2c9e-5f1b-4e8a-9c3d-1b6e4a8f2011";
    private VoiceProtocol() {}

    public static byte[] subscribeBody(String sessionId) {
        if (sessionId == null || sessionId.isEmpty()) return Crypto.utf8("{}");
        return Crypto.utf8(Json.stringify(Json.obj("session_id", sessionId)));
    }

    public static byte[] wav(short[] pcm) {
        ByteArrayOutputStream o = new ByteArrayOutputStream(44 + pcm.length * 2);
        int bytes = pcm.length * 2;
        o.write(Crypto.utf8("RIFF"), 0, 4); le32(o, 36 + bytes);
        o.write(Crypto.utf8("WAVEfmt "), 0, 8); le32(o, 16); le16(o, 1); le16(o, 1);
        le32(o, RATE); le32(o, RATE * 2); le16(o, 2); le16(o, 16);
        o.write(Crypto.utf8("data"), 0, 4); le32(o, bytes);
        for (short s : pcm) le16(o, s & 0xFFFF);
        return o.toByteArray();
    }
    private static void le32(ByteArrayOutputStream o, int v) { for (int i = 0; i < 4; i++) o.write(v >>> (8 * i)); }
    private static void le16(ByteArrayOutputStream o, int v) { o.write(v); o.write(v >>> 8); }

    /** /chat/stream body. "mcu-wearable" asks for the short plain replies voice gadgets get. */
    public static byte[] noteBody(String nodeId, short[] pcm16k, String sessionId) {
        Map<String, Object> m = Json.obj("node_id", nodeId, "message", "", "output_modality", "text",
                "device", "mcu-wearable", "items", java.util.Arrays.asList(Json.obj("type", "file",
                        "mime_type", "audio/wav", "filename", "voice_note.wav",
                        "data_base64", Base64.getEncoder().encodeToString(wav(pcm16k)))));
        if (sessionId != null && !sessionId.isEmpty()) m.put("session_id", sessionId);
        return Crypto.utf8(Json.stringify(m));
    }

    public static final class Ack {
        public final String noteId, parentId;
        Ack(String n, String p) { noteId = n; parentId = p; }
        public static Ack parse(byte[] data) {
            try {
                Map<String, Object> root = Json.asObj(Json.parse(new String(data, StandardCharsets.UTF_8)));
                Map<String, Object> f = root.get("result") instanceof Map ? Json.asObj(root.get("result")) : root;
                String id = Json.str(f, "message_id", "");
                return id.isEmpty() ? null : new Ack(id, Json.str(f, "reply_to_message_id", ""));
            } catch (Exception e) { return null; }
        }
    }

    public static final class Row {
        public String event = "", sessionId = "", messageId = "", replyTo = "", text = "";
        public boolean ready = true;
        public static Row parse(String line) {
            Map<String, Object> root;
            try { Object v = Json.parse(line); if (!(v instanceof Map)) return null; root = Json.asObj(v); }
            catch (Exception e) { return null; }
            if (!"event".equals(root.get("type"))) return null;
            Map<String, Object> f = root.get("payload") instanceof Map ? Json.asObj(root.get("payload")) : root;
            Row r = new Row();
            r.event = first(root, "event", root, "event_name", f, "event", f, "event_name");
            r.sessionId = first(f, "session_id", root, "session_id");
            r.messageId = first(f, "message_id", f, "id");
            r.replyTo = first(f, "reply_to_message_id", f, "parent_message_id");
            r.text = first(f, "display_text", f, "content", f, "text");
            if (f.get("display_text_ready") instanceof Boolean) r.ready = (Boolean) f.get("display_text_ready");
            return r;
        }
        private static String first(Object... mk) {
            for (int i = 0; i + 1 < mk.length; i += 2) {
                Object v = Json.asObj(mk[i]).get((String) mk[i + 1]);
                if (v instanceof String) return (String) v;
            }
            return "";
        }
    }

    /** Which rows are this turn's replies (upstream MuseChatTurn, earlyRows=64). */
    public static final class Turn {
        public static final int EARLY_ROWS = 64;
        private final String sessionId;
        private Ack ack; public String heard = "";
        public final List<String> replies = new ArrayList<>();
        private final Set<String> spoken = new HashSet<>();
        private List<Row> early = new ArrayList<>();
        private final Map<String, String[]> pieces = new HashMap<>();  // id -> {replyTo, text}
        public Turn(String sessionId) { this.sessionId = sessionId == null ? "" : sessionId; }

        public synchronized List<String> acknowledged(Ack a) {
            ack = a; List<Row> waiting = early; early = new ArrayList<>();
            List<String> out = new ArrayList<>();
            for (Row r : waiting) { String s = accept(r); if (s != null) out.add(s); }
            return out;
        }
        public synchronized String accept(Row row) {
            if (!sessionId.isEmpty() && !row.sessionId.isEmpty() && !row.sessionId.equals(sessionId)) return null;
            if (ack == null) {
                early.add(row);
                if (early.size() > EARLY_ROWS) early.remove(0);
                return null;
            }
            switch (row.event) {
                case "message.user":
                    if (row.messageId.equals(ack.noteId) || row.messageId.equals(ack.parentId)) {
                        String words = row.text.split("\n\\[file:", 2)[0];
                        if (!words.isEmpty() && !words.equals("[Voice note]")) heard = words;
                    }
                    return null;
                case "delta.message_start": case "delta.text_append": {
                    String[] p = pieces.computeIfAbsent(row.messageId, k -> new String[]{"", ""});
                    if (!row.replyTo.isEmpty()) p[0] = row.replyTo;
                    if (row.event.equals("delta.text_append")) p[1] += row.text;
                    return null;
                }
                case "delta.message_done": case "message.assistant": {
                    if (row.event.equals("message.assistant") && !row.ready) return null;
                    String[] p = pieces.get(row.messageId);
                    String text = row.text.isEmpty() ? (p == null ? "" : p[1]) : row.text;
                    String replyTo = row.replyTo.isEmpty() ? (p == null ? "" : p[0]) : row.replyTo;
                    boolean ours = replyTo.isEmpty() || replyTo.equals(ack.noteId) || replyTo.equals(ack.parentId);
                    if (text.isEmpty() || !ours || spoken.contains(row.messageId)) return null;
                    spoken.add(row.messageId); pieces.remove(row.messageId); replies.add(text);
                    return text;
                }
                default: return null;
            }
        }
    }
}
