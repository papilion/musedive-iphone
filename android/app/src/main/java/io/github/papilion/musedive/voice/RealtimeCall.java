package io.github.papilion.musedive.voice;

import android.content.Context;
import android.media.AudioAttributes;
import android.media.AudioFormat;
import android.media.AudioRecord;
import android.media.AudioTrack;
import android.media.MediaRecorder;
import android.media.audiofx.AcousticEchoCanceler;
import android.media.audiofx.NoiseSuppressor;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;

import java.io.ByteArrayOutputStream;
import java.util.HashSet;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;

import io.github.papilion.musedive.protocol.MuseBridge;
import io.github.papilion.musedive.protocol.Noise;
import io.github.papilion.musedive.protocol.RealtimeProtocol;

// Call behaviour follows the Muse Gadget SDK's realtime voice client
// (meta/muse-gadget-sdk, Apache-2.0: linux voice_call.py and README
// "Realtime voice"); see RealtimeProtocol for the wire shapes. New code.

/**
 * One live, half-duplex voice call with Muse over its own voice-only Noise
 * connection. The normal gadget connection keeps running untouched.
 *
 * <p>Microphone: 24 kHz PCM16LE mono, 40 ms frames sent as captured (the
 * blocking capture read is the pacing), discarded rather than replayed while
 * reply speech is playing, during its settling tail, or under a server input
 * hold. No manual commit: the provider owns turn boundaries. Reply audio is
 * streamed to an AudioTrack as it arrives; initial all-zero keepalives are
 * dropped, silence inside speech is kept. A {@code session_control} stop or
 * remote EOF drains queued speech briefly, then the call is ended explicitly;
 * {@link #end()} and every failure after admission also attempt end-call.
 *
 * <p>Deliberate simplifications against the SDK client, which is a one-shot
 * CLI: no reply-lineage gate (half-duplex means the mic is closed while Muse
 * speaks, so interrupted-reply fencing has little to fence; a server
 * speech-start still flushes queued playback), a larger playback queue so a
 * fast reply burst cannot kill a phone call, and a 30-minute safety cap
 * instead of the CLI's 300 s. The 45 s idle rule, readiness and cleanup
 * deadlines are the SDK's. Server admission is never bypassed: a 404 or other
 * refusal ends in {@link State#ERROR} with the status and code, and says the
 * voice note still works.
 *
 * <p>Callbacks arrive on the main thread. Transcripts: {@code who} is
 * {@code "muse"} (cumulative text of the current reply as it grows, then the
 * final text) or {@code "user"} (best-effort, only if the VM sends it).
 * Nothing about the call - audio, transcript, tokens, server messages - is
 * logged or stored.
 */
public final class RealtimeCall {

    public enum State { IDLE, CONNECTING, IN_CALL, SPEAKING, ENDED, ERROR }

    public interface Listener {
        void onCallState(State s, String detail);
        void onTranscript(String who, String text);
    }

    private static final int PLAYBACK_CAP_BYTES = RealtimeProtocol.SAMPLE_RATE * 2 * 20;
    private static final String NOTE_HINT = " 음성 노트(대화 버튼)는 그대로 사용할 수 있습니다.";

    private final Supplier<MuseBridge> bridges;
    private final Handler main = new Handler(Looper.getMainLooper());
    private volatile Listener listener;
    private volatile State state = State.IDLE;
    private volatile Call current;

    public RealtimeCall(Context ctx, Supplier<MuseBridge> bridges) {
        ctx.getApplicationContext();   // audio devices need no context; keep the contract
        this.bridges = bridges;
    }

    public void setListener(Listener l) { listener = l; }
    public State state() { return state; }
    public boolean active() {
        State s = state;
        return s == State.CONNECTING || s == State.IN_CALL || s == State.SPEAKING;
    }

    /** Start a call asynchronously. Microphone permission is the caller's job. */
    public synchronized void start() {
        if (active()) return;
        MuseBridge bridge = bridges.get();
        if (bridge == null || !bridge.isPaired()) {
            emit(State.ERROR, "Muse와 아직 연결되지 않았습니다. 먼저 페어링해 주세요.");
            return;
        }
        Call call = new Call(bridge);
        current = call;
        emit(State.CONNECTING, "통화를 연결하는 중…");
        Thread t = new Thread(call::run, "musedive-call");
        t.setDaemon(true);
        t.start();
    }

    /** Hang up. The call thread always attempts end-call before it finishes. */
    public void end() {
        Call c = current;
        if (c != null) c.userEnded = true;
    }

    private void emit(State s, String detail) {
        state = s;
        Listener l = listener;
        if (l != null) main.post(() -> l.onCallState(s, detail));
    }

    private void transcript(String who, String text) {
        if (text == null || text.isEmpty()) return;
        Listener l = listener;
        if (l != null) main.post(() -> l.onTranscript(who, text));
    }

    private static long now() { return SystemClock.elapsedRealtime(); }

    // ---- one call ----

    private final class Call {
        private final MuseBridge bridge;
        private final String callId = UUID.randomUUID().toString().toLowerCase();
        private final long startedAtMs = System.currentTimeMillis();
        private final long startedMono = now();
        private final LinkedBlockingQueue<Noise.Frame> frames = new LinkedBlockingQueue<>(1024);
        private final LinkedBlockingQueue<byte[]> playback = new LinkedBlockingQueue<>();
        private final AtomicInteger playbackBytes = new AtomicInteger();
        private final RealtimeProtocol.MicGate gate = new RealtimeProtocol.MicGate();
        private final RealtimeProtocol.LineDecoder lines = new RealtimeProtocol.LineDecoder();
        private final Set<String> activeTurns = new HashSet<>();
        private final StringBuilder replyText = new StringBuilder();

        volatile boolean userEnded;
        private volatile boolean readerDead, closed;
        private volatile String fatal;          // Korean detail; call ends in ERROR
        private MuseBridge.VoiceConnection conn;
        private long mediaStream = -1;
        private boolean admissionSent, ready, receivedAudio, endAcknowledged;
        private String threadId;
        private String endedDetail;             // Korean detail; call ends in ENDED
        private boolean drainFirst;
        private long readyDeadline, lastActivity = now();
        private AudioRecord record;
        private AudioTrack track;
        private AcousticEchoCanceler aec;
        private NoiseSuppressor suppressor;

        Call(MuseBridge bridge) { this.bridge = bridge; }

        void run() {
            // Open the audio devices while the connection/admission runs:
            // device init was serial time between SESSION and first mic
            // frame. Recording/playback threads still start only on ready.
            Thread prewarm = new Thread(this::prepareAudio, "musedive-call-prewarm");
            prewarm.setDaemon(true);
            prewarm.start();
            try {
                try {
                    conn = bridge.openVoiceConnection();
                } catch (MuseBridge.VoiceOpenException e) {
                    fatal = openError(e);
                    return;
                }
                startReader();
                mediaStream = conn.startNdjsonStream(RealtimeProtocol.realtimePath(callId));
                // Even an ambiguous send may have made admission side effects;
                // cleanup uses our own call id either way.
                admissionSent = true;
                readyDeadline = now() + RealtimeProtocol.READY_TIMEOUT_MS;
                conn.sendStreamBody(mediaStream,
                        RealtimeProtocol.admission(callId, conn.deviceId(), null), false);
                loop();
                if (drainFirst && fatal == null && !userEnded) drainPlayback();
            } catch (Exception e) {
                if (fatal == null && endedDetail == null)
                    fatal = "통화 연결이 끊겼습니다." + NOTE_HINT;
            } finally {
                stopMicrophone();
                endCall();
                closed = true;
                stopPlayback();
                if (conn != null) conn.close();
                if (current == this) current = null;
                if (fatal != null) emit(State.ERROR, fatal);
                else emit(State.ENDED, (endedDetail == null ? "통화를 마쳤습니다." : endedDetail)
                        + (admissionSent && !endAcknowledged ? " (종료 확인은 받지 못했습니다)" : ""));
            }
        }

        private String openError(MuseBridge.VoiceOpenException e) {
            switch (e.code) {
                case "not_paired":
                    return "Muse와 아직 연결되지 않았습니다. 먼저 페어링해 주세요.";
                case "needs_wait":
                    return "로그인 갱신이 필요합니다. Muse 연결이 다시 잡힌 뒤 통화해 주세요."
                            + NOTE_HINT;
                default:
                    return "Muse에 연결할 수 없습니다"
                            + (e.status > 0 ? " (" + e.status + " " + e.code + ")" : " (" + e.code + ")")
                            + "." + NOTE_HINT;
            }
        }

        private void startReader() {
            Thread reader = new Thread(() -> {
                try {
                    while (!closed) {
                        Noise.Frame f = conn.receive();
                        if (f != null && !frames.offer(f)) {
                            if (fatal == null) fatal = "통화 데이터가 너무 많이 밀렸습니다." + NOTE_HINT;
                            return;
                        }
                    }
                } catch (Exception e) {
                    // Socket closed or dead; the call loop decides what it means.
                } finally { readerDead = true; }
            }, "musedive-call-reader");
            reader.setDaemon(true);
            reader.start();
            Thread ping = new Thread(() -> {
                while (!closed) {
                    try { Thread.sleep(20000); } catch (InterruptedException e) { return; }
                    if (!closed) conn.ping();
                }
            }, "musedive-call-ping");
            ping.setDaemon(true);
            ping.start();
        }

        private void loop() throws Exception {
            while (fatal == null && endedDetail == null) {
                if (userEnded) { endedDetail = "통화를 마쳤습니다."; return; }
                long t = now();
                if (t - startedMono >= RealtimeProtocol.OVERALL_TIMEOUT_MS) {
                    endedDetail = "통화 시간 상한에 닿아 마쳤습니다.";
                    return;
                }
                if (!ready && t >= readyDeadline) {
                    fatal = "Muse가 통화에 응답하지 않았습니다 (session_timeout)." + NOTE_HINT;
                    return;
                }
                if (ready) {
                    if (gate.speaking(t)) {
                        lastActivity = t;
                        if (state != State.SPEAKING) emit(State.SPEAKING, "Muse가 말하는 중…");
                    } else if (state == State.SPEAKING) {
                        emit(State.IN_CALL, "통화 중입니다. 말씀하세요.");
                    }
                    if (activeTurns.isEmpty() && t - lastActivity >= RealtimeProtocol.IDLE_TIMEOUT_MS) {
                        endedDetail = "한동안 말이 없어 통화를 마쳤습니다.";
                        return;
                    }
                }
                Noise.Frame f = frames.poll(50, TimeUnit.MILLISECONDS);
                if (f == null) {
                    if (readerDead && frames.isEmpty()) {
                        if (ready) { endedDetail = "Muse가 통화를 마쳤습니다."; drainFirst = true; }
                        else fatal = "통화가 시작되기 전에 연결이 끊겼습니다." + NOTE_HINT;
                        return;
                    }
                    continue;
                }
                if (f.streamId == mediaStream) media(f);
            }
        }

        private void media(Noise.Frame f) throws Exception {
            if ("reset".equals(f.kind)) {
                fatal = "Muse가 통화를 받지 않았습니다 (reset_" + f.resetCode + ")." + NOTE_HINT;
            } else if ("response".equals(f.kind)) {
                if (f.status < 200 || f.status >= 300) refusal(f);
                else {
                    feed(f.body);
                    if (f.endBody) remoteEnd();
                }
            } else if ("bodyChunk".equals(f.kind)) {
                feed(f.body);
                if (f.endBody) remoteEnd();
            }
        }

        private void remoteEnd() {
            if (fatal != null || endedDetail != null) return;
            String tail = lines.finish();
            if (tail != null) event(RealtimeProtocol.parse(tail));
            if (fatal != null || endedDetail != null) return;
            if (!ready) fatal = "통화가 시작되기 전에 끝났습니다." + NOTE_HINT;
            else { endedDetail = "Muse가 통화를 마쳤습니다."; drainFirst = true; }
        }

        /** A non-2xx admission: collect a bounded body for its code, then stop.
         *  404 means this VM does not take gadget calls yet. No retry, no other
         *  path, no bypass. */
        private void refusal(Noise.Frame head) throws Exception {
            ByteArrayOutputStream body = new ByteArrayOutputStream();
            body.write(head.body, 0, Math.min(head.body.length, 4096));
            long deadline = now() + 2000;
            boolean done = head.endBody;
            while (!done && now() < deadline && !userEnded) {
                Noise.Frame f = frames.poll(100, TimeUnit.MILLISECONDS);
                if (f == null) { if (readerDead) break; continue; }
                if (f.streamId != mediaStream || !"bodyChunk".equals(f.kind)) continue;
                int room = 4096 - body.size();
                if (room > 0) body.write(f.body, 0, Math.min(f.body.length, room));
                done = f.endBody;
            }
            String code = RealtimeProtocol.errorCode(body.toByteArray());
            String tag = head.status + (code == null ? "" : " " + code);
            fatal = head.status == 404
                    ? "아직 통화할 수 없습니다 (Muse가 기기 통화를 받지 않습니다: " + tag + ")." + NOTE_HINT
                    : "Muse가 통화를 받지 않았습니다 (" + tag + ")." + NOTE_HINT;
        }

        private void feed(byte[] data) {
            for (String line : lines.feed(data)) {
                if (fatal != null || endedDetail != null) return;   // stop is terminal, once
                event(RealtimeProtocol.parse(line));
            }
        }

        private void event(RealtimeProtocol.Event e) {
            switch (e.kind) {
                case SESSION:
                    if (ready || !callId.equals(e.callId)
                            || e.sessionId == null || e.sessionId.trim().isEmpty()) {
                        fatal = "통화 세션 확인에 실패했습니다." + NOTE_HINT;
                        return;
                    }
                    threadId = e.threadId;
                    ready = true;
                    lastActivity = now();
                    if (!startAudio()) return;
                    emit(State.IN_CALL, "통화 중입니다. 말씀하세요.");
                    break;
                case AUDIO:
                    if (RealtimeProtocol.isSilence(e.pcm) && !receivedAudio) break;  // keepalive
                    if (!ready) { fatal = "통화 준비 전에 음성이 왔습니다." + NOTE_HINT; return; }
                    if (playbackBytes.get() + e.pcm.length > PLAYBACK_CAP_BYTES) {
                        fatal = "답변 음성이 너무 많이 밀렸습니다." + NOTE_HINT;
                        return;
                    }
                    receivedAudio = true;
                    if (gate.audioQueued(now(), e.pcm)) lastActivity = now();
                    playbackBytes.addAndGet(e.pcm.length);
                    playback.offer(e.pcm);
                    break;
                case HOLD:
                    gate.setHeld(e.held);
                    break;
                case SPEECH_STARTED:
                    lastActivity = now();
                    flushPlayback();
                    break;
                case STOP:
                    if (!ready) { fatal = "통화 준비 전에 종료 신호가 왔습니다." + NOTE_HINT; return; }
                    endedDetail = "Muse가 통화를 마쳤습니다.";
                    drainFirst = true;
                    break;
                case ERROR:
                    // A turn/operation error is not the end of the media session;
                    // only a pre-readiness error or a dead session is terminal.
                    if (!ready || "session_dead".equals(e.code))
                        fatal = "통화가 시작되지 않았습니다"
                                + (e.code == null ? "" : " (" + e.code + ")") + "." + NOTE_HINT;
                    break;
                case TURN_STARTED:
                    if (e.submissionId != null && activeTurns.size() < 64) {
                        activeTurns.add(e.submissionId);
                        lastActivity = now();
                    }
                    break;
                case TURN_SETTLED:
                    if (e.responseMessageId != null && activeTurns.remove(e.responseMessageId))
                        lastActivity = now();   // a fresh idle window after settlement
                    break;
                case RESPONSE_CREATED:
                    lastActivity = now();
                    replyText.setLength(0);
                    break;
                case RESPONSE_DONE:
                    lastActivity = now();
                    break;
                case TRANSCRIPT_DELTA:
                    if (e.text != null && !e.text.isEmpty()) {
                        replyText.append(e.text);
                        transcript("muse", replyText.toString());
                    }
                    break;
                case TRANSCRIPT_DONE:
                    transcript("muse", e.text != null && !e.text.isEmpty()
                            ? e.text : replyText.toString());
                    replyText.setLength(0);
                    break;
                case USER_TRANSCRIPT:
                    transcript("user", e.text);
                    break;
                case INVALID:
                    fatal = "통화 데이터를 읽을 수 없습니다 (" + e.code + ")." + NOTE_HINT;
                    break;
                default:
                    break;   // input suppressed, unknown records: nothing to do
            }
        }

        // ---- audio devices ----

        private volatile boolean audioPrepared;
        private volatile String audioError;

        private synchronized void prepareAudio() {
            if (audioPrepared) return;
            audioPrepared = true;
            buildAudio();
        }

        private boolean startAudio() {
            prepareAudio();
            if (audioError != null) { fatal = audioError; return false; }
            if (record == null || track == null) {
                fatal = "마이크를 열지 못했습니다. 마이크 권한과 다른 앱의 사용 여부를 확인해 주세요.";
                return false;
            }
            track.play();
            Thread play = new Thread(this::playLoop, "musedive-call-play");
            play.setDaemon(true);
            play.start();
            Thread mic = new Thread(this::micLoop, "musedive-call-mic");
            mic.setDaemon(true);
            mic.start();
            return true;
        }

        private void buildAudio() {
            int rate = RealtimeProtocol.SAMPLE_RATE;
            int inMin = AudioRecord.getMinBufferSize(rate, AudioFormat.CHANNEL_IN_MONO,
                    AudioFormat.ENCODING_PCM_16BIT);
            if (inMin <= 0) { audioError = "이 기기에서 24kHz 녹음을 열 수 없습니다." + NOTE_HINT; return; }
            for (int source : new int[]{MediaRecorder.AudioSource.VOICE_COMMUNICATION,
                    MediaRecorder.AudioSource.MIC}) {
                try {
                    AudioRecord r = new AudioRecord(source, rate, AudioFormat.CHANNEL_IN_MONO,
                            AudioFormat.ENCODING_PCM_16BIT,
                            Math.max(inMin, RealtimeProtocol.FRAME_BYTES * 4));
                    if (r.getState() == AudioRecord.STATE_INITIALIZED) { record = r; break; }
                    r.release();
                } catch (Exception ignored) { }   // includes a missing permission
            }
            if (record == null) {
                audioError = "마이크를 열지 못했습니다. 마이크 권한과 다른 앱의 사용 여부를 확인해 주세요.";
                return;
            }
            // Best-effort only: half-duplex gating is the echo protection.
            try {
                if (AcousticEchoCanceler.isAvailable()) {
                    aec = AcousticEchoCanceler.create(record.getAudioSessionId());
                    if (aec != null) aec.setEnabled(true);
                }
                if (NoiseSuppressor.isAvailable()) {
                    suppressor = NoiseSuppressor.create(record.getAudioSessionId());
                    if (suppressor != null) suppressor.setEnabled(true);
                }
            } catch (Exception ignored) { }

            int outMin = AudioTrack.getMinBufferSize(rate, AudioFormat.CHANNEL_OUT_MONO,
                    AudioFormat.ENCODING_PCM_16BIT);
            try {
                track = new AudioTrack.Builder()
                        .setAudioAttributes(new AudioAttributes.Builder()
                                .setUsage(AudioAttributes.USAGE_MEDIA)
                                .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                                .build())
                        .setAudioFormat(new AudioFormat.Builder()
                                .setSampleRate(rate)
                                .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                                .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                                .build())
                        // Low-latency path, minimum buffer: the old 0.5 s
                        // floor queued reply audio behind itself.
                        .setBufferSizeInBytes(outMin)
                        .setTransferMode(AudioTrack.MODE_STREAM)
                        .setPerformanceMode(AudioTrack.PERFORMANCE_MODE_LOW_LATENCY)
                        .build();
                if (track.getState() != AudioTrack.STATE_INITIALIZED) throw new IllegalStateException();
            } catch (Exception e) {
                audioError = "스피커를 열지 못했습니다." + NOTE_HINT;
            }
        }

        private void micLoop() {
            AudioRecord r = record;
            try {
                r.startRecording();
                // 20 ms frames (protocol allows up to 40): halves the
                // capture-to-wire quantisation, same audio.
                byte[] frame = new byte[RealtimeProtocol.FRAME_BYTES / 2];
                while (!closed && !userEnded && fatal == null && endedDetail == null) {
                    int got = 0;
                    while (got < frame.length) {
                        int n = r.read(frame, got, frame.length - got);
                        if (n <= 0) return;
                        got += n;
                    }
                    // Capture taken while gated is stale by the time the gate
                    // opens; discard it, never replay it.
                    if (gate.gated(now())) continue;
                    if (RealtimeProtocol.rms(frame) >= RealtimeProtocol.AUDIBLE_RMS)
                        lastActivity = now();
                    conn.sendStreamBody(mediaStream, RealtimeProtocol.appendAudio(
                            frame.clone(), System.currentTimeMillis()), false);
                }
            } catch (Exception e) {
                if (fatal == null && endedDetail == null && !userEnded && !closed)
                    fatal = "마이크 음성을 보내지 못했습니다." + NOTE_HINT;
            }
        }

        private void playLoop() {
            while (!closed) {
                byte[] pcm;
                try { pcm = playback.poll(100, TimeUnit.MILLISECONDS); }
                catch (InterruptedException e) { return; }
                if (pcm == null) continue;
                AudioTrack t = track;
                if (t == null) return;
                try { t.write(pcm, 0, pcm.length); }   // blocking: this is the pacing
                catch (Exception e) { return; }
                if (playbackBytes.addAndGet(-pcm.length) < 0) playbackBytes.set(0);  // flushed mid-write
            }
        }

        private void flushPlayback() {
            playback.clear();
            playbackBytes.set(0);
            gate.flush();
            AudioTrack t = track;
            if (t != null) {
                try { t.pause(); t.flush(); t.play(); } catch (Exception ignored) { }
            }
        }

        /** Keep final speech, bounded: a stalled sink cannot postpone hang-up. */
        private void drainPlayback() {
            long deadline = now() + 6000;
            while (now() < deadline && !userEnded
                    && (!playback.isEmpty() || now() < gate.playbackEndMs())) {
                try { Thread.sleep(40); } catch (InterruptedException e) { return; }
            }
        }

        private synchronized void stopMicrophone() {
            AudioRecord r = record;
            record = null;
            if (r != null) {
                try { r.stop(); } catch (Exception ignored) { }
                r.release();
            }
            if (aec != null) { aec.release(); aec = null; }
            if (suppressor != null) { suppressor.release(); suppressor = null; }
        }

        private synchronized void stopPlayback() {
            playback.clear();
            playbackBytes.set(0);
            AudioTrack t = track;
            track = null;
            if (t != null) {
                try { t.pause(); t.flush(); } catch (Exception ignored) { }
                t.release();
            }
        }

        /** Explicit hang-up on the same connection, whatever ended the call.
         *  A broken connection can prevent the acknowledgement; that is
         *  reported as unconfirmed, never claimed otherwise. */
        private void endCall() {
            if (!admissionSent || conn == null) return;
            try {
                if (mediaStream >= 0) conn.resetStream(mediaStream);
                long stream = conn.postJson("/voice/end-call", RealtimeProtocol.endCallBody(
                        callId, startedAtMs, System.currentTimeMillis(), threadId));
                ByteArrayOutputStream body = new ByteArrayOutputStream();
                int status = 0;
                boolean done = false;
                long deadline = now() + RealtimeProtocol.END_CALL_TIMEOUT_MS;
                while (!done && now() < deadline) {
                    Noise.Frame f = frames.poll(100, TimeUnit.MILLISECONDS);
                    if (f == null) { if (readerDead) break; continue; }
                    if (f.streamId != stream) continue;
                    if ("response".equals(f.kind)) {
                        status = f.status;
                        body.write(f.body, 0, Math.min(f.body.length, 8192));
                        done = f.endBody;
                    } else if ("bodyChunk".equals(f.kind)) {
                        int room = 8192 - body.size();
                        if (room > 0) body.write(f.body, 0, Math.min(f.body.length, room));
                        done = f.endBody;
                    } else if ("reset".equals(f.kind)) break;
                }
                endAcknowledged = status >= 200 && status < 300
                        && RealtimeProtocol.endCallAcknowledged(body.toByteArray());
            } catch (Exception ignored) {
                endAcknowledged = false;
            }
        }
    }
}
