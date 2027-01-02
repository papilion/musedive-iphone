package io.github.papilion.musedive.phone;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import io.github.papilion.musedive.protocol.Commands;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import org.junit.Test;

/**
 * v0.1.2 speed work, the pure parts: loading words a settle waits out, the
 * compact texts a command hands back, and the SCROLL UNTIL plan extension.
 * The settle timings themselves and the on-phone scroll loop need a device.
 */
public class SpeedTests {

    private static ScreenLogic.Item item(String text, int x, int y, int w, int h) {
        return ScreenLogic.Item.text(text, x, y, w, h);
    }

    private static ScreenLogic.Snapshot screen(ScreenLogic.Item... items) {
        return new ScreenLogic.Snapshot(new ArrayList<>(Arrays.asList(items)),
                1080, 2400, "com.example", 0);
    }

    @Test
    public void loadingOverlaysAreRecognisedInThreeLanguages() {
        assertTrue(ScreenLogic.isLoadingText("잠시만 기다려주세요"));
        assertTrue(ScreenLogic.isLoadingText("잠시만 기다려 주세요."));
        assertTrue(ScreenLogic.isLoadingText("로딩 중입니다…"));
        assertTrue(ScreenLogic.isLoadingText("처리 중입니다"));
        assertTrue(ScreenLogic.isLoadingText("Please wait"));
        assertTrue(ScreenLogic.isLoadingText("Loading..."));
        assertTrue(ScreenLogic.isLoadingText("Loading"));
        assertTrue(ScreenLogic.isLoadingText("読み込み中"));
        assertTrue(ScreenLogic.showsLoading(screen(
                item("소노", 200, 300, 200, 60), item("잠시만 기다려주세요", 540, 1200, 500, 60))));
    }

    @Test
    public void ordinaryRowsDoNotLookLikeLoading() {
        // A status on a row must not make every settle run to its cap.
        assertFalse(ScreenLogic.isLoadingText("처리 중"));
        assertFalse(ScreenLogic.isLoadingText("연결 중"));
        assertFalse(ScreenLogic.isLoadingText("대기"));
        assertFalse(ScreenLogic.isLoadingText("다운로드"));
        assertFalse(ScreenLogic.isLoadingText(""));
        assertFalse(ScreenLogic.isLoadingText(null));
        // A long paragraph that happens to contain the words is content.
        assertFalse(ScreenLogic.isLoadingText(
                "예약이 완료되면 안내 문자가 발송됩니다 잠시만 기다려주세요 라는 문구가 보이면 "
                        + "새로고침하지 마시고 그대로 두시기 바랍니다"));
        assertFalse(ScreenLogic.showsLoading(screen(item("객실 예약", 400, 600, 400, 60))));
        assertFalse(ScreenLogic.showsLoading(null));
    }

    @Test
    public void compactTextsDropDuplicatesAndTheInvisible() {
        ScreenLogic.Item container = item("객실 예약", 540, 900, 1000, 800);
        ScreenLogic.Item label = item("객실 예약", 300, 600, 300, 60);
        ScreenLogic.Item offScreen = item("아래쪽", 540, 3000, 400, 60);
        ScreenLogic.Item zero = item("없음", 540, 1200, 0, 60);
        ScreenLogic.Item blank = item("  ", 540, 1300, 400, 60);
        ScreenLogic.Item other = item("객실 예약", 300, 2000, 300, 60);
        ScreenLogic.Item field = new ScreenLogic.Item("", 540, 1600, 800, 100,
                true, true, false, true, false, false, false, false, false, null);
        List<ScreenLogic.Item> compact = ScreenLogic.compactItems(
                screen(container, label, offScreen, zero, blank, other, field));
        // The container repeat, the off-screen, zero-size and blank rows go;
        // the same label genuinely elsewhere, and an empty field, stay.
        assertEquals(3, compact.size());
        assertEquals(600, compact.get(0).y);   // the label's own centre, not the container's
        assertEquals(2000, compact.get(1).y);
        assertTrue(compact.get(2).editable);
        assertTrue(ScreenLogic.compactItems(null).isEmpty());
    }

    @Test
    public void compactTextsKeepAClickableRowOverItsText() {
        ScreenLogic.Item text = item("예약하기", 540, 1000, 300, 60);
        ScreenLogic.Item row = new ScreenLogic.Item("예약하기", 540, 1000, 1000, 140,
                true, false, false, true, false, false, false, false, true, null);
        List<ScreenLogic.Item> compact = ScreenLogic.compactItems(screen(text, row));
        assertEquals(1, compact.size());
        assertTrue(compact.get(0).clickable);
    }

    @Test
    public void scrollUntilParsesEverySpellingAndRoundTrips() throws Exception {
        PilotPlan plan = PilotPlan.parse("ADVPILOT 1\n"
                + "SCROLL UNTIL 객실 예약\n"
                + "SCROLL DOWN UNTIL 조식 | Breakfast\n"
                + "scroll up until 맨 위\n"
                + "SCROLL DOWN\n"
                + "END");
        assertEquals(PilotPlan.Step.scrollUntil(PilotPlan.Direction.DOWN, "객실 예약"),
                plan.steps.get(0));
        assertEquals(PilotPlan.Step.scrollUntil(PilotPlan.Direction.DOWN, "조식", "Breakfast"),
                plan.steps.get(1));
        assertEquals(PilotPlan.Step.scrollUntil(PilotPlan.Direction.UP, "맨 위"),
                plan.steps.get(2));
        assertEquals(PilotPlan.Step.scroll(PilotPlan.Direction.DOWN), plan.steps.get(3));
        assertEquals(plan, PilotPlan.parse(PilotPlan.render(plan)));
        assertTrue(PilotPlan.render(plan).contains("SCROLL DOWN UNTIL 객실 예약"));
    }

    @Test
    public void scrollKeepsItsOldErrors() {
        for (String step : new String[]{"SCROLL", "SCROLL sideways", "SCROLL DOWN quickly",
                "SCROLL UNTIL", "SCROLL UP UNTIL"}) {
            try {
                PilotPlan.parse("ADVPILOT 1\n" + step + "\nEND");
                fail("expected a parse error for: " + step);
            } catch (PilotPlan.ParseError e) {
                assertEquals(step, PilotPlan.Reason.missingArgument, e.reason);
            }
        }
    }

    @Test
    public void anUpstreamPlanStillParsesUnchanged() throws Exception {
        PilotPlan plan = PilotPlan.parse("ADVPILOT 1; HOME; OPEN 설정 | Settings; "
                + "SCROLL DOWN; TAP 배터리 | Battery; SEE 절전 모드; WAIT 1; BACK; END");
        assertEquals(7, plan.steps.size());
        assertTrue(plan.steps.get(2).labels.isEmpty());
        assertEquals(plan, PilotPlan.parse(PilotPlan.render(plan)));
    }

    @Test
    public void theGuideAndCommandsTeachTheFastPath() {
        assertTrue(Commands.GUIDE.contains("SCROLL UNTIL"));
        assertTrue(Commands.GUIDE.contains("include_image=false"));
        assertTrue(Commands.GUIDE.contains("phone.run"));
        String run = String.valueOf(Commands.registered().get("phone.run"));
        assertTrue(run.contains("SCROLL UNTIL"));
    }
}
