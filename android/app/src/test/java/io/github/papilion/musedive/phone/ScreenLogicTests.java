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
    public void fingerprintsNoticeStateAndFocus() {
        ScreenLogic.Snapshot a = of(list("연결", "배터리"));
        assertEquals(a.fingerprint(), of(list("연결", "배터리")).fingerprint());
        List<ScreenLogic.Item> rows = list("연결", "배터리");
        rows.set(2, rows.get(2).withChecked(true));
        assertFalse(a.fingerprint().equals(of(rows).fingerprint()));
        assertEquals(Collections.emptyList().size(),
                ScreenLogic.exactMatches(a, labels("없는 것")).size());
    }
}
