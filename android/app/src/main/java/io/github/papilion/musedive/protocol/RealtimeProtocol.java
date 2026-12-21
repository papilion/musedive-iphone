package io.github.papilion.musedive.protocol;

import io.github.papilion.musedive.core.Json;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TimeZone;

// Wire shapes and constants follow the Muse Gadget SDK (meta/muse-gadget-sdk,
// Apache-2.0: linux/src/musegadget/voice_call.py, protocols/DEVICE.md,
// linux/README.md "Realtime voice", esp32 muse_voice_call_core.h) and the
// upstream iPhone admission probe (MuseCallProbe.swift). All code here is new;
// nothing is copied. Pure JVM so it unit-tests without Android.

/** The realtime voice-call protocol, minus sockets and audio devices.
 *
 *  <p>A call is its own voice-only Noise connection (see
 *  {@link MuseBridge#openVoiceConnection()}): it never opens the control
 *  stream and never sends {@code link.register}, so it cannot replace the
 *  normal gadget connection for the same device identity. The Noise upgrade
 *  query carries {@code app_id=hatch-web}. On that connection one
 *  {@code POST /voice/realtime?call_id=...} stream (daemon service) carries
 *  NDJSON both ways: an admission record plus a capability offer first, then
 *  {@code input_audio_buffer.append} microphone frames; session, audio,
 *  transcript, hold, turn and stop records come back. Hang-up is a separate
 *  {@code POST /voice/end-call} on the same connection. The server must admit
 *  paired devices to both paths; a client cannot bypass that, and this code
 *  does not try.
 *
 *  <p>Audio both ways is PCM16LE mono 24 kHz. Microphone frames are at most
 *  960 samples (40 ms). The provider owns turn boundaries: no manual commit
 *  is ever sent. */
public final class RealtimeProtocol {
    private RealtimeProtocol() { }

    public static final String APP_ID = "hatch-web";
    public static final int SAMPLE_RATE = 24000;
    public static final int FRAME_SAMPLES = 960;                 // 40 ms
    public static final int FRAME_BYTES = FRAME_SAMPLES * 2;
    public static final long FRAME_MS = 40;
    public static final int MAX_AUDIO_BYTES = SAMPLE_RATE * 2 * 4;      // one event: 4 s
    public static final int MAX_PLAYBACK_BYTES = SAMPLE_RATE * 2 * 5;   // queued reply: 5 s
    public static final int MAX_LINE_BYTES = 1024 * 1024;               // NDJSON line: 1 MiB
    public static final int AUDIBLE_RMS = 300;
    public static final long SETTLE_MS = 200;    // mic stays gated this long after speech
    public static final long READY_TIMEOUT_MS = 35000;
    public static final long END_CALL_TIMEOUT_MS = 10000;
    public static final long IDLE_TIMEOUT_MS = 45000;
    // The SDK's 300 s overall cap is client behaviour for a one-shot CLI call,
    // not a server limit (linux/README.md). A phone call gets a safety cap
    // instead; the 45 s idle rule and explicit hang-up do the real work.
    public static final long OVERALL_TIMEOUT_MS = 30 * 60 * 1000L;

    public static String realtimePath(String callId) {
        return "/voice/realtime?call_id=" + callId;
    }

    /** Admission, then the end-call-stop offer, as the first two NDJSON lines.
     *
     *  <p>No device class/kind: Muse's wearable class drops speech it takes as
     *  not addressed to it, which loses a call's opening sentences. No
     *  {@code screen} field either: {@code false} is for a device that draws
     *  on no screen, and this app has one (nothing ever sends {@code true}).
     *  The offer says this client ends the call on a {@code session_control}
     *  stop, so Muse may hang up when the caller says goodbye; a VM that does
     *  not know the key ignores it. */
    public static byte[] admission(String callId, String deviceId, String threadId) {
        Map<String, Object> start = Json.obj(
                "type", "hatch.voice.call.start",
                "call_id", callId,
                "device_id", deviceId,
                "call_media_type", "audio",
                "proactive_greeting_enabled", false);
        if (threadId != null && !threadId.isEmpty()) start.put("thread_id", threadId);
        Map<String, Object> offer = Json.obj(
                "type", "hatch.voice.capability.offer", "end_call_stop", 1);
        return (Json.stringify(start) + "\n" + Json.stringify(offer) + "\n")
                .getBytes(StandardCharsets.UTF_8);
    }

    /** One microphone frame. 1-960 PCM16LE samples; gated capture is discarded
     *  by the caller, never replayed, and quiet frames are sent as they are. */
    public static byte[] appendAudio(byte[] pcm, long sendTimestampMs) {
        if (pcm == null || pcm.length == 0 || pcm.length > FRAME_BYTES || pcm.length % 2 != 0)
            throw new IllegalArgumentException("input must contain 1-960 PCM16LE samples");
        return (Json.stringify(Json.obj(
                "type", "input_audio_buffer.append",
                "audio", Base64.getEncoder().encodeToString(pcm),
                "send_timestamp_ms", sendTimestampMs)) + "\n").getBytes(StandardCharsets.UTF_8);
    }

    /** End-call body: our own call id (never the peer's), start/end timestamps
     *  at millisecond precision with the end at least 1 ms after the start,
     *  and the admitted thread id when one is known. */
    public static byte[] endCallBody(String callId, long startedAtMs, long endedAtMs,
                                     String threadId) {
        long end = Math.max(startedAtMs + 1, endedAtMs);
        Map<String, Object> body = Json.obj(
                "call_id", callId,
                "call_started_at", isoMs(startedAtMs),
                "call_ended_at", isoMs(end));
        if (threadId != null && !threadId.isEmpty()) body.put("thread_id", threadId);
        return Json.stringify(body).getBytes(StandardCharsets.UTF_8);
    }

    static String isoMs(long ms) {
        SimpleDateFormat f = new SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'", Locale.US);
        f.setTimeZone(TimeZone.getTimeZone("UTC"));
        return f.format(new Date(ms));
    }

    /** True only for an explicit acknowledgement, with or without the daemon
     *  envelope around it: ok, and result.ok. Anything else is unconfirmed. */
    public static boolean endCallAcknowledged(byte[] body) {
        try {
            Map<String, Object> o = Json.asObj(Json.parse(new String(body, StandardCharsets.UTF_8)));
            if (o.get("response") instanceof Map) {
                if (Boolean.FALSE.equals(o.get("ok"))) return false;
                o = Json.asObj(o.get("response"));
            }
            return Boolean.TRUE.equals(o.get("ok"))
                    && Boolean.TRUE.equals(Json.asObj(o.get("result")).get("ok"));
        } catch (Exception e) { return false; }
    }

    /** A short, safe error code from a refusal body, or null. Server messages
     *  are never surfaced (they may carry user data); only a sanitised code is,
     *  and never one that looks like an identifier. */
    public static String errorCode(byte[] body) {
        if (body == null || body.length == 0) return null;
        try { return findCode(Json.parse(new String(body, StandardCharsets.UTF_8))); }
        catch (Exception e) { return null; }
    }

    static String cleanCode(Object raw) {
        if (!(raw instanceof String)) return null;
        StringBuilder b = new StringBuilder();
        for (char c : ((String) raw).toLowerCase(Locale.US).toCharArray())
            if ((c >= 'a' && c <= 'z') || (c >= '0' && c <= '9') || c == '_' || c == '.' || c == '-')
                b.append(c);
        String code = b.toString();
        if (code.isEmpty() || code.contains("call_id")) return null;
        // A long hex run or a UUID is an identifier, not a code.
        if (code.matches(".*[0-9a-f]{16}.*")
                || code.matches(".*[0-9a-f]{8}(-[0-9a-f]{4}){3}-[0-9a-f]{12}.*")) return null;
        return code.length() > 40 ? code.substring(0, 40) : code;
    }

    private static String findCode(Object value) {
        if (value instanceof Map) {
            Map<String, Object> m = Json.asObj(value);
            String code = cleanCode(Json.asObj(m.get("error")).get("code"));
            if (code == null) code = cleanCode(m.get("code"));
            if (code != null) return code;
            List<String> keys = new ArrayList<>(m.keySet());
            java.util.Collections.sort(keys);
            for (String k : keys) {
                String child = findCode(m.get(k));
                if (child != null) return child;
            }
        } else if (value instanceof List) {
            for (Object child : (List<?>) value) {
                String code = findCode(child);
                if (code != null) return code;
            }
        }
        return null;
    }

    // ---- audio helpers ----

    public static double rms(byte[] pcm) {
        int n = pcm.length / 2;
        if (n == 0) return 0;
        double sum = 0;
        for (int i = 0; i < n; i++) {
            int s = (short) ((pcm[2 * i] & 0xFF) | (pcm[2 * i + 1] << 8));
            sum += (double) s * s;
        }
        return Math.sqrt(sum / n);
    }

    public static boolean isSilence(byte[] pcm) {
        for (byte b : pcm) if (b != 0) return false;
        return true;
    }

    public static List<byte[]> splitFrames(byte[] pcm) {
        List<byte[]> out = new ArrayList<>();
        for (int i = 0; i < pcm.length; i += FRAME_BYTES)
            out.add(Arrays.copyOfRange(pcm, i, Math.min(pcm.length, i + FRAME_BYTES)));
        return out;
    }

    public static long pcmMs(int bytes) { return bytes * 1000L / (SAMPLE_RATE * 2L); }

    /** Half-duplex microphone gate, on a caller-supplied monotonic clock.
     *
     *  <p>Reply audio is accounted as it is queued: playback is assumed to run
     *  back to back from the first queued chunk, silent chunks keep their
     *  place in that timeline (pauses are preserved) but never gate the mic or
     *  extend call activity, and audible speech gates the mic until it has
     *  played plus a short settling tail. A server input hold gates it too.
     *  This is deliberately simpler than the SDK's output-queue observation:
     *  Android's AudioTrack is fed blocking writes by one thread, so the
     *  queued timeline is close, and the settling tail covers the slack. */
    public static final class MicGate {
        private boolean held;
        private long playbackEndMs;   // when everything queued so far has played
        private long audibleUntilMs;  // audible end + settling tail

        public synchronized void setHeld(boolean h) { held = h; }
        public synchronized boolean held() { return held; }

        /** @return true if any frame of the chunk was audible. */
        public synchronized boolean audioQueued(long nowMs, byte[] pcm) {
            boolean anyAudible = false;
            long cursor = Math.max(playbackEndMs, nowMs);
            for (byte[] frame : splitFrames(pcm)) {
                cursor += Math.max(1, pcmMs(frame.length));
                if (rms(frame) >= AUDIBLE_RMS) {
                    anyAudible = true;
                    audibleUntilMs = Math.max(audibleUntilMs, cursor + SETTLE_MS);
                }
            }
            playbackEndMs = cursor;
            return anyAudible;
        }

        public synchronized boolean gated(long nowMs) {
            return held || nowMs < audibleUntilMs;
        }

        /** Audible reply speech is queued or playing (tail excluded). */
        public synchronized boolean speaking(long nowMs) {
            return nowMs < audibleUntilMs - SETTLE_MS;
        }

        public synchronized long playbackEndMs() { return playbackEndMs; }

        public synchronized void flush() { playbackEndMs = 0; audibleUntilMs = 0; }
    }

    /** NDJSON lines out of arbitrary body chunks. A line over the 1 MiB bound
     *  is dropped whole (and counted) rather than accumulated; the next line
     *  still parses. */
    public static final class LineDecoder {
        private final ByteArrayOutputStream line = new ByteArrayOutputStream();
        private boolean skipping;
        public int droppedLines;

        public List<String> feed(byte[] data) {
            List<String> out = new ArrayList<>();
            if (data == null) return out;
            for (byte b : data) {
                if (b == 0x0A) {
                    if (skipping) droppedLines++;
                    else if (line.size() > 0)
                        out.add(new String(line.toByteArray(), StandardCharsets.UTF_8));
                    line.reset();
                    skipping = false;
                } else if (!skipping) {
                    if (line.size() >= MAX_LINE_BYTES) { skipping = true; line.reset(); }
                    else line.write(b);
                }
            }
            return out;
        }

        /** The unterminated tail at end of body, if any. */
        public String finish() {
            String s = skipping || line.size() == 0 ? null
                    : new String(line.toByteArray(), StandardCharsets.UTF_8);
            line.reset();
            skipping = false;
            return s;
        }
    }

    // ---- received events ----

    public enum Kind {
        SESSION, AUDIO, TRANSCRIPT_DELTA, TRANSCRIPT_DONE, USER_TRANSCRIPT, HOLD,
        SPEECH_STARTED, STOP, ERROR, TURN_STARTED, TURN_SETTLED, RESPONSE_CREATED,
        RESPONSE_DONE, INPUT_SUPPRESSED, OTHER, INVALID
    }

    public static final class Event {
        public Kind kind = Kind.OTHER;
        public String type = "";
        public String callId, sessionId, threadId;       // SESSION
        public byte[] pcm;                               // AUDIO
        public String text;                              // transcripts
        public boolean held;                             // HOLD
        public String code;                              // ERROR / INVALID, sanitised
        public String submissionId, responseMessageId, itemId;  // turns
        public String responseId, status;                // responses
    }

    /** Parse one NDJSON line. Unknown records are OTHER (ignored by the
     *  engine); a malformed audio or identity record is INVALID, because
     *  playing or trusting it would be worse than ending the call. */
    public static Event parse(String line) {
        Event e = new Event();
        Map<String, Object> m;
        try { m = Json.asObj(Json.parse(line)); }
        catch (Exception ex) { e.kind = Kind.INVALID; e.code = "bad_json"; return e; }
        Object t = m.get("type");
        if (!(t instanceof String)) { e.kind = Kind.INVALID; e.code = "no_type"; return e; }
        e.type = (String) t;
        switch (e.type) {
            case "hatch.voice.session":
                e.kind = Kind.SESSION;
                e.callId = str(m.get("call_id"));
                e.sessionId = str(m.get("session_id"));
                e.threadId = str(m.get("thread_id"));
                break;
            case "hatch.voice.switch_input_hold":
                if (!(m.get("held") instanceof Boolean)) return invalid(e, "bad_hold");
                e.kind = Kind.HOLD;
                e.held = (Boolean) m.get("held");
                break;
            case "input_audio_buffer.speech_started":
                e.kind = Kind.SPEECH_STARTED;
                break;
            case "conversation.item.added": {
                Map<String, Object> item = Json.asObj(m.get("item"));
                String controlId = str(item.get("call_id"));
                // call_id here is a CONTROL id, not the admission call id; the
                // dedicated response stream is the call boundary.
                if ("session_control".equals(item.get("type")) && controlId != null
                        && !controlId.isEmpty() && controlId.length() <= 128
                        && "stop".equals(String.valueOf(item.get("name")).trim()
                                .toLowerCase(Locale.US)))
                    e.kind = Kind.STOP;
                break;
            }
            case "hatch.voice.turn_started":
                e.kind = Kind.TURN_STARTED;
                e.submissionId = str(m.get("submission_message_id"));
                e.itemId = str(m.get("item_id"));
                break;
            case "hatch.voice.turn_settled":
                e.kind = Kind.TURN_SETTLED;
                e.responseMessageId = str(m.get("response_message_id"));
                break;
            case "hatch.voice.input_suppressed":
                e.kind = Kind.INPUT_SUPPRESSED;
                break;
            case "response.created": case "response.done": case "response.completed": {
                // A response, cancelled or failed included, is not the call and
                // does not settle a caller turn's asynchronous work.
                Map<String, Object> r = Json.asObj(m.get("response"));
                e.kind = e.type.equals("response.created") ? Kind.RESPONSE_CREATED
                        : Kind.RESPONSE_DONE;
                e.responseId = str(r.get("id"));
                e.status = str(r.get("status"));
                break;
            }
            case "response.output_audio_transcript.delta":
                e.kind = Kind.TRANSCRIPT_DELTA;
                e.text = str(m.get("delta"));
                break;
            case "response.output_audio_transcript.done":
                e.kind = Kind.TRANSCRIPT_DONE;
                e.text = str(m.get("transcript"));
                break;
            case "conversation.item.input_audio_transcription.completed":
                // Not surfaced by the SDK clients; handled best-effort so a
                // caller caption shows if the VM sends the standard record.
                e.kind = Kind.USER_TRANSCRIPT;
                e.text = str(m.get("transcript"));
                break;
            case "error": {
                if (!(m.get("error") instanceof Map)) return invalid(e, "bad_error");
                e.kind = Kind.ERROR;
                e.code = cleanCode(Json.asObj(m.get("error")).get("code"));
                break;
            }
            case "continuous_audio_video.delta":
            case "response.output_audio.delta":
            case "response.audio.delta": {
                byte[] pcm = audio(m, e);
                if (e.kind == Kind.INVALID) return e;
                if (pcm == null) { e.kind = Kind.OTHER; break; }  // e.g. video-only delta
                e.kind = Kind.AUDIO;
                e.pcm = pcm;
                break;
            }
            default:
                e.kind = Kind.OTHER;
        }
        return e;
    }

    private static Event invalid(Event e, String code) {
        e.kind = Kind.INVALID;
        e.code = code;
        return e;
    }

    private static String str(Object v) { return v instanceof String ? (String) v : null; }

    /** Reply PCM from either audio shape, validated: PCM16LE mono 24 kHz when
     *  a format is declared, even length, at most 4 seconds. Null when the
     *  record carries no audio at all. */
    private static byte[] audio(Map<String, Object> m, Event e) {
        Object encoded;
        if (e.type.equals("continuous_audio_video.delta")) {
            Object delta = m.get("audio_delta");
            if (delta == null) return null;
            if (!(delta instanceof Map)) { invalid(e, "bad_audio_delta"); return null; }
            Map<String, Object> d = Json.asObj(delta);
            Object fmt = d.get("format");
            if (fmt != null) {
                Map<String, Object> f = Json.asObj(fmt);
                String kind = Json.str(f, "type", "");
                if (!(fmt instanceof Map) || !(kind.isEmpty() || kind.equals("audio/pcm"))
                        || Json.num(f, "rate", -1) != SAMPLE_RATE) {
                    invalid(e, "unsupported_audio_format");
                    return null;
                }
            }
            if (Json.num(d, "num_channels", 1) != 1) { invalid(e, "audio_not_mono"); return null; }
            encoded = d.get("audio_frames");
        } else {
            encoded = m.get("delta");
        }
        if (!(encoded instanceof String)
                || ((String) encoded).length() > ((MAX_AUDIO_BYTES + 2) / 3) * 4) {
            invalid(e, "bad_audio_delta");
            return null;
        }
        byte[] pcm;
        try { pcm = Base64.getDecoder().decode((String) encoded); }
        catch (IllegalArgumentException ex) { invalid(e, "bad_audio_base64"); return null; }
        if (pcm.length % 2 != 0 || pcm.length > MAX_AUDIO_BYTES) {
            invalid(e, "bad_audio_length");
            return null;
        }
        return pcm;
    }
}
