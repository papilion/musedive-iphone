package io.github.papilion.musedive.phone;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/**
 * The click ring's arithmetic: how long it lives, what window holds it, how
 * it grows and fades, and where a fingerless accessibility scroll is drawn.
 * The window itself - not touchable, gone before a screenshot - needs a
 * phone; these are the parts a phone would only confirm slowly.
 */
public class TouchIndicatorTests {

    @Test public void lifeIsTheGesturePlusATailNeverABlink() {
        assertEquals(400, TouchIndicator.lifeMs(0));      // an accessibility click
        assertEquals(400, TouchIndicator.lifeMs(60));     // a tap
        assertEquals(520, TouchIndicator.lifeMs(220));    // a double tap, gap included
        assertEquals(600, TouchIndicator.lifeMs(300));    // a scroll swipe
        assertEquals(2300, TouchIndicator.lifeMs(2000));  // the longest long press
        // Nonsense in, still gone in bounded time: a ring is never furniture.
        assertEquals(2600, TouchIndicator.lifeMs(60_000));
        assertEquals(400, TouchIndicator.lifeMs(-500));
    }

    @Test public void windowHoldsBothPointsAndTheRingAroundThem() {
        // A point: a square centred on it, allowed off the edge (the window is
        // LAYOUT_NO_LIMITS) so the ring stays on its tap.
        assertArrayEquals(new int[] { 368, 868, 264, 264 },
                TouchIndicator.windowBounds(500, 1000, 500, 1000, 132));
        assertArrayEquals(new int[] { -127, -127, 264, 264 },
                TouchIndicator.windowBounds(5, 5, 5, 5, 132));
        // A swipe either way round: same window, both ends inside the padding.
        int[] down = TouchIndicator.windowBounds(540, 1632, 540, 768, 132);
        assertArrayEquals(new int[] { 408, 636, 264, 1128 }, down);
        assertArrayEquals(down, TouchIndicator.windowBounds(540, 768, 540, 1632, 132));
        int[] diagonal = TouchIndicator.windowBounds(900, 200, 100, 1800, 100);
        assertArrayEquals(new int[] { 0, 100, 1000, 1800 }, diagonal);
    }

    @Test public void ringGrowsFastThenHoldsAndFadesOutByTheEnd() {
        assertEquals(0f, TouchIndicator.expansion(0), 0.001f);
        assertEquals(0f, TouchIndicator.expansion(-160), 0.001f);   // second ring, not yet
        assertTrue(TouchIndicator.expansion(100) > 0.4f);            // eased out
        assertEquals(1f, TouchIndicator.expansion(350), 0.001f);
        assertEquals(1f, TouchIndicator.expansion(2000), 0.001f);    // a long press holds it

        assertEquals(255, TouchIndicator.alphaAt(0, 400));
        assertEquals(255, TouchIndicator.alphaAt(240, 400));
        int mid = TouchIndicator.alphaAt(320, 400);
        assertTrue(mid > 0 && mid < 255);
        assertEquals(0, TouchIndicator.alphaAt(400, 400));   // removal is not a pop
        assertEquals(0, TouchIndicator.alphaAt(9999, 400));
        assertEquals(0, TouchIndicator.alphaAt(0, 0));
    }

    @Test public void anAccessibilityScrollIsDrawnInsideItsControl() {
        // The list under a header, scrolled down: the finger the fallback
        // would have used, in the list's bounds rather than the display's.
        assertArrayEquals(new int[] { 540, 200 + 1496, 540, 200 + 704 },
                TouchIndicator.scrollPath(0, 200, 1080, 2400, true, 1080, 2400));
        assertArrayEquals(new int[] { 540, 200 + 704, 540, 200 + 1496 },
                TouchIndicator.scrollPath(0, 200, 1080, 2400, false, 1080, 2400));
        // Bounds running off the display (a list taller than the screen) are
        // clipped to it first, so the line is where the page visibly moved.
        assertArrayEquals(new int[] { 540, 1632, 540, 768 },
                TouchIndicator.scrollPath(-50, -800, 1200, 4000, true, 1080, 2400));
        // Nothing sensible to draw: no line, and the scroll still happened.
        assertNull(TouchIndicator.scrollPath(0, 0, 30, 2400, true, 1080, 2400));
        assertNull(TouchIndicator.scrollPath(0, 2350, 1080, 2400, true, 1080, 2400));
        assertNull(TouchIndicator.scrollPath(0, 3000, 1080, 4000, true, 1080, 2400));
    }
}
