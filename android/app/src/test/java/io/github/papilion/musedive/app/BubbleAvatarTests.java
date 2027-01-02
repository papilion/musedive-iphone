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

    @Test public void releasedBubbleStaysWhereDropped() {
        // Free placement: no edge snapping, the middle included. Only the
        // whole window staying on screen is enforced.
        int[] p = OverlayBubble.releasedPosition(200, 900, SIZE, SIZE, 1080, 2400);
        assertEquals(200, p[0]);
        assertEquals(900, p[1]);
        p = OverlayBubble.releasedPosition(456, 1116, SIZE, SIZE, 1080, 2400);
        assertEquals(456, p[0]);   // dead centre stays dead centre
        assertEquals(1116, p[1]);
        p = OverlayBubble.releasedPosition(700, 300, SIZE, SIZE, 1080, 2400);
        assertEquals(700, p[0]);
        assertEquals(300, p[1]);
        // Dropped past an edge: pulled back just enough to fit, no margin.
        p = OverlayBubble.releasedPosition(1080, -50, SIZE, SIZE, 1080, 2400);
        assertEquals(1080 - SIZE, p[0]);
        assertEquals(0, p[1]);
        p = OverlayBubble.releasedPosition(-500, 9999, SIZE, SIZE, 1080, 2400);
        assertEquals(0, p[0]);
        assertEquals(2400 - SIZE, p[1]);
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
        int[] p = OverlayBubble.releasedPosition(0, 0, SIZE, SIZE, 150, 150);
        assertEquals(0, p[0]);
        assertEquals(0, p[1]);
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
