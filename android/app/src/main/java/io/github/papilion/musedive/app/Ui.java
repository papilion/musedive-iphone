package io.github.papilion.musedive.app;

import android.content.Context;
import android.content.res.Configuration;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.text.InputType;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import java.util.Locale;

/**
 * Programmatic views in upstream's Instrument style (docs/DESIGN.md), kept plain:
 * grey body, one black display surface, orange only for the primary action and
 * red for stop, green lamps for done. Colours and radii are the documented ones.
 * The pixel avatar on the display surface is an original drawing for this port
 * (PixelAvatar says why it is not upstream's); haptics beyond the bubble's long
 * press are not ported.
 *
 * <p>Korean is the default language of this port. {@link #s(String, String)} picks
 * the English text only on an English device — a deliberately small substitute
 * for full string resources, since the UI is built in code.
 */
final class Ui {

    private Ui() { }

    static boolean english() {
        return "en".equals(Locale.getDefault().getLanguage());
    }

    static String s(String ko, String en) {
        return english() ? en : ko;
    }

    static boolean dark(Context c) {
        return (c.getResources().getConfiguration().uiMode & Configuration.UI_MODE_NIGHT_MASK)
                == Configuration.UI_MODE_NIGHT_YES;
    }

    static int body(Context c) { return dark(c) ? 0xFF121212 : 0xFFE4E4E1; }
    static int module(Context c) { return dark(c) ? 0xFF1C1C1C : 0xFFEFEFEC; }
    static int key(Context c) { return dark(c) ? 0xFF262626 : 0xFFF7F7F5; }
    static int border(Context c) { return dark(c) ? 0xFF2E2E2E : 0xFFCBCBC6; }
    static int ink(Context c) { return dark(c) ? 0xFFF2F2F2 : 0xFF111111; }
    static int ink2(Context c) { return dark(c) ? 0xFFB8B8B5 : 0xFF535351; }

    static final int ORANGE = 0xFFFF5B14;
    static final int RED = 0xFFF03A2E;
    static final int GREEN = 0xFF31C66B;
    static final int DISPLAY = 0xFF000000;

    static int dp(Context c, int v) {
        return Math.round(v * c.getResources().getDisplayMetrics().density);
    }

    static GradientDrawable rounded(Context c, int fill, int radiusDp, int stroke) {
        GradientDrawable d = new GradientDrawable();
        d.setColor(fill);
        d.setCornerRadius(dp(c, radiusDp));
        if (stroke != 0) d.setStroke(Math.max(1, dp(c, 1)), stroke);
        return d;
    }

    static LinearLayout column(Context c) {
        LinearLayout l = new LinearLayout(c);
        l.setOrientation(LinearLayout.VERTICAL);
        return l;
    }

    static ScrollView screen(Context c, LinearLayout content) {
        content.setPadding(dp(c, 24), dp(c, 24), dp(c, 24), dp(c, 32));
        ScrollView sv = new ScrollView(c);
        sv.setBackgroundColor(body(c));
        sv.setFillViewport(true);
        sv.addView(content, new ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        return sv;
    }

    static LinearLayout.LayoutParams row(Context c, int topDp) {
        LinearLayout.LayoutParams p = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        p.topMargin = dp(c, topDp);
        return p;
    }

    static TextView title(Context c, String text) {
        TextView t = new TextView(c);
        t.setText(text);
        t.setTextSize(24);
        t.setTypeface(Typeface.DEFAULT_BOLD);
        t.setTextColor(ink(c));
        return t;
    }

    /** Short lowercase monospace label, as the style sheet asks. */
    static TextView monoLabel(Context c, String text) {
        TextView t = new TextView(c);
        t.setText(text);
        t.setTextSize(12);
        t.setTypeface(Typeface.MONOSPACE);
        t.setTextColor(ink2(c));
        return t;
    }

    static TextView text(Context c, String s) {
        TextView t = new TextView(c);
        t.setText(s);
        t.setTextSize(15);
        t.setLineSpacing(0, 1.15f);
        t.setTextColor(ink(c));
        return t;
    }

    static TextView caption(Context c, String s) {
        TextView t = text(c, s);
        t.setTextSize(13);
        t.setTextColor(ink2(c));
        return t;
    }


    static LinearLayout moduleBox(Context c) {
        LinearLayout l = column(c);
        l.setBackground(rounded(c, module(c), 14, border(c)));
        l.setPadding(dp(c, 16), dp(c, 16), dp(c, 16), dp(c, 16));
        return l;
    }

    static Button button(Context c, String label, View.OnClickListener onClick) {
        return keyButton(c, label, key(c), ink(c), onClick);
    }

    static Button primary(Context c, String label, View.OnClickListener onClick) {
        return keyButton(c, label, ORANGE, 0xFF111111, onClick);
    }

    static Button stopButton(Context c, String label, View.OnClickListener onClick) {
        return keyButton(c, label, RED, 0xFF111111, onClick);
    }

    private static Button keyButton(Context c, String label, int fill, int fg,
            View.OnClickListener onClick) {
        Button b = new Button(c);
        b.setText(label);
        b.setAllCaps(false);
        b.setTextSize(16);
        b.setTypeface(Typeface.DEFAULT_BOLD);
        b.setTextColor(fg);
        b.setBackground(rounded(c, fill, 10, border(c)));
        b.setMinHeight(dp(c, 52));
        b.setPadding(dp(c, 16), dp(c, 10), dp(c, 16), dp(c, 10));
        b.setOnClickListener(onClick);
        return b;
    }

    static EditText field(Context c, String hint, boolean secret, boolean multiline) {
        EditText e = new EditText(c);
        e.setHint(hint);
        e.setTextSize(15);
        e.setTextColor(ink(c));
        e.setHintTextColor(ink2(c));
        e.setBackground(rounded(c, key(c), 10, border(c)));
        e.setPadding(dp(c, 14), dp(c, 12), dp(c, 14), dp(c, 12));
        e.setGravity(multiline ? Gravity.TOP : Gravity.CENTER_VERTICAL);
        int type = InputType.TYPE_CLASS_TEXT;
        if (secret) type |= InputType.TYPE_TEXT_VARIATION_PASSWORD;
        if (multiline) type |= InputType.TYPE_TEXT_FLAG_MULTI_LINE;
        e.setInputType(type);
        if (multiline) e.setMinLines(4);
        e.setSingleLine(!multiline);
        return e;
    }

    /** Checklist row: number, lamp, title, detail, optional action button. */
    static View checkRow(Context c, int number, boolean done, String title, String detail,
            String actionLabel, View.OnClickListener action) {
        LinearLayout box = moduleBox(c);
        TextView head = new TextView(c);
        head.setText(String.format(Locale.US, "%02d  %s  %s", number, done ? "●" : "○", title));
        head.setTextSize(16);
        head.setTypeface(Typeface.DEFAULT_BOLD);
        head.setTextColor(done ? 0xFF21854D : ink(c));
        head.setContentDescription(title + (done ? s(" 완료", " done") : s(" 미완료", " not done")));
        box.addView(head);
        TextView d = caption(c, detail);
        box.addView(d, row(c, 4));
        if (actionLabel != null) {
            box.addView(button(c, actionLabel, action), row(c, 10));
        }
        return box;
    }
}
