package io.github.papilion.musedive.app;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import io.github.papilion.musedive.voice.RealtimeCall;
import io.github.papilion.musedive.voice.TalkController;

/**
 * The voice stage every surface paints, and when a refused bubble call falls
 * back to a voice note. Both are pure decisions over the two state enums;
 * the bubble window and the notification need a phone, these do not.
 */
public class VoiceBadgeTests {

    @Test public void callStagesPaintAsThemselves() {
        assertEquals(VoiceBadge.CONNECTING,
                VoiceBadge.of(RealtimeCall.State.CONNECTING, TalkController.Phase.IDLE));
        assertEquals(VoiceBadge.LISTENING,
                VoiceBadge.of(RealtimeCall.State.IN_CALL, TalkController.Phase.IDLE));
        assertEquals(VoiceBadge.SPEAKING,
                VoiceBadge.of(RealtimeCall.State.SPEAKING, TalkController.Phase.IDLE));
    }

    @Test public void noteStagesPaintWhenNoCallIsLive() {
        assertEquals(VoiceBadge.LISTENING,
                VoiceBadge.of(RealtimeCall.State.IDLE, TalkController.Phase.LISTENING));
        assertEquals(VoiceBadge.THINKING,
                VoiceBadge.of(RealtimeCall.State.ENDED, TalkController.Phase.THINKING));
        assertEquals(VoiceBadge.SPEAKING,
                VoiceBadge.of(RealtimeCall.State.IDLE, TalkController.Phase.SPEAKING));
    }

    @Test public void refusedCallIsErrorUntilANoteTakesOver() {
        assertEquals(VoiceBadge.ERROR,
                VoiceBadge.of(RealtimeCall.State.ERROR, TalkController.Phase.IDLE));
        // The fallback note after a 404 is listening, not the error it followed.
        assertEquals(VoiceBadge.LISTENING,
                VoiceBadge.of(RealtimeCall.State.ERROR, TalkController.Phase.LISTENING));
    }

    @Test public void idleIsNoBadge() {
        assertEquals(VoiceBadge.NONE,
                VoiceBadge.of(RealtimeCall.State.IDLE, TalkController.Phase.IDLE));
        assertEquals(VoiceBadge.NONE,
                VoiceBadge.of(RealtimeCall.State.ENDED, TalkController.Phase.IDLE));
        assertEquals(VoiceBadge.NONE, VoiceBadge.of(null, null));
    }

    @Test public void onlyAPreAdmissionBubbleRefusalFallsBack() {
        // Bubble tap, never admitted, refused: fall back.
        assertTrue(VoiceBadge.shouldFallBack(true, false, RealtimeCall.State.ERROR));
        // Admitted then dropped: a call that happened, no silent note.
        assertFalse(VoiceBadge.shouldFallBack(true, true, RealtimeCall.State.ERROR));
        // App-started call: no fallback the user did not ask the bubble for.
        assertFalse(VoiceBadge.shouldFallBack(false, false, RealtimeCall.State.ERROR));
        // Still connecting or ended normally: nothing to fall back from.
        assertFalse(VoiceBadge.shouldFallBack(true, false, RealtimeCall.State.CONNECTING));
        assertFalse(VoiceBadge.shouldFallBack(true, false, RealtimeCall.State.ENDED));
    }
}
