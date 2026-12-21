package io.github.papilion.musedive.core;

import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.Set;

/**
 * Which apps Muse may see and operate, as set by the user on this phone.
 *
 * <p>Pure logic, no Android types, so the defaults and every refusal are unit-tested.
 * {@link AppPolicyStore} reads and writes it; the settings screen is the only writer.
 * No gadget command carries a policy field, and MuseDive's own package is blocked
 * for remote commands, so a command cannot tap its own way into these toggles either.
 * The one exception is a test the user pressed in the app ({@code AppState.runLocally}),
 * which may touch MuseDive itself — that is what the click test is — but is still
 * refused in every other blocked app.
 *
 * <p>Defaults are for a main phone, not a test device: KakaoTalk is <b>off</b> until
 * the user turns it on (automation can get a Kakao account restricted, and KakaoPay
 * lives inside KakaoTalk), and known Korean finance/auth apps are <b>off</b> too
 * (blocked) until the user allows them. Both toggles point the same way — allow —
 * and both ship off, so off always means blocked. Blocked means blocked both ways: no taps, typing or
 * keys, and no screen reading either — neither texts nor a screenshot.
 *
 * <p>The finance list is best-effort and representative, not complete. It holds
 * package names and finance-only vendor prefixes checked against the apps' store
 * listings; a bank, card or brokerage that is not here, a renamed package, or a
 * finance screen inside a general app (Naver Pay inside Naver, for one) is not
 * caught. The user's own extra list is the way to close a gap they know about, and
 * it applies whatever the two toggles say.
 *
 * <p>Escape actions are never refused: {@code device.health}, {@code device.guide},
 * {@code phone.home} and the plan verbs HOME and WAIT. Refusing Home would strand the
 * agent in the blocked app; health and the guide touch nothing. An unknown foreground
 * package (no accessibility root, mid-transition) is not blocked here — the command
 * then fails or answers on its own terms, which the docs state plainly rather than
 * pretending this check is airtight. It is a user setting enforced in the open, not
 * a sandbox and not stealth: the persistent notification and start/stop are unchanged.
 */
public final class AppPolicy {

    public static final String KAKAOTALK = "com.kakao.talk";
    public static final String OWN_PACKAGE = "io.github.papilion.musedive";
    public static final String BLOCKED_CODE = "app_policy_blocked";

    /** Exact finance/auth packages: payments, PASS identity apps, Samsung Pay. */
    private static final Set<String> FINANCE_PACKAGES = new LinkedHashSet<>();
    /** Finance-only vendor prefixes, so a bank's sibling apps ride along. */
    private static final String[] FINANCE_PREFIXES = {
            "com.kbstar.",          // KB국민은행 (KB스타뱅킹 com.kbstar.kbbank)
            "com.kbcard.",          // KB국민카드
            "com.shinhan.",         // 신한은행 (슈퍼SOL com.shinhan.sbanking)
            "com.shinhancard.",     // 신한카드
            "com.wooribank.",       // 우리은행
            "com.hanabank.",        // 하나은행
            "com.kakaobank.",       // 카카오뱅크 (com.kakaobank.channel)
            "com.kakaopay.",        // 카카오페이 (com.kakaopay.app)
            "com.kbankwith.",       // 케이뱅크 (com.kbankwith.smartbank)
            "com.samsungpop.",      // 삼성증권 mPOP
            "kr.co.samsungcard.",   // 삼성카드
            "com.hyundaicard.",     // 현대카드 (com.hyundaicard.appcard)
            "com.kiwoom.",          // 키움증권 (영웅문S com.kiwoom.heromts)
    };
    static {
        FINANCE_PACKAGES.add("viva.republica.toss");        // 토스 (토스뱅크·토스증권 포함)
        FINANCE_PACKAGES.add("com.samsung.android.spay");   // Samsung Pay / 삼성월렛
        FINANCE_PACKAGES.add("com.sktelecom.tauth");        // PASS by SKT
        FINANCE_PACKAGES.add("com.kt.ktauth");              // PASS by KT
        FINANCE_PACKAGES.add("com.lguplus.smartotp");       // PASS by U+
        FINANCE_PACKAGES.add("com.nhnent.payapp");          // PAYCO
        FINANCE_PACKAGES.add("com.google.android.apps.authenticator2"); // Google OTP
    }

    public final boolean kakaoAllowed;
    public final boolean financeAllowed;
    /** Extra packages the user named; blocked whatever the toggles say. */
    public final Set<String> extraBlocked;

    public AppPolicy(boolean kakaoAllowed, boolean financeAllowed, Set<String> extraBlocked) {
        this.kakaoAllowed = kakaoAllowed;
        this.financeAllowed = financeAllowed;
        this.extraBlocked = extraBlocked == null
                ? Collections.emptySet()
                : Collections.unmodifiableSet(new LinkedHashSet<>(extraBlocked));
    }

    /** Both allowances off (KakaoTalk and finance/auth blocked), nothing extra. */
    public static AppPolicy defaults() {
        return new AppPolicy(false, false, Collections.emptySet());
    }

    /** Comma-separated package names as typed in settings; blanks dropped, case kept. */
    public static Set<String> parseExtra(String text) {
        Set<String> out = new LinkedHashSet<>();
        if (text == null) return out;
        for (String part : text.split(",")) {
            String pkg = part.trim();
            if (!pkg.isEmpty()) out.add(pkg);
        }
        return out;
    }

    public static boolean isFinance(String pkg) {
        if (pkg == null) return false;
        if (FINANCE_PACKAGES.contains(pkg)) return true;
        for (String prefix : FINANCE_PREFIXES) if (pkg.startsWith(prefix)) return true;
        return false;
    }

    /**
     * Whether this package is off limits. {@code localTest} is a test the user pressed
     * in the app; it lifts only MuseDive's own package, nothing else.
     */
    public boolean isBlocked(String pkg, boolean localTest) {
        if (pkg == null || pkg.isEmpty()) return false;   // unknown: see the class note
        if (extraBlocked.contains(pkg)) return true;
        if (OWN_PACKAGE.equals(pkg)) return !localTest;
        if (KAKAOTALK.equals(pkg)) return !kakaoAllowed;
        return !financeAllowed && isFinance(pkg);
    }

    /** Actions that are always allowed, so a blocked app is never a trap. */
    public static boolean isEscape(String action) {
        return "device.health".equals(action) || "device.guide".equals(action)
                || "phone.home".equals(action) || "HOME".equals(action)
                || "WAIT".equals(action);
    }

    /**
     * The refusal code for running {@code action} (a command name, or a plan verb)
     * against {@code pkg} — the foreground package, or the target package for an
     * open — or null when it may run.
     */
    public String refusalCode(String action, String pkg, boolean localTest) {
        if (isEscape(action) || !isBlocked(pkg, localTest)) return null;
        return BLOCKED_CODE + ":" + pkg;
    }

    /** The error an agent sees: the code first, then what it must not do next. */
    public static String refusalMessage(String code) {
        return code + " - the user has blocked this app in MuseDive's app operation "
                + "policy on the phone, for screen reading as well as taps and typing. "
                + "This is a user setting, not an error to retry: do not retry, do not "
                + "work around it through another command or app, and do not ask the "
                + "phone to change it. Tell the user instead. phone.home, device.health "
                + "and device.guide still work.";
    }
}
