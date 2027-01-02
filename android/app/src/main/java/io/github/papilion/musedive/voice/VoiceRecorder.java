package io.github.papilion.musedive.voice;

import android.annotation.SuppressLint;
import android.media.AudioFormat;
import android.media.AudioRecord;
import android.media.MediaRecorder;

import java.util.ArrayList;
import java.util.List;

/**
 * One spoken turn: 16 kHz mono PCM16 from the microphone.
 *
 * <p>Turn-ending: a 20 ms block whose mean absolute level is at least 700 of
 * 32768 counts as speech. Accuracy first: the turn ends after 1.2 s of quiet
 * following speech, or 0.8 s of deep silence (level under 200, far below any
 * speech tail) — the 1.2 s wait was the largest slice of voice-note latency,
 * and only unambiguous silence is allowed to shorten it. Leading/trailing
 * silence is trimmed to a 0.25 s roll before sending, so upload and STT do
 * not chew on seconds of nothing; speech itself is never cut.
 *
 * <p>{@link #record()} blocks; call it off the UI thread. {@link #stop()} ends the turn
 * early with whatever was captured, {@link #cancel()} discards it.
 */
public final class VoiceRecorder {

    public static final int RATE = 16000;
    public static final double SPEECH_LEVEL = 700.0;
    public static final double QUIET_SECONDS = 1.2;
    public static final double DEEP_SILENCE_LEVEL = 200.0;
    public static final double DEEP_QUIET_SECONDS = 0.8;
    public static final double MAX_SECONDS = 20.0;

    /** 20 ms per block: endpoint detection is not quantised to 100 ms. */
    private static final int BLOCK = RATE / 50;

    public interface LevelListener {
        /** Live input level, 0..1 (upstream scales mean-abs by 6000). */
        void onLevel(double level);
    }

    public static final class Result {
        public final short[] pcm;
        public final boolean heardSpeech;
        public final boolean cancelled;

        Result(short[] pcm, boolean heardSpeech, boolean cancelled) {
            this.pcm = pcm;
            this.heardSpeech = heardSpeech;
            this.cancelled = cancelled;
        }
    }

    private volatile boolean stopRequested;
    private volatile boolean cancelRequested;
    private volatile LevelListener levelListener;

    public void setLevelListener(LevelListener l) {
        levelListener = l;
    }

    /** End the turn now, keeping the audio captured so far. */
    public void stop() {
        stopRequested = true;
    }

    /** End the turn and throw the audio away. */
    public void cancel() {
        cancelRequested = true;
        stopRequested = true;
    }

    /**
     * Record one turn. Returns null when the microphone could not be opened at all
     * (permission missing, device busy); a Result with heardSpeech=false means the
     * microphone worked but nobody said anything the detector counted as speech.
     */
    @SuppressLint("MissingPermission") // caller checks RECORD_AUDIO before starting a turn
    public Result record() {
        stopRequested = false;
        cancelRequested = false;
        int minBuf = AudioRecord.getMinBufferSize(RATE, AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT);
        if (minBuf <= 0) return null;
        AudioRecord rec;
        try {
            rec = new AudioRecord(MediaRecorder.AudioSource.VOICE_RECOGNITION, RATE,
                    AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT,
                    Math.max(minBuf, BLOCK * 2 * 4));
        } catch (RuntimeException e) {
            return null;
        }
        if (rec.getState() != AudioRecord.STATE_INITIALIZED) {
            rec.release();
            return null;
        }
        List<short[]> blocks = new ArrayList<>();
        List<Double> levels = new ArrayList<>();
        boolean heard = false;
        double quiet = 0.0;
        double deepQuiet = 0.0;
        double total = 0.0;
        long lastLevelAt = 0;
        try {
            rec.startRecording();
            short[] buf = new short[BLOCK];
            while (!stopRequested) {
                int got = 0;
                while (got < BLOCK && !stopRequested) {
                    int n = rec.read(buf, got, BLOCK - got);
                    if (n <= 0) break;
                    got += n;
                }
                if (got <= 0) break;
                short[] block = new short[got];
                System.arraycopy(buf, 0, block, 0, got);
                blocks.add(block);

                double seconds = (double) got / RATE;
                total += seconds;
                double sum = 0.0;
                for (short s : block) sum += Math.abs((double) s);
                double level = sum / got;
                levels.add(level);
                long nowMs = System.currentTimeMillis();
                if (nowMs - lastLevelAt >= 60) {
                    lastLevelAt = nowMs;
                    LevelListener l = levelListener;
                    if (l != null) l.onLevel(Math.min(1.0, level / 6000.0));
                }
                if (level >= SPEECH_LEVEL) {
                    heard = true;
                    quiet = 0.0;
                    deepQuiet = 0.0;
                } else if (heard) {
                    quiet += seconds;
                    deepQuiet = level < DEEP_SILENCE_LEVEL ? deepQuiet + seconds : 0.0;
                }
                if (total >= MAX_SECONDS || (heard && (quiet >= QUIET_SECONDS
                        || deepQuiet >= DEEP_QUIET_SECONDS))) break;
                // No speech at all: upstream still waits out maxSeconds. Keep that,
                // but the caller can stop() from the UI at any time.
            }
        } catch (RuntimeException e) {
            // fall through with whatever was captured
        } finally {
            try { rec.stop(); } catch (RuntimeException ignored) { }
            rec.release();
            LevelListener l = levelListener;
            if (l != null) l.onLevel(0.0);
        }
        // Trim silence outside the speech span, keeping a 0.25 s roll on
        // both sides so word onsets/tails survive intact.
        int first = -1, last = -1;
        for (int i = 0; i < levels.size(); i++) {
            if (levels.get(i) >= SPEECH_LEVEL) { if (first < 0) first = i; last = i; }
        }
        int from = 0, to = blocks.size();
        if (first >= 0) {
            int roll = (int) Math.round(0.25 * RATE / BLOCK);
            from = Math.max(0, first - roll);
            to = Math.min(blocks.size(), last + 1 + roll);
        }
        int len = 0;
        for (int i = from; i < to; i++) len += blocks.get(i).length;
        short[] pcm = new short[len];
        int at = 0;
        for (int i = from; i < to; i++) {
            System.arraycopy(blocks.get(i), 0, pcm, at, blocks.get(i).length);
            at += blocks.get(i).length;
        }
        return new Result(pcm, heard, cancelRequested);
    }
}
