package io.github.papilion.musedive.core;

import android.content.Context;
import android.content.SharedPreferences;

/**
 * The {@link AppPolicy} on this device, in the same private "settings" preferences
 * as the avatar choice. Device-local only: never sent anywhere, and written only by
 * the settings screen. No command path calls {@link #save} — a gadget command has
 * no policy field to carry, and MuseDive's own package is blocked for remote
 * commands, so the toggles cannot be tapped from the other end either.
 *
 * <p>Read fresh on every check rather than cached, so flipping a toggle takes effect
 * on the next command without restarting anything.
 */
public final class AppPolicyStore {

    private static final String PREFS = "settings";
    private static final String KAKAO = "policy_kakao_allowed";
    private static final String FINANCE = "policy_finance_allowed";
    private static final String EXTRA = "policy_extra_blocked";

    private AppPolicyStore() {}

    public static AppPolicy load(Context ctx) {
        if (ctx == null) return AppPolicy.defaults();
        SharedPreferences prefs = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        AppPolicy d = AppPolicy.defaults();
        return new AppPolicy(
                prefs.getBoolean(KAKAO, d.kakaoAllowed),
                prefs.getBoolean(FINANCE, d.financeAllowed),
                AppPolicy.parseExtra(prefs.getString(EXTRA, "")));
    }

    /** The extra list exactly as the user typed it, for the settings field. */
    public static String extraText(Context ctx) {
        return ctx == null ? ""
                : ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(EXTRA, "");
    }

    /** Settings screen only. */
    public static void save(Context ctx, boolean kakaoAllowed, boolean financeAllowed,
                            String extraText) {
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
                .putBoolean(KAKAO, kakaoAllowed)
                .putBoolean(FINANCE, financeAllowed)
                .putString(EXTRA, extraText == null ? "" : extraText.trim())
                .apply();
    }

    /**
     * The refusal code for {@code action} against {@code pkg} right now, or null.
     * One door for every caller, so the local-test rule cannot drift between them.
     */
    public static String refusalCode(Context ctx, String action, String pkg) {
        return load(ctx).refusalCode(action, pkg, AppState.isLocalTest());
    }
}
