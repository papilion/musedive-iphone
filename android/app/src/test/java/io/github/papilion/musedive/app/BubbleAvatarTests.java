package io.github.papilion.musedive.app;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.util.Arrays;
import java.util.HashSet;
import java.util.Set;

import org.junit.Test;

/**
 * The parts of the bubble and the avatar that are arithmetic: where a released
 * bubble lands, and which frame a mood shows at a given moment. The window,
 * the touch handling and the camera need a phone; these do not, so they are
 * pinned here. Screens are 1080 x 2400 with a 168 px bubble (56 dp at 3x) and
 * an 18 px margin unless said.
 */
public class BubbleAvatarTests {

    private static final int SIZE = 168;
    private static final int MARGIN = 18;

    // ---------------------------------------------------------------- bubble

    @Test public void aReleasedBubbleStaysWhereItWasPut() {
        // No snap any more: release, the next show and a screen change all run
        // the same margin-0 clamp, and a place that fits comes back to the
        // pixel - the middle of the screen, a corner, the very edge.
        for (int x : new int[] { 0, 1, 200, 456, 540 - SIZE / 2, 700, 1080 - SIZE }) {
            assertEquals(x, OverlayBubble.clamp(x, SIZE, 1080, 0));
        }
        for (int y : new int[] { 0, 333, 1200, 2400 - SIZE }) {
            assertEquals(y, OverlayBubble.clamp(y, SIZE, 2400, 0));
        }
        // Only off the screen is corrected, and only back to its edge.
        assertEquals(0, OverlayBubble.clamp(-1, SIZE, 1080, 0));
        assertEquals(1080 - SIZE, OverlayBubble.clamp(1080 - SIZE + 1, SIZE, 1080, 0));
        assertEquals(2400 - SIZE, OverlayBubble.clamp(9999, SIZE, 2400, 0));
    }

    @Test public void rotationClampsOntoTheNewScreenAndKeepsWhatFits() {
        // Left low in portrait (1080 x 2400), the screen turns landscape
        // (2400 x 1080): x still fits and is kept, y comes back on screen.
        // The clamp is not saved, so turning back re-reads the portrait place.
        assertEquals(700, OverlayBubble.clamp(700, SIZE, 2400, 0));
        assertEquals(1080 - SIZE, OverlayBubble.clamp(2100, SIZE, 1080, 0));
        // A smaller display altogether (a fold closing): both axes pulled in.
        assertEquals(720 - SIZE, OverlayBubble.clamp(900, SIZE, 720, 0));
        assertEquals(0, OverlayBubble.clamp(-40, SIZE, 720, 0));
    }

    @Test public void clampKeepsTheWholeBubbleOnScreen() {
        assertEquals(MARGIN, OverlayBubble.clamp(-500, SIZE, 2400, MARGIN));
        assertEquals(2400 - SIZE - MARGIN, OverlayBubble.clamp(9999, SIZE, 2400, MARGIN));
        assertEquals(500, OverlayBubble.clamp(500, SIZE, 2400, MARGIN));
        // No margin while dragging, so the finger can reach the very edge.
        assertEquals(0, OverlayBubble.clamp(-500, SIZE, 2400, 0));
        assertEquals(2400 - SIZE, OverlayBubble.clamp(9999, SIZE, 2400, 0));
    }

    @Test public void aScreenSmallerThanTheBubbleStillGetsANumber() {
        // Folded cover screen, a resized display, nonsense saved coordinates:
        // centred or pinned, never negative and never off in the weeds.
        assertEquals(10, OverlayBubble.clamp(0, 100, 120, MARGIN));
        assertEquals(0, OverlayBubble.clamp(10, SIZE, 150, MARGIN));
        assertEquals(0, OverlayBubble.clamp(9999, SIZE, 150, 0));
    }

    @Test public void aTapCanWobbleWithoutBecomingADrag() {
        assertFalse(OverlayBubble.isDrag(3, 4, 24));
        assertFalse(OverlayBubble.isDrag(24, 0, 24));
        assertTrue(OverlayBubble.isDrag(25, 0, 24));
        assertTrue(OverlayBubble.isDrag(-18, -18, 24));
    }

    // ---------------------------------------------------------------- avatar

    @Test public void idleBlinksAndComesBack() {
        assertFalse(PixelAvatar.frameAt(PixelAvatar.Mood.IDLE, 0, false).blink);
        assertTrue(PixelAvatar.frameAt(PixelAvatar.Mood.IDLE, 3700, false).blink);
        assertFalse(PixelAvatar.frameAt(PixelAvatar.Mood.IDLE, 3900, false).blink);
        // Error eyes are crosses; they do not blink.
        assertFalse(PixelAvatar.frameAt(PixelAvatar.Mood.ERROR, 3700, false).blink);
    }

    @Test public void thinkingDotsCountUpAndRest() {
        assertEquals(0, PixelAvatar.frameAt(PixelAvatar.Mood.THINKING, 0, false).dots);
        assertEquals(1, PixelAvatar.frameAt(PixelAvatar.Mood.THINKING, 380, false).dots);
        assertEquals(2, PixelAvatar.frameAt(PixelAvatar.Mood.THINKING, 760, false).dots);
        assertEquals(3, PixelAvatar.frameAt(PixelAvatar.Mood.THINKING, 1140, false).dots);
        assertEquals(0, PixelAvatar.frameAt(PixelAvatar.Mood.THINKING, 1520, false).dots);
        assertEquals(-2, PixelAvatar.frameAt(PixelAvatar.Mood.THINKING, 0, false).eyeY);
    }

    @Test public void speakingMouthMovesIrregularlyWithinRange() {
        Set<Integer> seen = new HashSet<>();
        for (long t = 0; t < 4000; t += 40) {
            int mouth = PixelAvatar.frameAt(PixelAvatar.Mood.SPEAKING, t, false).mouth;
            assertTrue("mouth " + mouth, mouth >= 0 && mouth <= 3);
            seen.add(mouth);
        }
        assertTrue("a metronome would show two: " + seen, seen.size() >= 3);
    }

    @Test public void lampsPulseAndErrorSettles() {
        assertTrue(PixelAvatar.frameAt(PixelAvatar.Mood.LISTENING, 0, false).lampOn);
        assertFalse(PixelAvatar.frameAt(PixelAvatar.Mood.LISTENING, 800, false).lampOn);
        assertEquals(0xFF31C66B, PixelAvatar.lampColour(PixelAvatar.Mood.LISTENING));
        assertEquals(0xFFFF5B14, PixelAvatar.lampColour(PixelAvatar.Mood.WORKING));
        assertEquals(0xFFF03A2E, PixelAvatar.lampColour(PixelAvatar.Mood.ERROR));
        // The shudder is over quickly; an error that keeps shaking is a nuisance.
        assertEquals(0, PixelAvatar.frameAt(PixelAvatar.Mood.ERROR, 5000, false).bob);
        assertEquals(2, PixelAvatar.frameAt(PixelAvatar.Mood.WORKING, 0, false).eyeY);
    }

    @Test public void reducedMotionIsOneStillReadableFramePerMood() {
        for (PixelAvatar.Mood mood : PixelAvatar.Mood.values()) {
            PixelAvatar.Frame a = PixelAvatar.frameAt(mood, 0, true);
            PixelAvatar.Frame b = PixelAvatar.frameAt(mood, 98765, true);
            assertEquals(mood.name(), a.bob, b.bob);
            assertEquals(mood.name(), a.mouth, b.mouth);
            assertEquals(mood.name(), a.dots, b.dots);
            assertEquals(mood.name(), a.phase, b.phase);
            assertFalse(mood.name(), a.blink);
            assertTrue(mood.name(), a.lampOn);
            assertTrue(mood.name(), Arrays.equals(
                    PixelAvatar.renderPixels(mood, a), PixelAvatar.renderPixels(mood, b)));
        }
        assertEquals(2, PixelAvatar.frameAt(PixelAvatar.Mood.SPEAKING, 0, true).mouth);
        assertEquals(3, PixelAvatar.frameAt(PixelAvatar.Mood.THINKING, 0, true).dots);
    }

    @Test public void everyCharacterDrawsSixDifferentMoodsOnTransparency() {
        for (PixelAvatar.Character c : PixelAvatar.Character.values()) {
            Set<Integer> pictures = new HashSet<>();
            for (PixelAvatar.Mood mood : PixelAvatar.Mood.values()) {
                int[] p = PixelAvatar.renderPixels(c, mood,
                        PixelAvatar.frameAt(mood, 0, true));
                assertEquals(64 * 64, p.length);
                assertEquals(c + " " + mood + " corner", 0, p[0]);
                int painted = 0;
                for (int v : p) if (v != 0) painted++;
                assertTrue(c + " " + mood + " painted " + painted, painted > 1500);
                pictures.add(Arrays.hashCode(p));
            }
            // Thinking and error are derived variants; they must still differ
            // from idle and from each other, for every character.
            assertEquals(c.name(), PixelAvatar.Mood.values().length, pictures.size());
        }
    }

    @Test public void avatarChoiceDefaultsToRoboDiverAndRoundTrips() {
        assertEquals(PixelAvatar.Character.ROBO_DIVER, PixelAvatar.Character.fromKey(null));
        assertEquals(PixelAvatar.Character.ROBO_DIVER, PixelAvatar.Character.fromKey("nope"));
        assertEquals(4, PixelAvatar.Character.values().length);
        for (PixelAvatar.Character c : PixelAvatar.Character.values()) {
            assertEquals(c, PixelAvatar.Character.fromKey(c.key));
        }
        // The no-character overload is the default character.
        assertTrue(Arrays.equals(
                PixelAvatar.renderPixels(PixelAvatar.Mood.IDLE,
                        PixelAvatar.frameAt(PixelAvatar.Mood.IDLE, 0, true)),
                PixelAvatar.renderPixels(PixelAvatar.Character.ROBO_DIVER,
                        PixelAvatar.Mood.IDLE,
                        PixelAvatar.frameAt(PixelAvatar.Mood.IDLE, 0, true))));
    }

    @Test public void blinkAndSpeakingStepsActuallyChangeTheFace() {
        for (PixelAvatar.Character c : PixelAvatar.Character.values()) {
            PixelAvatar.Frame open = PixelAvatar.frameAt(PixelAvatar.Mood.IDLE, 0, true);
            PixelAvatar.Frame shut = PixelAvatar.frameAt(PixelAvatar.Mood.IDLE, 0, true);
            shut.blink = true;
            assertFalse(c.name() + " blink", Arrays.equals(
                    PixelAvatar.renderPixels(c, PixelAvatar.Mood.IDLE, open),
                    PixelAvatar.renderPixels(c, PixelAvatar.Mood.IDLE, shut)));
            Set<Integer> mouths = new HashSet<>();
            for (int m = 0; m <= 3; m++) {
                PixelAvatar.Frame f = PixelAvatar.frameAt(PixelAvatar.Mood.SPEAKING, 0, true);
                f.mouth = m;
                mouths.add(Arrays.hashCode(
                        PixelAvatar.renderPixels(c, PixelAvatar.Mood.SPEAKING, f)));
            }
            assertTrue(c.name() + " mouth steps " + mouths.size(), mouths.size() >= 3);
        }
    }

    @Test public void negativeTimeIsJustTheStart() {
        assertEquals(PixelAvatar.frameAt(PixelAvatar.Mood.THINKING, 0, false).dots,
                PixelAvatar.frameAt(PixelAvatar.Mood.THINKING, -5000, false).dots);
    }
}
