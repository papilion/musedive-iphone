package io.github.papilion.musedive.app;

import io.github.papilion.musedive.voice.RealtimeCall;
import io.github.papilion.musedive.voice.TalkController;

/**
 * The one voice-state snapshot every surface paints the same way: the bubble's
 * ring and label, and the persistent notification's small icon. Before this,
 * each surface guessed from whatever it happened to look at - the notification
 * only mentioned the call while it was active and never mentioned a voice
 * note at all, and the bubble showed an avatar with no words - so a refused
 * call or a listening note was invisible exactly when the user needed to see
 * it. Pure arithmetic over the two state enums, so it is unit-tested.
 *
 * <p>Precedence mirrors PilotService.currentMood: a live call beats a voice
 * note (they never run at once, but a state can lag a callback), and a
 * refused call stays ERROR only until a note takes over, so the fallback note
 * after a 404 is painted as listening, not as the error it followed.
 */
enum VoiceBadge {
    NONE("", 0),
    CONNECTING("연결 중", 0xFFFF5B14),
    LISTENING("듣는 중", 0xFF31C66B),
    THINKING("생각 중", 0xFFFF5B14),
    SPEAKING("말하는 중", 0xFF3B82C4),
    ERROR("오류", 0xFFF03A2E);

    final String label;
    final int color;

    VoiceBadge(String label, int color) {
        this.label = label;
        this.color = color;
    }

    static VoiceBadge of(RealtimeCall.State call, TalkController.Phase talk) {
        if (call != null) {
            switch (call) {
                case CONNECTING: return CONNECTING;
                case IN_CALL: return LISTENING;
                case SPEAKING: return SPEAKING;
                default: break;
            }
        }
        if (talk != null) {
            switch (talk) {
                case LISTENING: return LISTENING;
                case THINKING: return THINKING;
                case SPEAKING: return SPEAKING;
                default: break;
            }
        }
        if (call == RealtimeCall.State.ERROR) return ERROR;
        return NONE;
    }

    /**
     * Whether a bubble-started call that just failed should fall back to a
     * voice note. Only a refusal before admission (the server never took the
     * call: 404 and friends) qualifies - a call that was admitted and then
     * dropped is a call that happened, and silently opening the microphone
     * for a note after it would surprise. The pending flag is consumed by
     * the caller either way, so one tap can fall back at most once and a
     * failing note can never re-trigger a call.
     */
    static boolean shouldFallBack(boolean bubbleCallPending, boolean admitted,
            RealtimeCall.State state) {
        return bubbleCallPending && !admitted && state == RealtimeCall.State.ERROR;
    }
}
