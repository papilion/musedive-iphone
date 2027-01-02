package io.github.papilion.musedive.phone;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;

import org.junit.Test;

/**
 * The SEE rules over accessibility items: a step is confirmed by what is new, never by
 * the row that was tapped still sitting there. Screens are 1080x2400 unless said.
 */
public class ScreenLogicTests {

    private static ScreenLogic.Item item(String text, int x, int y) {
        return ScreenLogic.Item.text(text, x, y, 400, 60);
    }

    private static ScreenLogic.Snapshot screen(String pkg, ScreenLogic.Item... items) {
        return new ScreenLogic.Snapshot(new ArrayList<>(Arrays.asList(items)), 1080, 2400, pkg, 0);
    }

    private static ScreenLogic.Snapshot screen(ScreenLogic.Item... items) {
        return screen("com.android.settings", items);
    }

    /** A settings list: a title and rows every 150 px from y=600. */
    private static List<ScreenLogic.Item> list(String... rows) {
        List<ScreenLogic.Item> items = new ArrayList<>();
        items.add(item("설정", 200, 300));
        for (int i = 0; i < rows.length; i++) items.add(item(rows[i], 400, 600 + i * 150));
        return items;
    }

    private static ScreenLogic.Snapshot of(List<ScreenLogic.Item> items) {
        return new ScreenLogic.Snapshot(items, 1080, 2400, "com.android.settings", 0);
    }

    private static List<String> labels(String... labels) { return Arrays.asList(labels); }

    @Test
    public void folding() {
        assertEquals("battery health", ScreenLogic.fold("  BaTTery   Health "));
        assertEquals("battery 100%", ScreenLogic.fold("Ｂａｔｔｅｒｙ　１００％"));
        assertEquals("설정", ScreenLogic.fold(" 설정 "));
        assertEquals("", ScreenLogic.fold(null));
        assertEquals("일반", ScreenLogic.withoutEdgeSymbols("일반 ›"));
        assertEquals("배터리", ScreenLogic.withoutEdgeSymbols("• 배터리"));
        assertEquals("+", ScreenLogic.withoutEdgeSymbols("+"));
        assertEquals("calculator+", ScreenLogic.withoutEdgeSymbols("calculator+"));
    }

    @Test
    public void exactIsSpelledOutAndPartialIsOnlyForDirectTaps() {
        ScreenLogic.Snapshot s = screen(item("배터리", 400, 600), item("배터리 사용량", 400, 750),
                item("일반 ›", 400, 900), item("보내기", 400, 1050));
        assertEquals(1, ScreenLogic.exactMatches(s, labels("배터리")).size());
        assertEquals(1, ScreenLogic.exactMatches(s, labels("일반")).size());
        assertEquals(0, ScreenLogic.exactMatches(s, labels("배터")).size());
        assertEquals(0, ScreenLogic.exactMatches(s, labels("보내")).size());
        // phone.tap may be partial, and an exact match still wins over the longer row.
        assertEquals(1, ScreenLogic.labelMatches(s, "배터리").size());
        assertEquals(2, ScreenLogic.labelMatches(s, "배터").size());
        assertTrue(ScreenLogic.labelMatches(s, "").isEmpty());
    }

    @Test
    public void aRowAndItsTextAreOneSighting() {
        ScreenLogic.Item row = new ScreenLogic.Item("배터리", 540, 600, 1080, 150, true, false, false,
                true, false, false, false, false, true, null);
        ScreenLogic.Item text = item("배터리", 300, 600);
        ScreenLogic.Item elsewhere = item("배터리", 300, 1500);
        List<ScreenLogic.Item> distinct = ScreenLogic.distinctSightings(
                Arrays.asList(text, row), 1080, 2400);
        assertEquals(1, distinct.size());
        assertTrue("the clickable sighting is the useful one", distinct.get(0).clickable);
        assertEquals(2, ScreenLogic.distinctSightings(Arrays.asList(text, row, elsewhere), 1080, 2400).size());
        // Two empty fields are two fields.
        ScreenLogic.Item a = new ScreenLogic.Item("", 540, 600, 900, 120, true, true, false, true,
                false, false, false, false, false, null);
        ScreenLogic.Item b = new ScreenLogic.Item("", 540, 800, 900, 120, true, true, false, true,
                false, false, false, false, false, null);
        assertEquals(2, ScreenLogic.distinctSightings(Arrays.asList(a, b), 1080, 2400).size());
    }

    @Test
    public void changeShare() {
        ScreenLogic.Snapshot before = of(list("연결", "소리", "알림", "배터리", "디스플레이", "보안"));
        assertEquals(0.0, ScreenLogic.changedShare(before, before), 0.0001);
        assertFalse(ScreenLogic.screenChanged(before, before));
        // Another app in front is another screen, whatever the words are.
        assertEquals(1.0, ScreenLogic.changedShare(before,
                screen("com.example.other", item("설정", 200, 300))), 0.0001);
        // The status bar clock is not a change of page.
        List<ScreenLogic.Item> ticked = list("연결", "소리", "알림", "배터리", "디스플레이", "보안");
        ticked.add(item("10:06", 100, 60));
        List<ScreenLogic.Item> earlier = list("연결", "소리", "알림", "배터리", "디스플레이", "보안");
        earlier.add(item("10:05", 100, 60));
        assertEquals(0.0, ScreenLogic.changedShare(of(earlier), of(ticked)), 0.0001);
        // The same words scrolled up are a moved list.
        List<ScreenLogic.Item> scrolled = new ArrayList<>();
        for (ScreenLogic.Item i : list("연결", "소리", "알림", "배터리", "디스플레이", "보안")) {
            scrolled.add(ScreenLogic.Item.text(i.text, i.x, i.y - 450, i.w, i.h));
        }
        assertTrue(ScreenLogic.changedShare(before, of(scrolled)) > ScreenLogic.STROKE_MOVED);
        assertEquals(1.0, ScreenLogic.changedShare(before, of(new ArrayList<>())), 0.0001);
        assertEquals(0.0, ScreenLogic.changedShare(of(new ArrayList<>()), of(new ArrayList<>())), 0.0001);
    }

    @Test
    public void seeWithNothingDoneYet() {
        ScreenLogic.Snapshot s = of(list("연결", "배터리"));
        assertTrue(ScreenLogic.seeSatisfied(labels("배터리", "Battery"), s, null, null));
        assertTrue(ScreenLogic.seeSatisfied(labels("배터리"), s, s, null));
        assertFalse(ScreenLogic.seeSatisfied(labels("절전 모드"), s, null, null));
        assertFalse("a label that is only part of a row is not seen",
                ScreenLogic.seeSatisfied(labels("배터"), s, null, null));
    }

    @Test
    public void aClickThatDidNothingIsNotConfirmedByItsOwnRow() {
        List<ScreenLogic.Item> rows = list("연결", "소리", "알림", "배터리", "디스플레이", "보안", "계정", "접근성");
        ScreenLogic.Snapshot before = of(rows);
        ScreenLogic.Item tapped = rows.get(4);   // 배터리
        assertFalse(ScreenLogic.seeSatisfied(labels("배터리"), before, before,
                ScreenLogic.Deed.click(tapped)));
        // Something moving elsewhere (a spinner's caption) does not make it a result either.
        List<ScreenLogic.Item> spinner = new ArrayList<>(rows);
        spinner.set(1, item("연결 중…", 400, 600));
        assertFalse(ScreenLogic.seeSatisfied(labels("배터리"), of(spinner), before,
                ScreenLogic.Deed.click(tapped)));
    }

    @Test
    public void aClickThatStayedOnTheListIsNeverConfirmed() {
        // v0.3.18: TAP 배터리, SEE 배터리 in 0.021 s, still on the list.
        List<ScreenLogic.Item> rows = list("연결", "소리", "알림", "배터리", "디스플레이", "보안");
        ScreenLogic.Snapshot before = of(rows);
        ScreenLogic.Item tapped = rows.get(4);
        // The row gained focus/selection from the click itself.
        List<ScreenLogic.Item> focused = new ArrayList<>(rows);
        focused.set(4, new ScreenLogic.Item("배터리", 400, 1050, 400, 60,
                true, false, true, true, false, false, true, false, false, null));
        assertFalse(ScreenLogic.seeSatisfied(labels("배터리"), of(focused), before,
                ScreenLogic.Deed.click(tapped)));
        // The whole list shifted a little; the row is in a new place.
        List<ScreenLogic.Item> shifted = new ArrayList<>();
        for (ScreenLogic.Item i : rows) {
            shifted.add(new ScreenLogic.Item(i.text, i.x, i.y - 300, i.w, i.h,
                    true, false, false, true, false, false, false, false, false, null));
        }
        assertFalse(ScreenLogic.seeSatisfied(labels("배터리"), of(shifted), before,
                ScreenLogic.Deed.click(tapped)));
        // Fast path: same words after a click never prove it alone.
        assertFalse(ScreenLogic.seeFastSatisfied(
                Arrays.asList(item("배터리", 400, 900)), 2400, before,
                ScreenLogic.Deed.click(tapped)));
        assertTrue("words the baseline never showed do prove it",
                ScreenLogic.seeFastSatisfied(
                        Arrays.asList(item("절전 모드", 400, 900)), 2400, before,
                        ScreenLogic.Deed.click(tapped)));
    }

    @Test
    public void aClickIsConfirmedByTheNewPage() {
        List<ScreenLogic.Item> rows = list("연결", "소리", "알림", "배터리", "디스플레이", "보안");
        ScreenLogic.Snapshot before = of(rows);
        ScreenLogic.Snapshot battery = of(Arrays.asList(
                item("배터리", 200, 300), item("82%", 400, 600), item("절전 모드", 400, 750),
                item("배터리 사용량", 400, 900), item("충전", 400, 1050)));
        assertTrue(ScreenLogic.seeSatisfied(labels("절전 모드"), battery, before,
                ScreenLogic.Deed.click(rows.get(4))));
        // The title is the tapped word in a new place, on a replaced page.
        assertTrue(ScreenLogic.seeSatisfied(labels("배터리"), battery, before,
                ScreenLogic.Deed.click(rows.get(4))));
    }

    @Test
    public void aSwitchIsConfirmedByItsOwnRow() {
        List<ScreenLogic.Item> rows = list("Wi-Fi", "블루투스", "비행기 모드", "데이터", "핫스팟", "VPN", "NFC", "인쇄");
        rows.set(3, rows.get(3).withChecked(false));
        ScreenLogic.Snapshot before = of(rows);
        List<ScreenLogic.Item> after = new ArrayList<>(rows);
        after.set(3, rows.get(3).withChecked(true));
        assertTrue("the row's state changed, so the same words confirm it",
                ScreenLogic.seeSatisfied(labels("비행기 모드"), of(after), before,
                        ScreenLogic.Deed.click(rows.get(3))));
        // A different row's switch is not this click's effect.
        List<ScreenLogic.Item> other = new ArrayList<>(rows);
        other.set(6, rows.get(6).withChecked(true));
        assertFalse(ScreenLogic.seeSatisfied(labels("비행기 모드"), of(other), before,
                ScreenLogic.Deed.click(rows.get(3))));
    }

    @Test
    public void strokesAndKeys() {
        List<ScreenLogic.Item> rows = list("연결", "소리", "알림", "배터리", "디스플레이", "보안", "계정", "접근성");
        ScreenLogic.Snapshot before = of(rows);
        // A scroll that went nowhere: the label was there, in the same place.
        assertFalse(ScreenLogic.seeSatisfied(labels("배터리"), before, before, ScreenLogic.Deed.stroke()));
        // A scroll that brought a new row up.
        List<ScreenLogic.Item> scrolled = list("디스플레이", "보안", "계정", "접근성", "소프트웨어 업데이트", "휴대전화 정보");
        assertTrue(ScreenLogic.seeSatisfied(labels("소프트웨어 업데이트"), of(scrolled), before,
                ScreenLogic.Deed.stroke()));
        // Typing: where a key shows its effect is not known, so a real change counts.
        List<ScreenLogic.Item> typed = new ArrayList<>(rows);
        typed.set(1, item("안녕하세요", 400, 600));
        assertTrue(ScreenLogic.seeSatisfied(labels("배터리"), of(typed), before, ScreenLogic.Deed.key()));
        assertFalse("no change at all is not an effect",
                ScreenLogic.seeSatisfied(labels("배터리"), before, before, ScreenLogic.Deed.key()));
    }

    @Test
    public void aBannerOverAnUnchangedPageIsNotThePage() {
        List<ScreenLogic.Item> rows = list("연결", "소리", "알림", "배터리", "디스플레이", "보안");
        ScreenLogic.Snapshot before = of(rows);
        List<ScreenLogic.Item> banner = new ArrayList<>(rows);
        banner.add(item("메시지 도착", 540, 240));   // inside the top 19%
        assertFalse(ScreenLogic.seeSatisfied(labels("메시지 도착"), of(banner), before,
                ScreenLogic.Deed.click(rows.get(4))));
        // The same words on a page that really changed are the page.
        ScreenLogic.Snapshot arrived = of(Arrays.asList(
                item("메시지 도착", 540, 240), item("대화", 400, 700), item("답장", 400, 900),
                item("전화", 400, 1100), item("연락처", 400, 1300)));
        assertTrue(ScreenLogic.seeSatisfied(labels("메시지 도착"), arrived, before,
                ScreenLogic.Deed.click(rows.get(4))));
        // Text that was already at the top is not a banner.
        assertFalse(ScreenLogic.isBanner(rows.get(0), before, before));
    }

    @Test
    public void tapRegionKeepsOutOfTheBars() {
        ScreenLogic.Snapshot s = screen(item("배터리", 400, 600));
        assertTrue(ScreenLogic.inTapRegion(item("배터리", 400, 600), s));
        assertFalse(ScreenLogic.inTapRegion(item("10:05", 100, 60), s));
        assertFalse(ScreenLogic.inTapRegion(item("홈", 540, 2360), s));
    }

    @Test
    public void medianDisplacementMeasuresScroll() {
        ScreenLogic.Snapshot before = screen(
                item("설정", 200, 300), item("연결", 400, 900),
                item("배터리", 400, 1200), item("디스플레이", 400, 1500));
        // Content moved up 1,900 px; the fixed title stays and must not
        // drag the median down, and a duplicated label is ignored.
        ScreenLogic.Snapshot after = screen(
                item("설정", 200, 300), item("연결", 400, -1000),
                item("배터리", 400, -700), item("디스플레이", 400, -400),
                item("기타", 400, 800), item("기타", 400, 1100));
        assertEquals(Integer.valueOf(1900),
                ScreenLogic.medianVerticalDisplacement(before, after));
        // Scrolling back up is negative; too few common items is unknown.
        assertEquals(Integer.valueOf(-1900),
                ScreenLogic.medianVerticalDisplacement(after, before));
        assertEquals(null, ScreenLogic.medianVerticalDisplacement(before,
                screen(item("전혀 다른 화면", 400, 900))));
    }

    @Test
    public void comfortableTapExcludesClippedEdgeRows() {
        ScreenLogic.Snapshot s = screen(item("배터리", 400, 600));
        assertTrue(ScreenLogic.comfortableTap(item("배터리", 400, 600), s));
        // The measured case: centre y=2303 of 2340, clipped by the bottom.
        ScreenLogic.Snapshot edge = new ScreenLogic.Snapshot(
                new ArrayList<>(Arrays.asList(item("배터리", 400, 2303))),
                1080, 2340, "com.android.settings", 0);
        assertFalse(ScreenLogic.comfortableTap(item("배터리", 400, 2303), edge));
        assertFalse(ScreenLogic.inTapRegion(item("배터리", 400, 2303), edge));
        // A toolbar row near the top is visible but not comfortable either.
        assertFalse(ScreenLogic.comfortableTap(item("검색", 400, 200), s));
    }

    @Test
    public void medianDisplacementIgnoresFixedChrome() {
        // Overshoot to the bottom of a list: the only common items are the
        // fixed header rows. That is unknown, not movedPx=0 (v0.3.6).
        ScreenLogic.Snapshot before = screen(
                item("설정", 200, 300), item("검색", 400, 330),
                item("연결", 400, 900), item("배터리", 400, 1200));
        ScreenLogic.Snapshot bottom = screen(
                item("설정", 200, 300), item("검색", 400, 330),
                item("개발자 옵션", 400, 900), item("휴대전화 정보", 400, 1200));
        assertEquals(null, ScreenLogic.medianVerticalDisplacement(before, bottom));
        // A sticky row that barely moved must not outvote displaced rows.
        ScreenLogic.Snapshot scrolled = screen(
                item("설정", 200, 300), item("연결", 400, 890),
                item("배터리", 400, 400), item("디스플레이", 400, 700));
        ScreenLogic.Snapshot start = screen(
                item("설정", 200, 300), item("연결", 400, 900),
                item("배터리", 400, 1200), item("디스플레이", 400, 1500));
        assertEquals(Integer.valueOf(800),
                ScreenLogic.medianVerticalDisplacement(start, scrolled));
        // A scroll that genuinely went nowhere still reports ~0.
        assertEquals(Integer.valueOf(0),
                ScreenLogic.medianVerticalDisplacement(start, start));
    }

    @Test
    public void fingerprintsNoticeStateAndFocus() {
        ScreenLogic.Snapshot a = of(list("연결", "배터리"));
        assertEquals(a.fingerprint(), of(list("연결", "배터리")).fingerprint());
        List<ScreenLogic.Item> rows = list("연결", "배터리");
        rows.set(2, rows.get(2).withChecked(true));
        assertFalse(a.fingerprint().equals(of(rows).fingerprint()));
        assertEquals(Collections.emptyList().size(),
                ScreenLogic.exactMatches(a, labels("없는 것")).size());
    }

    @Test
    public void scrollProfileStartsFastAndReleasesSoft() {
        assertEquals(0.0, ScreenLogic.scrollProfile(0), 0.0001);
        assertEquals(1.0, ScreenLogic.scrollProfile(1), 0.0001);
        // Quick start: 30% of the distance in the first 12% of time,
        // so touch slop is crossed in the first frames (v0.3.7 smoothstep
        // pickup measured as a completed gesture with zero movement).
        assertEquals(0.30, ScreenLogic.scrollProfile(0.12), 0.0001);
        assertTrue(ScreenLogic.scrollProfile(0.05) > 0.05);
        // Front-loaded (v0.3.18): most of the distance by half-time, so
        // the tail is a short settle instead of the v0.3.17 slow crawl
        // that read as sluggish at SCROLL 0.460 s.
        assertTrue(ScreenLogic.scrollProfile(0.5) > 0.82);
        // Soft release: the last 15% of time covers little distance.
        assertTrue(1 - ScreenLogic.scrollProfile(0.85) < 0.05);
        double prev = 0;
        for (int i = 1; i <= 20; i++) {
            double v = ScreenLogic.scrollProfile(i / 20.0);
            assertTrue(v > prev);
            prev = v;
        }
    }

    @Test
    public void scrollMovedRejectsZeroMovement() {
        // The v0.3.7 field case: drag completed, screen identical,
        // movedPx=0 must not read as a successful scroll.
        assertFalse(ScreenLogic.scrollMoved(0.0, 0, 2340));
        assertFalse(ScreenLogic.scrollMoved(0.0, null, 2340));
        assertTrue(ScreenLogic.scrollMoved(0.0, 1582, 2340));
        assertTrue(ScreenLogic.scrollMoved(0.5, null, 2340));
    }

    @Test
    public void scrollVerifiedRequiresMeasuredMovement() {
        // v0.3.13 failure record: changed=1.0, movedPx=unknown, ok=true.
        assertFalse(ScreenLogic.scrollVerified(null, 2340));
        assertFalse(ScreenLogic.scrollVerified(0, 2340));
        assertTrue(ScreenLogic.scrollVerified(1498, 2340));
        // Blind no-node drag is capped; nudges pass through.
        assertEquals(0.36, ScreenLogic.noNodeDragFraction(0.58), 0.0001);
        assertEquals(0.34, ScreenLogic.noNodeDragFraction(0.34), 0.0001);
    }

    @Test
    public void scrollTopUpTopsShortScrollTowardPage() {
        // v0.3.11 field case: node-first moved 911/2340 = 39%.
        double topUp = ScreenLogic.scrollTopUpFraction(911, 2340);
        // v0.3.12: 0.225 drag overshot to movedPct=90; keep it ~0.10.
        assertTrue(topUp > 0.08 && topUp <= 0.20);
        // 64% and 55% need no top-up; unknown is never topped up blind.
        assertTrue(ScreenLogic.scrollTopUpFraction(1498, 2340) == 0);
        assertTrue(ScreenLogic.scrollTopUpFraction(1287, 2340) == 0);
        assertTrue(ScreenLogic.scrollTopUpFraction(null, 2340) == 0);
        assertTrue(ScreenLogic.scrollTopUpFraction(911, 0) == 0);
    }

    @Test
    public void seeFastSatisfiedOnlyProvesDecidableCases() {
        // Baseline list screen without the label; hit appears mid-screen
        // after a click: decidable from the hit alone.
        ScreenLogic.Snapshot baseline = new ScreenLogic.Snapshot(
                java.util.Arrays.asList(ScreenLogic.Item.text("설정", 500, 300, 400, 80)),
                1080, 2340, "com.android.settings", 0);
        ScreenLogic.Deed deed = ScreenLogic.Deed.click(
                ScreenLogic.Item.text("배터리", 500, 1200, 400, 80));
        java.util.List<ScreenLogic.Item> hit = java.util.Collections.singletonList(
                ScreenLogic.Item.text("배터리", 500, 300, 400, 80));
        // y=300 is inside the banner band (0.19*2340=444): undecidable.
        assertFalse(ScreenLogic.seeFastSatisfied(hit, 2340, baseline, deed));
        java.util.List<ScreenLogic.Item> midHit = java.util.Collections.singletonList(
                ScreenLogic.Item.text("배터리", 500, 900, 400, 80));
        assertTrue(ScreenLogic.seeFastSatisfied(midHit, 2340, baseline, deed));
        // Same place as baseline: not proof; full snapshot decides.
        ScreenLogic.Snapshot withLabel = new ScreenLogic.Snapshot(
                java.util.Arrays.asList(ScreenLogic.Item.text("배터리", 500, 900, 400, 80)),
                1080, 2340, "com.android.settings", 0);
        assertFalse(ScreenLogic.seeFastSatisfied(midHit, 2340, withLabel, deed));
        // No deed: any non-banner hit proves.
        assertTrue(ScreenLogic.seeFastSatisfied(midHit, 2340, withLabel, null));
        assertFalse(ScreenLogic.seeFastSatisfied(
                java.util.Collections.emptyList(), 2340, baseline, deed));
    }

    @Test
    public void biometricPromptDetection() {
        ScreenLogic.Snapshot prompt = new ScreenLogic.Snapshot(
                Arrays.asList(item("지문으로 인증", 500, 1200), item("취소", 500, 1600)),
                1080, 2400, "com.android.systemui", 0);
        assertTrue(ScreenLogic.biometricPromptVisible(
                Arrays.asList("com.example.bank", "com.android.systemui"), prompt));
        // Shade open over an app page that mentions fingerprint: no prompt.
        ScreenLogic.Snapshot settings = new ScreenLogic.Snapshot(
                Arrays.asList(item("지문", 500, 600)),
                1080, 2400, "com.android.settings", 0);
        assertFalse(ScreenLogic.biometricPromptVisible(
                Arrays.asList("com.android.settings"), settings));
        // SystemUI window but no prompt text (shade): no prompt.
        ScreenLogic.Snapshot shade = new ScreenLogic.Snapshot(
                Arrays.asList(item("알림", 500, 600)),
                1080, 2400, "com.android.systemui", 0);
        assertFalse(ScreenLogic.biometricPromptVisible(
                Arrays.asList("com.android.systemui"), shade));
        // Biometric-specific package window counts on its own.
        assertTrue(ScreenLogic.biometricPromptVisible(
                Arrays.asList("com.samsung.android.biometrics"), shade));
        assertFalse(ScreenLogic.biometricPromptVisible(null, null));
    }

    @Test
    public void appPackageExcludesSystemSurfaces() {
        assertTrue(ScreenLogic.isAppPackage("com.example.bank",
                "com.sec.android.app.launcher", "io.github.papilion.musedive"));
        assertFalse(ScreenLogic.isAppPackage("com.android.systemui", "home", "own"));
        assertFalse(ScreenLogic.isAppPackage("home", "home", "own"));
        assertFalse(ScreenLogic.isAppPackage(null, "home", "own"));
    }

    @Test
    public void tapRetryAlternatesClickAndGesture() {
        // Click first (ancestor), gesture second, click again.
        assertEquals(ScreenLogic.TapMethod.CLICK,
                ScreenLogic.tapMethodForAttempt(ScreenLogic.TapMethod.CLICK, 0, true));
        assertEquals(ScreenLogic.TapMethod.GESTURE,
                ScreenLogic.tapMethodForAttempt(ScreenLogic.TapMethod.CLICK, 1, true));
        assertEquals(ScreenLogic.TapMethod.CLICK,
                ScreenLogic.tapMethodForAttempt(ScreenLogic.TapMethod.CLICK, 2, true));
        // Gesture first alternates the other way.
        assertEquals(ScreenLogic.TapMethod.CLICK,
                ScreenLogic.tapMethodForAttempt(ScreenLogic.TapMethod.GESTURE, 1, true));
        assertEquals(ScreenLogic.TapMethod.GESTURE,
                ScreenLogic.tapMethodForAttempt(ScreenLogic.TapMethod.GESTURE, 2, true));
        // No clickable ancestor: every attempt is a gesture.
        assertEquals(ScreenLogic.TapMethod.GESTURE,
                ScreenLogic.tapMethodForAttempt(ScreenLogic.TapMethod.GESTURE, 1, false));
        assertEquals(ScreenLogic.TapMethod.GESTURE,
                ScreenLogic.tapMethodForAttempt(ScreenLogic.TapMethod.CLICK, 2, false));
    }

    @Test
    public void tapEffectSeenCountsRowChangeButNotFocus() {
        ScreenLogic.Snapshot before = of(list("연결", "소리", "알림", "배터리", "디스플레이", "보안"));
        ScreenLogic.Item row = item("배터리", 400, 1050);
        // Identical screen: no effect, retry may proceed.
        assertFalse(ScreenLogic.tapEffectSeen(before, before, row));
        // A different page: effect.
        assertTrue(ScreenLogic.tapEffectSeen(before,
                screen("com.example.other", item("설정", 200, 300)), row));
        // The tapped row's switch flipped on an otherwise identical
        // long list: effect, never retry (would toggle it back).
        List<ScreenLogic.Item> flipped = list("연결", "소리", "알림", "배터리", "디스플레이", "보안");
        flipped.set(4, flipped.get(4).withChecked(true));
        assertTrue(ScreenLogic.tapEffectSeen(before, of(flipped), row));
        assertFalse(ScreenLogic.tapEffectSeen(null, before, row));
        assertFalse(ScreenLogic.tapEffectSeen(before, null, row));
    }

    @Test
    public void plausibleClickAncestorRejectsWholeWindow() {
        // A full-width row/card is plausible; the whole window is not.
        assertTrue(ScreenLogic.plausibleClickAncestor(1080, 180, 1080, 2400));
        assertTrue(ScreenLogic.plausibleClickAncestor(900, 1200, 1080, 2400));
        assertFalse(ScreenLogic.plausibleClickAncestor(1080, 2400, 1080, 2400));
        assertFalse(ScreenLogic.plausibleClickAncestor(1070, 2300, 1080, 2400));
        assertFalse(ScreenLogic.plausibleClickAncestor(0, 180, 1080, 2400));
        assertTrue(ScreenLogic.plausibleClickAncestor(400, 180, 0, 0));
    }

    @Test
    public void samePlaceGuardsTapRetry() {
        ScreenLogic.Item a = item("진섭의 S23+에서 열어서 직접 제어", 540, 1200);
        assertTrue(ScreenLogic.samePlace(a, item("진섭의 S23+에서 열어서 직접 제어", 545, 1210),
                1080, 2400));
        assertFalse(ScreenLogic.samePlace(a, item("진섭의 S23+에서 열어서 직접 제어", 540, 1800),
                1080, 2400));
        assertFalse(ScreenLogic.samePlace(a, null, 1080, 2400));
    }

    @Test
    public void labelTapRanksButtonOverTitle() {
        ScreenLogic.Item title = item("앱을 설치하시겠습니까?", 540, 1747);
        ScreenLogic.Item button = new ScreenLogic.Item("설치", 760, 2157, 200, 80,
                true, false, false, true, false, false, false, false, false, null);
        java.util.List<ScreenLogic.Item> hits =
                ScreenLogic.labelMatches(screen(title, button), "설치");
        assertEquals(1, hits.size());
        assertEquals("설치", hits.get(0).text);
        // Title alone is not a tap target for the word inside it.
        assertTrue(ScreenLogic.labelMatches(screen(title), "설치").isEmpty());
        // Short row text containing the label still matches.
        assertEquals(1, ScreenLogic.labelMatches(
                screen(item("내 파일 앱", 400, 600)), "내 파일").size());
    }

    @Test
    public void screenStateClassification() {
        assertEquals("off", ScreenLogic.classifyScreenState(false, true, false));
        assertEquals("locked", ScreenLogic.classifyScreenState(true, true, true));
        assertEquals("no_window", ScreenLogic.classifyScreenState(true, false, false));
        assertEquals("on", ScreenLogic.classifyScreenState(true, false, true));
    }

    @Test
    public void switchRowTitleSynthesis() {
        // Samsung developer-options switch row: the row node is
        // checkable with no text, title/summary are child texts.
        ScreenLogic.Item row = new ScreenLogic.Item("", 540, 1150, 1080, 220,
                true, false, false, true, true, false, false, false, false, null);
        ScreenLogic.Item title = item("무선 디버깅", 400, 1100);
        ScreenLogic.Item summary = item("Wi-Fi를 통해 디버깅", 400, 1200);
        ScreenLogic.Item other = item("USB 디버깅", 400, 1400);
        assertTrue(ScreenLogic.plausibleRowSynthesis(1080, 220, 1080, 2400, true, true));
        assertFalse(ScreenLogic.plausibleRowSynthesis(1080, 2300, 1080, 2400, true, true));
        assertFalse(ScreenLogic.plausibleRowSynthesis(1080, 220, 1080, 2400, false, false));
        assertEquals("무선 디버깅", ScreenLogic.rowTitleCandidate(
                row, Arrays.asList(summary, other, title)).text);
        // A clickable child is its own control, not the row title.
        ScreenLogic.Item button = new ScreenLogic.Item("켜기", 900, 1100, 160, 80,
                true, false, false, true, false, false, false, false, false, null);
        assertEquals("무선 디버깅", ScreenLogic.rowTitleCandidate(
                row, Arrays.asList(button, title)).text);
        assertEquals(null, ScreenLogic.rowTitleCandidate(row, Arrays.asList(other)));
    }

    @Test
    public void snapPointToRow() {
        ScreenLogic.Item row = new ScreenLogic.Item("무선 디버깅", 540, 1150, 1080, 220,
                true, false, false, true, true, false, false, false, false, null);
        ScreenLogic.Item page = new ScreenLogic.Item("개발자 옵션", 540, 1200, 1080, 2400,
                true, false, false, true, false, false, false, false, false, null);
        assertEquals(row, ScreenLogic.snapPointToRow(400, 1150, Arrays.asList(page, row), 2400));
        assertEquals(null, ScreenLogic.snapPointToRow(400, 200, Arrays.asList(page, row), 2400));
        // Plain text is not snapped to; the coordinate stands.
        assertEquals(null, ScreenLogic.snapPointToRow(400, 600,
                Arrays.asList(item("설명", 400, 600)), 2400));
    }
}
