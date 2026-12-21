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
 * <p>Turn-ending rules match upstream's VoiceEndDetector exactly (they are protocol-ish
 * behaviour, not decoration): a 0.1 s block whose mean absolute level is at least 700 of
 * 32768 counts as speech; the turn ends after 1.2 s of quiet following speech, or at
 * 20 s total. Room noise sits far below 700 on the phones upstream measured; Android
 * microphone gain varies by device, so this threshold is on the unverified list.
 *
 * <p>{@link #record()} blocks; call it off the UI thread. {@link #stop()} ends the turn
 * early with whatever was captured, {@link #cancel()} discards it.
 */
public final class VoiceRecorder {

    public static final int RATE = 16000;
    public static final double SPEECH_LEVEL = 700.0;
    public static final double QUIET_SECONDS = 1.2;
    public static final double MAX_SECONDS = 20.0;

    /** 0.1 s per block, as upstream. */
    private static final int BLOCK = RATE / 10;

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
        boolean heard = false;
        double quiet = 0.0;
        double total = 0.0;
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
                LevelListener l = levelListener;
                if (l != null) l.onLevel(Math.min(1.0, level / 6000.0));
                if (level >= SPEECH_LEVEL) {
                    heard = true;
                    quiet = 0.0;
                } else if (heard) {
                    quiet += seconds;
                }
                if (total >= MAX_SECONDS || (heard && quiet >= QUIET_SECONDS)) break;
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
        int len = 0;
        for (short[] b : blocks) len += b.length;
        short[] pcm = new short[len];
        int at = 0;
        for (short[] b : blocks) {
            System.arraycopy(b, 0, pcm, at, b.length);
            at += b.length;
        }
        return new Result(pcm, heard, cancelRequested);
    }
}
