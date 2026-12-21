package io.github.papilion.musedive.app;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Rect;
import android.os.SystemClock;
import android.provider.Settings;
import android.view.View;

/**
 * A 64 x 64 pixel avatar, drawn for this port, in four characters the user
 * can pick between in the app: Bubble Diver, Jelly, Whale Submarine and Robo
 * Diver (the default, and the launcher icon). The choice is stored and the
 * main screen and the overlay bubble both follow it at once; the launcher
 * icon stays Robo Diver either way. Sprites live in {@link AvatarSprites}.
 *
 * <p>Why not the standard avatar upstream shows: upstream does not keep it in
 * its repository either. ThirdParty/MusePixel/README.md fetches
 * {@code esp32/avatar/muse_pixel.c} from the Muse Gadget SDK at build time,
 * SHA-256 checked, and upstream's THIRD_PARTY_NOTICES.md lists that file under
 * "the SDK README's conditions" rather than Apache-2.0, and says plainly that
 * the SDK's Jollybot avatar is outside Apache-2.0. Porting that C drawing to
 * Java would copy an asset whose licence is not the code's licence, and
 * fetching it would put a network step and an attribution question into every
 * build. So these are original drawings, following the same display rules:
 * 64 x 64, scaled without interpolation, animated at 25 frames a second only
 * while on screen, still per state when motion is reduced. The upstream
 * drawing code was not read for this.
 *
 * <p>The picture is a pure function of mood and time
 * ({@link #frameAt(Mood, long, boolean)} then {@link #renderPixels}), so frame
 * choice is unit-testable without a device. The view only blits the result.
 */
public final class PixelAvatar extends View {

    public enum Mood { IDLE, LISTENING, THINKING, SPEAKING, WORKING, ERROR }

    /**
     * A pickable character: its sprite, plus where its eyes and mouth are, so
     * blinking, the speaking mouth and the thinking/error variants land on the
     * face of whichever character is showing. Backdrops are the colour behind
     * the eyes / mouth, used to close an eye without leaving half of it.
     */
    public enum Character {
        BUBBLE_DIVER("bubble-diver", "버블 다이버", "Bubble Diver",
                AvatarSprites.BUBBLE_DIVER_KEYS, AvatarSprites.BUBBLE_DIVER_PALETTE,
                AvatarSprites.BUBBLE_DIVER, 25, 39, 37, 42, 0xFFFFD9BE, 0xFFFFD9BE),
        JELLY("jelly", "젤리", "Jelly",
                AvatarSprites.JELLY_KEYS, AvatarSprites.JELLY_PALETTE,
                AvatarSprites.JELLY, 25, 39, 31, 36, 0xFFE3C6FF, 0xFFE3C6FF),
        WHALE("whale", "고래 잠수함", "Whale Submarine",
                AvatarSprites.WHALE_KEYS, AvatarSprites.WHALE_PALETTE,
                AvatarSprites.WHALE, 24, 40, 33, 38, 0xFF3B82C4, 0xFFFFF9EC),
        ROBO_DIVER("robo-diver", "로보 다이버", "Robo Diver",
                AvatarSprites.ROBO_DIVER_KEYS, AvatarSprites.ROBO_DIVER_PALETTE,
                AvatarSprites.ROBO_DIVER, 26, 38, 28, 34, 0xFF0D2B3A, 0xFF0D2B3A);

        static final Character DEFAULT = ROBO_DIVER;

        final String key;
        private final String ko, en, keys;
        private final int[] palette;
        private final String[][] sprites;
        final int eyeL, eyeR, eyeY, mouthY, eyeBackdrop, mouthBackdrop;

        Character(String key, String ko, String en, String keys, int[] palette,
                String[][] sprites, int eyeL, int eyeR, int eyeY, int mouthY,
                int eyeBackdrop, int mouthBackdrop) {
            this.key = key; this.ko = ko; this.en = en; this.keys = keys;
            this.palette = palette; this.sprites = sprites;
            this.eyeL = eyeL; this.eyeR = eyeR; this.eyeY = eyeY; this.mouthY = mouthY;
            this.eyeBackdrop = eyeBackdrop; this.mouthBackdrop = mouthBackdrop;
        }

        public String displayName() { return Ui.s(ko, en); }

        /** Unknown or missing keys are the default, never a crash on an old pref. */
        static Character fromKey(String key) {
            for (Character c : values()) if (c.key.equals(key)) return c;
            return DEFAULT;
        }

        int colour(char ch) {
            int i = keys.indexOf(ch);
            return i < 0 ? 0 : palette[i];
        }
    }

    private static final String PREFS = "settings";
    private static final String PREF_CHARACTER = "avatar_character";

    /** The stored choice; Robo Diver until the user picks another. */
    public static Character selected(Context ctx) {
        return Character.fromKey(ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .getString(PREF_CHARACTER, null));
    }

    public static void save(Context ctx, Character c) {
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
                .putString(PREF_CHARACTER, c.key).apply();
    }

    static final int GRID = 64;
    private static final long FRAME_MS = 40;   // 25 fps, as the style sheet asks

    private Mood mood = Mood.IDLE;
    private Character character;
    private long moodSince = SystemClock.uptimeMillis();
    private Boolean reducedOverride;
    private final Bitmap bitmap = Bitmap.createBitmap(GRID, GRID, Bitmap.Config.ARGB_8888);
    private final Paint paint = new Paint();
    private final Rect dst = new Rect();

    public PixelAvatar(Context context) {
        super(context);
        character = selected(context);
        paint.setFilterBitmap(false);   // pixels stay square
        paint.setAntiAlias(false);
        setContentDescription(label(mood));
    }

    public void setMood(Mood m) {
        if (m == null || m == mood) return;
        mood = m;
        moodSince = SystemClock.uptimeMillis();
        setContentDescription(label(m));
        invalidate();
    }

    public Mood mood() {
        return mood;
    }

    public void setCharacter(Character c) {
        if (c == null || c == character) return;
        character = c;
        invalidate();
    }

    public Character character() {
        return character;
    }

    /** Force still frames (or animation); null goes back to the system setting. */
    public void setReducedMotion(Boolean reduced) {
        reducedOverride = reduced;
        invalidate();
    }

    private boolean reducedMotion() {
        if (reducedOverride != null) return reducedOverride;
        // Android has no single "reduce motion" switch; animator duration 0 is
        // what the accessibility "remove animations" setting sets.
        return Settings.Global.getFloat(getContext().getContentResolver(),
                Settings.Global.ANIMATOR_DURATION_SCALE, 1f) == 0f;
    }

    static String label(Mood m) {
        switch (m) {
            case LISTENING: return Ui.s("듣는 중", "Listening");
            case THINKING: return Ui.s("생각 중", "Thinking");
            case SPEAKING: return Ui.s("말하는 중", "Speaking");
            case WORKING: return Ui.s("작업 중", "Working");
            case ERROR: return Ui.s("오류", "Error");
            default: return Ui.s("대기 중", "Idle");
        }
    }

    @Override protected void onDraw(Canvas canvas) {
        boolean reduced = reducedMotion();
        long elapsed = SystemClock.uptimeMillis() - moodSince;
        int[] pixels = renderPixels(character, mood, frameAt(mood, elapsed, reduced));
        bitmap.setPixels(pixels, 0, GRID, 0, 0, GRID, GRID);
        int side = Math.min(getWidth() - getPaddingLeft() - getPaddingRight(),
                getHeight() - getPaddingTop() - getPaddingBottom());
        if (side <= 0) return;
        int left = getPaddingLeft() + (getWidth() - getPaddingLeft() - getPaddingRight() - side) / 2;
        int top = getPaddingTop() + (getHeight() - getPaddingTop() - getPaddingBottom() - side) / 2;
        dst.set(left, top, left + side, top + side);
        canvas.drawBitmap(bitmap, null, dst, paint);
        // Animate only while attached and visible; onDraw is not called
        // otherwise, so a hidden avatar costs nothing and needs no timer.
        if (!reduced && isAttachedToWindow() && getVisibility() == VISIBLE
                && getWindowVisibility() == VISIBLE) {
            postInvalidateDelayed(FRAME_MS);
        }
    }

    @Override protected void onAttachedToWindow() {
        super.onAttachedToWindow();
        invalidate();
    }

    @Override protected void onVisibilityChanged(View changed, int visibility) {
        super.onVisibilityChanged(changed, visibility);
        if (visibility == VISIBLE) invalidate();
    }

    // ------------------------------------------------------------ frame choice

    /** Everything that moves, resolved for one instant. Pure data. */
    static final class Frame {
        int bob;            // whole helmet, -1..1 px
        int eyeX, eyeY;     // gaze offset
        boolean blink;
        int mouth;          // 0 closed .. 3 wide open
        int dots;           // thinking dots lit, 0..3
        int phase;          // free-running counter for bubbles / bars / rim
        boolean lampOn;
    }

    /**
     * The frame for a mood at an elapsed time. Deterministic, no clock of its
     * own. Reduced motion returns one still, readable frame per mood: eyes
     * open, lamp lit, thinking dots all on, speaking mouth half open.
     */
    static Frame frameAt(Mood mood, long elapsedMs, boolean reduced) {
        Frame f = new Frame();
        long t = Math.max(0, elapsedMs);
        if (reduced) {
            f.lampOn = true;
            f.dots = 3;
            f.mouth = mood == Mood.SPEAKING ? 2 : 0;
            f.eyeY = mood == Mood.WORKING ? 2 : mood == Mood.THINKING ? -2 : 0;
            f.eyeX = mood == Mood.THINKING ? 2 : 0;
            f.phase = 6;
            return f;
        }
        f.phase = (int) (t / FRAME_MS);
        // Breathing bob: slow when idle, quicker when busy, none on error.
        long bobPeriod = mood == Mood.IDLE ? 3200 : 1600;
        if (mood != Mood.ERROR) {
            double a = (t % bobPeriod) * 2 * Math.PI / bobPeriod;
            f.bob = (int) Math.round(Math.sin(a));
        }
        // Blink about every 3.7 s for 140 ms, except when the eyes are the
        // message (error crosses, listening wide eyes blink half as often).
        long blinkPeriod = mood == Mood.LISTENING ? 7400 : 3700;
        f.blink = mood != Mood.ERROR && (t % blinkPeriod) < 140 && t > 200;
        f.lampOn = true;
        switch (mood) {
            case LISTENING:
                f.lampOn = (t % 1000) < 700;            // soft pulse
                break;
            case THINKING:
                f.eyeY = -2;
                f.eyeX = (int) ((t / 900) % 3) - 1;     // gaze drifts -1,0,1
                f.eyeX *= 2;
                f.dots = (int) ((t / 380) % 4);         // 0..3, then rest
                f.mouth = 1;
                break;
            case SPEAKING: {
                // Irregular on purpose: two incommensurate steps read as speech,
                // a metronome does not. Never fully shut for long.
                int a = (int) ((t / 130) % 4);
                int b = (int) ((t / 310) % 3);
                f.mouth = Math.min(3, Math.abs(a - b) + (a == 0 ? 0 : 1));
                break;
            }
            case WORKING:
                f.eyeY = 2;
                f.eyeX = (int) ((t / 500) % 3) - 1;
                f.lampOn = (t % 600) < 400;
                break;
            case ERROR:
                f.lampOn = (t % 800) < 500;
                f.bob = (t < 600) ? (int) ((t / 75) % 2) * 2 - 1 : 0;  // short shudder
                break;
            default:
                break;
        }
        return f;
    }

    // ---------------------------------------------------------------- drawing

    private static final int ORANGE = 0xFFFF5B14;
    private static final int RED = 0xFFF03A2E;
    private static final int GREEN = 0xFF31C66B;
    private static final int INK = 0xFF172336;
    private static final int BUBBLE = 0xFF8FE3F2;
    private static final int LED = 0xFF35E0C8;

    /** The mood's accent: thought dots, the error badge, the old lamp colours. */
    static int lampColour(Mood mood) {
        switch (mood) {
            case ERROR: return RED;
            case THINKING: case SPEAKING: case WORKING: return ORANGE;
            default: return GREEN;
        }
    }

    /** The default character, for callers that do not care which is picked. */
    static int[] renderPixels(Mood mood, Frame f) {
        return renderPixels(Character.DEFAULT, mood, f);
    }

    /**
     * The 64 x 64 ARGB picture, transparent outside the character. Four moods
     * are drawn sprites; thinking and error are variants of the idle sprite
     * (a thought cloud counting dots and a small "o" mouth; crossed eyes, a
     * wavy mouth and a red badge), so every character gets them in its own
     * face coordinates. Animation is the bob, rising bubbles in the empty
     * water, blinking, and a speaking mouth in three steps copied from the
     * idle / listening / speaking sprites.
     */
    static int[] renderPixels(Character c, Mood mood, Frame f) {
        int[] p = new int[GRID * GRID];
        int base;
        switch (mood) {
            case LISTENING: base = AvatarSprites.LISTENING; break;
            case SPEAKING: base = AvatarSprites.SPEAKING; break;
            case WORKING: base = AvatarSprites.WORKING; break;
            default: base = AvatarSprites.IDLE; break;   // idle, thinking, error
        }
        int dy = f.bob;
        blit(p, c, base, dy);
        bubbles(p, mood, f);
        if (mood == Mood.SPEAKING && f.mouth < 2) {
            // Closed / half-open steps of the same face, not a second drawing.
            copyMouth(p, c, f.mouth == 0 ? AvatarSprites.IDLE : AvatarSprites.LISTENING, dy);
        } else if (mood == Mood.THINKING) {
            copyMouth(p, c, AvatarSprites.LISTENING, dy);   // the small "o"
            thoughtCloud(p, f);
        } else if (mood == Mood.ERROR) {
            crossEyes(p, c, dy);
            wavyMouth(p, c, dy);
            errorBadge(p);
        }
        if (f.blink && mood != Mood.ERROR) blink(p, c, dy);
        return p;
    }

    private static void blit(int[] p, Character c, int sprite, int dy) {
        String[] rows = c.sprites[sprite];
        for (int y = 0; y < GRID; y++) {
            String row = rows[y];
            for (int x = 0; x < GRID; x++) {
                char ch = row.charAt(x);
                if (ch != '.') px(p, x, y + dy, c.colour(ch));
            }
        }
    }

    /** The mouth box of another sprite of the same character, in place. */
    private static void copyMouth(int[] p, Character c, int sprite, int dy) {
        String[] rows = c.sprites[sprite];
        for (int y = c.mouthY - 2; y <= c.mouthY + 7; y++) {
            for (int x = 27; x <= 37; x++) {
                char ch = rows[y].charAt(x);
                px(p, x, y + dy, ch == '.' ? c.mouthBackdrop : c.colour(ch));
            }
        }
    }

    private static void blink(int[] p, Character c, int dy) {
        for (int cx : new int[] {c.eyeL, c.eyeR}) {
            ellipse(p, cx, c.eyeY + dy, 4, 5, c.eyeBackdrop);
            int ink = c == Character.ROBO_DIVER ? LED : INK;
            rect(p, cx - 3, c.eyeY + dy + 1, 7, 1, ink);
            px(p, cx - 3, c.eyeY + dy, ink);
            px(p, cx + 3, c.eyeY + dy, ink);
        }
    }

    private static void crossEyes(int[] p, Character c, int dy) {
        for (int cx : new int[] {c.eyeL, c.eyeR}) {
            ellipse(p, cx, c.eyeY + dy, 4, 5, c.eyeBackdrop);
            for (int i = -3; i <= 3; i++) {
                px(p, cx + i, c.eyeY + dy + i, RED);
                px(p, cx + i, c.eyeY + dy - i, RED);
                px(p, cx + i + 1, c.eyeY + dy + i, RED);
                px(p, cx + i + 1, c.eyeY + dy - i, RED);
            }
        }
    }

    private static void wavyMouth(int[] p, Character c, int dy) {
        rect(p, 27, c.mouthY - 2 + dy, 11, 8, c.mouthBackdrop);
        for (int x = 27; x <= 37; x++) {
            px(p, x, c.mouthY + 2 + dy + ((x % 4 < 2) ? 0 : 1), RED);
            px(p, x, c.mouthY + 3 + dy + ((x % 4 < 2) ? 0 : 1), RED);
        }
    }

    private static void thoughtCloud(int[] p, Frame f) {
        disc(p, 43, 16, 2, 0xFFFFFFFF);
        disc(p, 47, 12, 3, 0xFFFFFFFF);
        ellipse(p, 54, 7, 9, 6, INK);
        ellipse(p, 54, 7, 8, 5, 0xFFFFFFFF);
        for (int i = 0; i < 3; i++) {
            disc(p, 49 + i * 5, 7, 1, i < f.dots ? ORANGE : 0xFFCBCBC6);
        }
    }

    private static void errorBadge(int[] p) {
        disc(p, 56, 8, 7, INK);
        disc(p, 56, 8, 6, RED);
        rect(p, 55, 4, 2, 6, 0xFFFFFFFF);
        rect(p, 55, 11, 2, 2, 0xFFFFFFFF);
    }

    /** Rising bubbles, only in water the sprite left empty. */
    private static void bubbles(int[] p, Mood mood, Frame f) {
        if (mood == Mood.ERROR) return;
        int speed = mood == Mood.WORKING ? 2 : 1;
        int count = mood == Mood.IDLE ? 3 : 5;
        for (int i = 0; i < count; i++) {
            int lane = (i % 2 == 0) ? 2 + (i * 2) % 4 : 58 + (i * 3) % 4;
            int y = 60 - (int) ((f.phase * speed + i * 13) % 56);
            int r = 1 + (i % 2);
            for (int j = y - r; j <= y + r; j++) {
                for (int x = lane - r; x <= lane + r; x++) {
                    int d = (x - lane) * (x - lane) + (j - y) * (j - y);
                    if (d <= r * r + 1 && d > r * r / 2
                            && x >= 0 && x < GRID && j >= 0 && j < GRID
                            && p[j * GRID + x] == 0) {
                        p[j * GRID + x] = BUBBLE;
                    }
                }
            }
        }
    }

    // ------------------------------------------------------------- primitives

    private static void px(int[] p, int x, int y, int colour) {
        if (x >= 0 && x < GRID && y >= 0 && y < GRID) p[y * GRID + x] = colour;
    }

    private static void rect(int[] p, int x, int y, int w, int h, int colour) {
        for (int j = y; j < y + h; j++) for (int i = x; i < x + w; i++) px(p, i, j, colour);
    }

    private static void disc(int[] p, int cx, int cy, int r, int colour) {
        ellipse(p, cx, cy, r, r, colour);
    }

    private static void ellipse(int[] p, int cx, int cy, int rx, int ry, int colour) {
        for (int y = cy - ry; y <= cy + ry; y++) {
            for (int x = cx - rx; x <= cx + rx; x++) {
                double dx = (double) (x - cx) / rx, dyy = (double) (y - cy) / ry;
                if (dx * dx + dyy * dyy <= 1.0) px(p, x, y, colour);
            }
        }
    }
}
