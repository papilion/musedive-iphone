package io.github.papilion.musedive.core;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import java.util.Collections;

import org.junit.Test;

/**
 * The app operation policy's defaults and refusals. These are the settings a main
 * phone ships with, so the defaults themselves are pinned here, not only the logic
 * around them: both allowances off (KakaoTalk and finance/auth blocked), escapes always open.
 */
public class AppPolicyTests {

    private static final String BANK = "com.kbstar.kbbank";
    private static final String SETTINGS = "com.android.settings";

    @Test public void defaultsAreBothAllowancesOff() {
        AppPolicy p = AppPolicy.defaults();
        assertFalse(p.kakaoAllowed);
        assertFalse(p.financeAllowed);
        assertTrue(p.extraBlocked.isEmpty());
        assertTrue(p.isBlocked(AppPolicy.KAKAOTALK, false));
        assertTrue(p.isBlocked(BANK, false));
        assertFalse(p.isBlocked(SETTINGS, false));
    }

    @Test public void kakaoOffRefusesReadingAndOperatingAlike() {
        AppPolicy p = AppPolicy.defaults();
        for (String action : new String[] {"phone.screen", "camera.capture", "phone.tap",
                "phone.type", "phone.key", "phone.swipe", "phone.back", "phone.open",
                "TAP", "SEE", "BACK", "SCROLL", "TYPE", "ENTER"}) {
            assertEquals(action, "app_policy_blocked:com.kakao.talk",
                    p.refusalCode(action, AppPolicy.KAKAOTALK, false));
        }
    }

    @Test public void kakaoOnAllowsKakaoTalkOnly() {
        AppPolicy p = new AppPolicy(true, false, Collections.emptySet());
        assertNull(p.refusalCode("phone.screen", AppPolicy.KAKAOTALK, false));
        assertNull(p.refusalCode("phone.tap", AppPolicy.KAKAOTALK, false));
        // KakaoBank and KakaoPay are finance, not KakaoTalk; the toggle is not theirs.
        assertEquals("app_policy_blocked:com.kakaobank.channel",
                p.refusalCode("phone.tap", "com.kakaobank.channel", false));
        assertEquals("app_policy_blocked:com.kakaopay.app",
                p.refusalCode("phone.tap", "com.kakaopay.app", false));
    }

    @Test public void financeListCoversTheKnownShapes() {
        AppPolicy p = AppPolicy.defaults();
        for (String pkg : new String[] {BANK, "com.shinhan.sbanking", "com.kakaobank.channel",
                "com.kbankwith.smartbank", "viva.republica.toss", "com.samsung.android.spay",
                "com.sktelecom.tauth", "com.kt.ktauth", "com.lguplus.smartotp",
                "com.hyundaicard.appcard", "com.kiwoom.heromts", "com.samsungpop.android.mpop",
                "com.kbcard.kbkookmincard"}) {
            assertTrue(pkg, p.isBlocked(pkg, false));
        }
        // General apps stay open, including ones with finance screens inside them -
        // the documented best-effort gap, pinned so nobody "fixes" it by accident.
        assertFalse(p.isBlocked("com.nhn.android.search", false));
        assertFalse(p.isBlocked("com.android.chrome", false));
    }

    @Test public void financeOnOpensFinanceButNotKakao() {
        AppPolicy p = new AppPolicy(false, true, Collections.emptySet());
        assertNull(p.refusalCode("phone.screen", BANK, false));
        assertEquals("app_policy_blocked:com.kakao.talk",
                p.refusalCode("phone.screen", AppPolicy.KAKAOTALK, false));
    }

    @Test public void extraListAlwaysBlocksAndWinsOverToggles() {
        AppPolicy p = new AppPolicy(true, true,
                AppPolicy.parseExtra(" com.example.bank ,com.kakao.talk,, "));
        assertEquals(2, p.extraBlocked.size());
        assertTrue(p.isBlocked("com.example.bank", false));
        assertTrue("extra wins over the KakaoTalk toggle", p.isBlocked(AppPolicy.KAKAOTALK, false));
        assertFalse(p.isBlocked("com.example.bank2", false));   // exact, not a prefix
        assertTrue(AppPolicy.parseExtra(null).isEmpty());
        assertTrue(AppPolicy.parseExtra("  , ").isEmpty());
    }

    @Test public void escapesAreNeverRefused() {
        AppPolicy p = AppPolicy.defaults();
        for (String pkg : new String[] {AppPolicy.KAKAOTALK, BANK, AppPolicy.OWN_PACKAGE}) {
            for (String action : new String[] {"device.health", "device.guide",
                    "phone.home", "HOME", "WAIT"}) {
                assertNull(action + " in " + pkg, p.refusalCode(action, pkg, false));
            }
        }
    }

    @Test public void unknownPackageIsNotBlocked() {
        AppPolicy p = AppPolicy.defaults();
        assertNull(p.refusalCode("phone.tap", null, false));
        assertNull(p.refusalCode("phone.tap", "", false));
    }

    @Test public void ownPackageIsOffLimitsRemotelyButNotToALocalTest() {
        AppPolicy p = new AppPolicy(true, true, Collections.emptySet());
        // Even with everything else open: a remote command cannot tap the toggles.
        assertEquals("app_policy_blocked:" + AppPolicy.OWN_PACKAGE,
                p.refusalCode("phone.tap", AppPolicy.OWN_PACKAGE, false));
        assertNull("the in-app click test", p.refusalCode("phone.tap", AppPolicy.OWN_PACKAGE, true));
        // A local test lifts MuseDive only, never a blocked app.
        assertEquals("app_policy_blocked:com.kakao.talk",
                AppPolicy.defaults().refusalCode("TAP", AppPolicy.KAKAOTALK, true));
    }

    @Test public void refusalMessageLeadsWithTheCodeAndSaysDoNotRetry() {
        String m = AppPolicy.refusalMessage("app_policy_blocked:com.kakao.talk");
        assertTrue(m.startsWith("app_policy_blocked:com.kakao.talk - "));
        assertTrue(m.contains("do not retry"));
        assertTrue(m.contains("phone.home"));
    }
}
