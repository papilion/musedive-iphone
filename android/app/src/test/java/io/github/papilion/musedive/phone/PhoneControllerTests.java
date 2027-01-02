package io.github.papilion.musedive.phone;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/**
 * Command time caps. v0.3.8's phone.open 설정 died inside the handler
 * (self-recursive launchIntent, StackOverflowError) and no reply went
 * out, so the node waited its full 45 s and the gadget read as offline.
 * Every command cap plus the 1 s stopping grace must stay well inside
 * its registered node timeout (Commands), so the reply always beats it.
 */
public class PhoneControllerTests {

    @Test
    public void openCapIsTenSeconds() {
        assertEquals(10_000, PhoneController.commandCapMs("phone.open"));
    }

    @Test
    public void capsLeaveMarginInsideNodeTimeouts() {
        // command -> registered node timeout_ms (Commands.registered)
        Object[][] cases = {
                {"camera.capture", 30_000}, {"phone.screen", 30_000},
                {"phone.tap", 45_000}, {"phone.type", 60_000},
                {"phone.key", 15_000}, {"phone.swipe", 30_000},
                {"phone.open", 45_000}, {"phone.home", 30_000},
                {"phone.back", 20_000}, {"phone.run", 120_000},
                {"device.wait_for", 90_000},
        };
        for (Object[] c : cases) {
            long cap = PhoneController.commandCapMs((String) c[0]);
            long node = (Integer) c[1];
            assertTrue(c[0] + " cap " + cap + " + grace must beat node " + node,
                    cap + 1000 < node);
        }
    }
}
