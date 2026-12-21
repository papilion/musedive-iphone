package io.github.papilion.musedive.protocol;

import static org.junit.Assert.*;
import io.github.papilion.musedive.core.Json;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import org.junit.Test;

// Shapes checked against the Muse Gadget SDK realtime voice client
// (meta/muse-gadget-sdk, Apache-2.0) and the upstream admission probe;
// assertions are new. No live server, no audio device.
public class RealtimeProtocolTests {

    private static byte[] pcm(int samples, int value) {
        byte[] b = new byte[samples * 2];
        for (int i = 0; i < samples; i++) {
            b[2 * i] = (byte) value;
            b[2 * i + 1] = (byte) (value >> 8);
        }
        return b;
    }

    @Test public void admissionHasNoDeviceClassAndOffersStop() {
        String s = new String(RealtimeProtocol.admission("c-1", "node-9", null),
                StandardCharsets.UTF_8);
        String[] lines = s.split("\n");
        assertEquals(2, lines.length);
        assertTrue(s.endsWith("\n"));
        Map<String, Object> start = Json.asObj(Json.parse(lines[0]));
        assertEquals("hatch.voice.call.start", start.get("type"));
        assertEquals("c-1", start.get("call_id"));
        assertEquals("node-9", start.get("device_id"));
        assertEquals("audio", start.get("call_media_type"));
        assertEquals(Boolean.FALSE, start.get("proactive_greeting_enabled"));
        assertFalse(start.containsKey("device"));     // wearable class drops opening speech
        assertFalse(start.containsKey("screen"));     // this app has a screen
        assertFalse(start.containsKey("thread_id"));
        Map<String, Object> offer = Json.asObj(Json.parse(lines[1]));
        assertEquals("hatch.voice.capability.offer", offer.get("type"));
        assertEquals(1, Json.integer(offer, "end_call_stop", 0));
        String threaded = new String(RealtimeProtocol.admission("c", "n", "t-2"),
                StandardCharsets.UTF_8);
        assertEquals("t-2", Json.asObj(Json.parse(threaded.split("\n")[0])).get("thread_id"));
        assertEquals("/voice/realtime?call_id=c-1", RealtimeProtocol.realtimePath("c-1"));
        assertEquals("hatch-web", RealtimeProtocol.APP_ID);
    }

    @Test public void appendAudioFrame() {
        byte[] frame = pcm(960, 1000);
        String line = new String(RealtimeProtocol.appendAudio(frame, 123456789L),
                StandardCharsets.UTF_8);
        assertTrue(line.endsWith("\n"));
        Map<String, Object> m = Json.asObj(Json.parse(line));
        assertEquals("input_audio_buffer.append", m.get("type"));
        assertEquals(123456789L, (long) Json.num(m, "send_timestamp_ms", 0));
        assertArrayEquals(frame, Base64.getDecoder().decode((String) m.get("audio")));
        assertEquals(1920, RealtimeProtocol.FRAME_BYTES);
        for (byte[] bad : new byte[][]{new byte[0], new byte[3], new byte[1922]}) {
            try { RealtimeProtocol.appendAudio(bad, 0); fail("accepted " + bad.length); }
            catch (IllegalArgumentException expected) { }
        }
    }

    @Test public void endCallBodyAndAck() {
        Map<String, Object> m = Json.asObj(Json.parse(new String(
                RealtimeProtocol.endCallBody("c-1", 1000, 1000, "t-2"), StandardCharsets.UTF_8)));
        assertEquals("c-1", m.get("call_id"));
        assertEquals("t-2", m.get("thread_id"));
        assertEquals("1970-01-01T00:00:01.000Z", m.get("call_started_at"));
        assertEquals("1970-01-01T00:00:01.001Z", m.get("call_ended_at"));   // at least +1 ms
        assertFalse(Json.asObj(Json.parse(new String(
                RealtimeProtocol.endCallBody("c", 0, 5, null), StandardCharsets.UTF_8)))
                .containsKey("thread_id"));

        assertTrue(RealtimeProtocol.endCallAcknowledged(
                "{\"ok\":true,\"result\":{\"ok\":true}}".getBytes(StandardCharsets.UTF_8)));
        assertTrue(RealtimeProtocol.endCallAcknowledged(
                "{\"ok\":true,\"response\":{\"ok\":true,\"result\":{\"ok\":true}}}"
                        .getBytes(StandardCharsets.UTF_8)));
        assertFalse(RealtimeProtocol.endCallAcknowledged(
                "{\"ok\":true,\"result\":{\"ok\":false}}".getBytes(StandardCharsets.UTF_8)));
        assertFalse(RealtimeProtocol.endCallAcknowledged(
                "{\"ok\":false,\"response\":{\"ok\":true,\"result\":{\"ok\":true}}}"
                        .getBytes(StandardCharsets.UTF_8)));
        assertFalse(RealtimeProtocol.endCallAcknowledged(new byte[0]));
    }

    @Test public void errorCodeIsSanitised() {
        assertEquals("not_found", RealtimeProtocol.errorCode(
                "{\"error\":{\"code\":\"not_found\",\"message\":\"private\"}}"
                        .getBytes(StandardCharsets.UTF_8)));
        assertEquals("session_dead", RealtimeProtocol.errorCode(
                "{\"code\":\"Session_Dead!\"}".getBytes(StandardCharsets.UTF_8)));
        assertNull(RealtimeProtocol.errorCode(
                "{\"code\":\"0123456789abcdef0123\"}".getBytes(StandardCharsets.UTF_8)));
        assertNull(RealtimeProtocol.errorCode("not json".getBytes(StandardCharsets.UTF_8)));
        assertNull(RealtimeProtocol.errorCode(new byte[0]));
    }

    @Test public void lineDecoderAcrossChunksAndBound() {
        RealtimeProtocol.LineDecoder d = new RealtimeProtocol.LineDecoder();
        assertTrue(d.feed("{\"a\":1".getBytes(StandardCharsets.UTF_8)).isEmpty());
        List<String> out = d.feed("}\n{\"b\":2}\n\n{\"c\"".getBytes(StandardCharsets.UTF_8));
        assertEquals(Arrays.asList("{\"a\":1}", "{\"b\":2}"), out);
        assertEquals("{\"c\"", d.finish());

        byte[] huge = new byte[RealtimeProtocol.MAX_LINE_BYTES + 10];
        Arrays.fill(huge, (byte) 'x');
        assertTrue(d.feed(huge).isEmpty());
        assertEquals(Arrays.asList("{\"ok\":1}"),
                d.feed("\n{\"ok\":1}\n".getBytes(StandardCharsets.UTF_8)));
        assertEquals(1, d.droppedLines);
    }

    @Test public void sessionHoldStopAndTurnEvents() {
        RealtimeProtocol.Event s = RealtimeProtocol.parse(
                "{\"type\":\"hatch.voice.session\",\"call_id\":\"c-1\","
                        + "\"session_id\":\"s-1\",\"thread_id\":\"t-1\"}");
        assertEquals(RealtimeProtocol.Kind.SESSION, s.kind);
        assertEquals("c-1", s.callId);
        assertEquals("s-1", s.sessionId);
        assertEquals("t-1", s.threadId);

        RealtimeProtocol.Event h = RealtimeProtocol.parse(
                "{\"type\":\"hatch.voice.switch_input_hold\",\"held\":true}");
        assertEquals(RealtimeProtocol.Kind.HOLD, h.kind);
        assertTrue(h.held);
        assertEquals(RealtimeProtocol.Kind.INVALID, RealtimeProtocol.parse(
                "{\"type\":\"hatch.voice.switch_input_hold\",\"held\":\"yes\"}").kind);

        // The stop's call_id is a control id, not ours; the stream is the boundary.
        assertEquals(RealtimeProtocol.Kind.STOP, RealtimeProtocol.parse(
                "{\"type\":\"conversation.item.added\",\"item\":{\"type\":\"session_control\","
                        + "\"call_id\":\"ctrl-7\",\"name\":\" Stop \"}}").kind);
        assertEquals(RealtimeProtocol.Kind.OTHER, RealtimeProtocol.parse(
                "{\"type\":\"conversation.item.added\",\"item\":{\"type\":\"message\","
                        + "\"call_id\":\"ctrl-7\",\"name\":\"stop\"}}").kind);

        RealtimeProtocol.Event t = RealtimeProtocol.parse(
                "{\"type\":\"hatch.voice.turn_started\",\"submission_message_id\":\"m-1\","
                        + "\"item_id\":\"i-1\"}");
        assertEquals(RealtimeProtocol.Kind.TURN_STARTED, t.kind);
        assertEquals("m-1", t.submissionId);
        assertEquals("m-1", RealtimeProtocol.parse(
                "{\"type\":\"hatch.voice.turn_settled\",\"response_message_id\":\"m-1\"}")
                .responseMessageId);
        assertEquals(RealtimeProtocol.Kind.SPEECH_STARTED, RealtimeProtocol.parse(
                "{\"type\":\"input_audio_buffer.speech_started\"}").kind);
        assertEquals(RealtimeProtocol.Kind.INPUT_SUPPRESSED, RealtimeProtocol.parse(
                "{\"type\":\"hatch.voice.input_suppressed\"}").kind);
        assertEquals(RealtimeProtocol.Kind.OTHER,
                RealtimeProtocol.parse("{\"type\":\"something.new\"}").kind);
        assertEquals(RealtimeProtocol.Kind.INVALID, RealtimeProtocol.parse("{}").kind);
        assertEquals(RealtimeProtocol.Kind.INVALID, RealtimeProtocol.parse("nope").kind);
    }

    @Test public void transcriptAndResponseEvents() {
        assertEquals("안녕", RealtimeProtocol.parse(
                "{\"type\":\"response.output_audio_transcript.delta\",\"delta\":\"안녕\"}").text);
        RealtimeProtocol.Event done = RealtimeProtocol.parse(
                "{\"type\":\"response.output_audio_transcript.done\",\"transcript\":\"안녕하세요\"}");
        assertEquals(RealtimeProtocol.Kind.TRANSCRIPT_DONE, done.kind);
        assertEquals("안녕하세요", done.text);
        RealtimeProtocol.Event r = RealtimeProtocol.parse(
                "{\"type\":\"response.done\",\"response\":{\"id\":\"r-1\",\"status\":\"cancelled\"}}");
        assertEquals(RealtimeProtocol.Kind.RESPONSE_DONE, r.kind);
        assertEquals("cancelled", r.status);
        RealtimeProtocol.Event err = RealtimeProtocol.parse(
                "{\"type\":\"error\",\"error\":{\"code\":\"session_dead\",\"message\":\"x\"}}");
        assertEquals(RealtimeProtocol.Kind.ERROR, err.kind);
        assertEquals("session_dead", err.code);
    }

    @Test public void audioShapesAndValidation() {
        String b64 = Base64.getEncoder().encodeToString(pcm(960, -500));
        RealtimeProtocol.Event cont = RealtimeProtocol.parse(
                "{\"type\":\"continuous_audio_video.delta\",\"audio_delta\":{"
                        + "\"format\":{\"type\":\"audio/pcm\",\"rate\":24000},\"num_channels\":1,"
                        + "\"audio_frames\":\"" + b64 + "\"}}");
        assertEquals(RealtimeProtocol.Kind.AUDIO, cont.kind);
        assertArrayEquals(pcm(960, -500), cont.pcm);
        assertEquals(RealtimeProtocol.Kind.AUDIO, RealtimeProtocol.parse(
                "{\"type\":\"response.output_audio.delta\",\"delta\":\"" + b64 + "\"}").kind);
        assertEquals(RealtimeProtocol.Kind.AUDIO, RealtimeProtocol.parse(
                "{\"type\":\"response.audio.delta\",\"delta\":\"" + b64 + "\"}").kind);
        // A delta with no audio at all (video only) is ignored, not fatal.
        assertEquals(RealtimeProtocol.Kind.OTHER, RealtimeProtocol.parse(
                "{\"type\":\"continuous_audio_video.delta\"}").kind);

        assertEquals("unsupported_audio_format", RealtimeProtocol.parse(
                "{\"type\":\"continuous_audio_video.delta\",\"audio_delta\":{"
                        + "\"format\":{\"type\":\"audio/pcm\",\"rate\":16000},"
                        + "\"audio_frames\":\"" + b64 + "\"}}").code);
        assertEquals("audio_not_mono", RealtimeProtocol.parse(
                "{\"type\":\"continuous_audio_video.delta\",\"audio_delta\":{"
                        + "\"num_channels\":2,\"audio_frames\":\"" + b64 + "\"}}").code);
        assertEquals(RealtimeProtocol.Kind.INVALID, RealtimeProtocol.parse(
                "{\"type\":\"response.audio.delta\",\"delta\":\"!!!\"}").kind);
        String odd = Base64.getEncoder().encodeToString(new byte[3]);
        assertEquals("bad_audio_length", RealtimeProtocol.parse(
                "{\"type\":\"response.audio.delta\",\"delta\":\"" + odd + "\"}").code);
        String long5s = Base64.getEncoder().encodeToString(new byte[24000 * 2 * 5]);
        assertEquals(RealtimeProtocol.Kind.INVALID, RealtimeProtocol.parse(
                "{\"type\":\"response.audio.delta\",\"delta\":\"" + long5s + "\"}").kind);
    }

    @Test public void framesRmsAndGate() {
        assertEquals(3, RealtimeProtocol.splitFrames(new byte[1920 * 2 + 100]).size());
        assertEquals(1000.0, RealtimeProtocol.rms(pcm(960, 1000)), 0.001);
        assertEquals(0.0, RealtimeProtocol.rms(new byte[1920]), 0.0);
        assertTrue(RealtimeProtocol.isSilence(new byte[1920]));
        assertEquals(40, RealtimeProtocol.pcmMs(1920));

        RealtimeProtocol.MicGate g = new RealtimeProtocol.MicGate();
        assertFalse(g.gated(0));
        // Silence keeps its place but never gates the mic.
        assertFalse(g.audioQueued(0, new byte[1920]));
        assertFalse(g.gated(0));
        // One audible frame after it: plays 40-80 ms, mic gated to 80 + 200 tail.
        assertTrue(g.audioQueued(0, pcm(960, 1000)));
        assertTrue(g.speaking(79));
        assertFalse(g.speaking(80));
        assertTrue(g.gated(279));
        assertFalse(g.gated(280));
        assertEquals(80, g.playbackEndMs());
        // A later chunk starts from now, not from the stale timeline.
        g.audioQueued(1000, pcm(960, 1000));
        assertEquals(1040, g.playbackEndMs());
        assertTrue(g.gated(1239));
        // Quiet speech below the audible threshold does not gate.
        RealtimeProtocol.MicGate quiet = new RealtimeProtocol.MicGate();
        assertFalse(quiet.audioQueued(0, pcm(960, 100)));
        assertFalse(quiet.gated(0));
        // Server hold and flush.
        g.setHeld(true);
        assertTrue(g.gated(99999));
        g.setHeld(false);
        g.flush();
        assertFalse(g.gated(1000));
    }
}
