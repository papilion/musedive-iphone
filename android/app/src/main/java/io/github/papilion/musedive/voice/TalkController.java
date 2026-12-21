package io.github.papilion.musedive.voice;

import android.content.Context;
import android.os.Handler;
import android.os.Looper;
import android.speech.tts.TextToSpeech;

import java.util.Locale;
import java.util.function.Supplier;

import io.github.papilion.musedive.protocol.MuseBridge;

/**
 * One voice turn: listen, send the audio to Muse through the bridge's voice-note
 * protocol, then read the reply aloud with the platform TextToSpeech (ko-KR first).
 *
 * <p>Upstream splits this across TalkController, a Live Activity and a floating
 * bubble; Android keeps the turn here, and PilotService - which owns this
 * object, the realtime call and the bubble - paints the phase on the avatar and
 * the persistent notification instead of a Live Activity. The note is also the
 * path that always works: a server that does not admit paired devices to
 * realtime voice refuses the call, never this. The turn runs on its own thread;
 * callbacks arrive on the main thread.
 *
 * <p>Pressing talk again while listening ends the recording early and still sends
 * it; pressing it in any other phase cancels the turn. That mirrors upstream.
 */
public final class TalkController {

    public enum Phase { IDLE, LISTENING, THINKING, SPEAKING }

    public interface Listener {
        void onPhase(Phase phase, String status);
        void onHeard(String text);
        void onReply(String text);
        void onLevel(double level);
    }

    private final Context ctx;
    private final Supplier<MuseBridge> bridges;
    private final VoiceRecorder recorder = new VoiceRecorder();
    private final Handler main = new Handler(Looper.getMainLooper());

    private volatile Listener listener;
    private volatile Phase phase = Phase.IDLE;
    private volatile boolean cancelled;
    private Thread worker;
    private TextToSpeech tts;
    private volatile boolean ttsReady;

    public TalkController(Context ctx, Supplier<MuseBridge> bridges) {
        this.ctx = ctx.getApplicationContext();
        this.bridges = bridges;
        recorder.setLevelListener(level -> {
            Listener l = listener;
            if (l != null) main.post(() -> l.onLevel(level));
        });
    }

    public void setListener(Listener l) {
        listener = l;
    }

    public Phase phase() {
        return phase;
    }

    public boolean busy() {
        return phase != Phase.IDLE;
    }

    /** The talk button. Permission and pairing are checked by the caller first. */
    public synchronized void talk() {
        if (phase == Phase.LISTENING) {
            recorder.stop();
            return;
        }
        if (phase != Phase.IDLE) {
            cancel();
            return;
        }
        MuseBridge bridge = bridges.get();
        if (bridge == null || !bridge.isPaired()) {
            emit(Phase.IDLE, "Muse와 아직 연결되지 않았습니다. 먼저 페어링해 주세요.");
            return;
        }
        cancelled = false;
        ensureTts();
        worker = new Thread(() -> turn(bridge), "musedive-talk");
        worker.start();
    }

    public void cancel() {
        cancelled = true;
        recorder.cancel();
        TextToSpeech t = tts;
        if (t != null) t.stop();
        Thread w = worker;
        if (w != null) w.interrupt();
        // A bridge.voiceTurn already in flight may not notice the interrupt; the
        // turn thread checks `cancelled` before speaking anything it gets back.
        if (phase != Phase.THINKING) emit(Phase.IDLE, "대화를 멈췄습니다.");
    }

    public void shutdown() {
        cancel();
        TextToSpeech t = tts;
        tts = null;
        ttsReady = false;
        if (t != null) t.shutdown();
    }

    private void turn(MuseBridge bridge) {
        try {
            emit(Phase.LISTENING, "듣고 있습니다. 말을 마치면 잠시 기다리거나 버튼을 다시 누르세요.");
            VoiceRecorder.Result r = recorder.record();
            if (cancelled || (r != null && r.cancelled)) {
                emit(Phase.IDLE, "대화를 멈췄습니다.");
                return;
            }
            if (r == null) {
                emit(Phase.IDLE, "마이크를 열지 못했습니다. 마이크 권한과 다른 앱의 사용 여부를 확인해 주세요.");
                return;
            }
            if (!r.heardSpeech || r.pcm.length == 0) {
                emit(Phase.IDLE, "말소리를 듣지 못했습니다. 다시 눌러 말씀해 주세요.");
                return;
            }
            emit(Phase.THINKING, "Muse에게 보냈습니다. 답을 기다리는 중입니다.");
            StringBuilder reply = new StringBuilder();
            String error = bridge.voiceTurn(r.pcm, new MuseBridge.VoiceCallbacks() {
                @Override public void onHeard(String text) {
                    if (text == null || text.isEmpty()) return;
                    Listener l = listener;
                    if (l != null) main.post(() -> l.onHeard(text));
                }

                @Override public void onReply(String text) {
                    if (text == null || text.isEmpty()) return;
                    synchronized (reply) {
                        merge(reply, text);
                        String soFar = reply.toString();
                        Listener l = listener;
                        if (l != null) main.post(() -> l.onReply(soFar));
                    }
                }
            });
            if (cancelled) {
                emit(Phase.IDLE, "대화를 멈췄습니다.");
                return;
            }
            String text;
            synchronized (reply) { text = reply.toString().trim(); }
            if ("no_reply".equals(error) || (error == null && text.isEmpty())) {
                emit(Phase.IDLE, "Muse의 답이 오지 않았습니다. 연결 상태를 확인하고 다시 시도해 주세요.");
                return;
            }
            if (error != null) {
                emit(Phase.IDLE, error);
                return;
            }
            emit(Phase.SPEAKING, "답을 읽고 있습니다.");
            speakAndWait(text);
            emit(Phase.IDLE, cancelled ? "대화를 멈췄습니다." : "대화를 누르면 다시 이야기할 수 있습니다.");
        } catch (RuntimeException e) {
            emit(Phase.IDLE, "음성 대화 중 오류가 났습니다: " + e.getClass().getSimpleName());
        }
    }

    /**
     * The bridge may hand back reply segments or a growing full text; accept both.
     * Coordinator note: if protocol/ settles on exactly one shape, this can shrink.
     */
    private static void merge(StringBuilder into, String next) {
        String cur = into.toString();
        if (cur.isEmpty()) {
            into.append(next);
        } else if (next.startsWith(cur)) {
            into.setLength(0);
            into.append(next);
        } else if (!cur.endsWith(next)) {
            if (!cur.endsWith(" ") && !next.startsWith(" ")) into.append(' ');
            into.append(next);
        }
    }

    private void ensureTts() {
        if (tts != null) return;
        tts = new TextToSpeech(ctx, status -> {
            if (status != TextToSpeech.SUCCESS || tts == null) return;
            int r = tts.setLanguage(Locale.KOREA);
            if (r == TextToSpeech.LANG_MISSING_DATA || r == TextToSpeech.LANG_NOT_SUPPORTED) {
                tts.setLanguage(Locale.getDefault());
            }
            ttsReady = true;
        });
    }

    private void speakAndWait(String text) {
        // TTS initialisation is asynchronous; a turn gives it the whole recording
        // plus network wait, so this short grace is only for very fast failures.
        for (int i = 0; i < 30 && !ttsReady && !cancelled; i++) sleep(100);
        TextToSpeech t = tts;
        if (t == null || !ttsReady) return; // reply is on screen either way
        t.speak(text, TextToSpeech.QUEUE_FLUSH, null, "musedive-reply");
        while (!cancelled && t.isSpeaking()) sleep(100);
    }

    private static void sleep(long ms) {
        try { Thread.sleep(ms); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
    }

    private void emit(Phase p, String status) {
        phase = p;
        Listener l = listener;
        if (l != null) main.post(() -> l.onPhase(p, status));
    }
}
