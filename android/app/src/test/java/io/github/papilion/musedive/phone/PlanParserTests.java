package io.github.papilion.musedive.phone;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.util.Arrays;
import java.util.Collections;
import java.util.List;

import org.junit.Test;

/**
 * The ADVPILOT 1 grammar, including the places the upstream code is wider than its
 * guide (Unicode TYPE up to 200 characters, one-character TAP labels, OPEN names with
 * no ASCII in them). Cases are written for this implementation, following the format
 * the upstream documents and tests.
 */
public class PlanParserTests {

    private static String plan(String... steps) {
        StringBuilder b = new StringBuilder("ADVPILOT 1");
        for (String step : steps) b.append('\n').append(step);
        return b.append("\nEND").toString();
    }

    private static PilotPlan.ParseError failure(String text) {
        try {
            PilotPlan.parse(text);
            fail("expected a parse error for: " + text);
            return null;
        } catch (PilotPlan.ParseError e) {
            return e;
        }
    }

    private static void expectFailure(String text, int line, PilotPlan.Reason reason) {
        PilotPlan.ParseError e = failure(text);
        assertEquals(text, reason, e.reason);
        assertEquals(text, line, e.line);
    }

    private static List<PilotPlan.Step> steps(String text) throws Exception {
        return PilotPlan.parse(text).steps;
    }

    @Test
    public void theGuidesExampleBothWays() throws Exception {
        PilotPlan expected = new PilotPlan(Arrays.asList(
                PilotPlan.Step.labelled(PilotPlan.Verb.OPEN, "Settings", "설정"),
                PilotPlan.Step.labelled(PilotPlan.Verb.TAP, "Battery", "배터리"),
                PilotPlan.Step.labelled(PilotPlan.Verb.SEE, "절전 모드", "Low Power Mode")));
        assertEquals(expected, PilotPlan.parse(
                "ADVPILOT 1\nOPEN Settings | 설정\nTAP Battery | 배터리\nSEE 절전 모드 | Low Power Mode\nEND"));
        assertEquals(expected, PilotPlan.parse(
                "ADVPILOT 1; OPEN Settings | 설정; TAP Battery | 배터리; SEE 절전 모드 | Low Power Mode; END"));
    }

    @Test
    public void everyVerbAndAnyCase() throws Exception {
        assertEquals(11, steps(plan("HOME", "OPEN Play Store", "TAP 개발자", "SEE 배터리", "BACK",
                "SCROLL DOWN", "SCROLL UP", "WAIT 2", "WAIT 0.5", "TYPE hello", "ENTER")).size());
        assertEquals(steps(plan("HOME", "SCROLL DOWN", "WAIT 1")),
                steps("advpilot 1\nhome\nscroll Down\nwait 1\nend"));
    }

    @Test
    public void separatorsFencesAndNumbers() throws Exception {
        PilotPlan expected = PilotPlan.parse(plan("HOME", "BACK"));
        assertEquals(expected, PilotPlan.parse("ADVPILOT 1\r\nHOME\r\nBACK\r\nEND"));
        assertEquals(expected, PilotPlan.parse("ADVPILOT 1\rHOME\rBACK\rEND"));
        assertEquals(expected, PilotPlan.parse("\n\n  ADVPILOT 1 ;; HOME ;\n\n BACK;;END ;\n"));
        assertEquals(expected, PilotPlan.parse("```\nADVPILOT 1\nHOME\nBACK\nEND\n```"));
        assertEquals(expected, PilotPlan.parse("  ```advpilot\nADVPILOT 1\nHOME\nBACK\nEND\n  ```  "));
        assertEquals(expected, PilotPlan.parse("1. ADVPILOT 1\n2) HOME\n3: BACK\n4 END"));
        // A number that is not a list number is text, and a label may start with one.
        assertEquals(Collections.singletonList(PilotPlan.Step.labelled(PilotPlan.Verb.TAP, "1. 배터리")),
                steps(plan("TAP 1. 배터리")));
        for (String line : new String[]{"123. HOME", "1.HOME", "1.. HOME", "1 2 HOME", "3.", "5- HOME", "１. HOME"}) {
            expectFailure(plan(line), 2, PilotPlan.Reason.unknownVerb);
        }
        // Other Unicode line ends are spaces, not line breaks.
        expectFailure("ADVPILOT 1\u000BHOME\u000BEND", 1, PilotPlan.Reason.unsupportedVersion);
        expectFailure("ADVPILOT 1\u0085HOME\u0085END", 1, PilotPlan.Reason.unsupportedVersion);
        expectFailure("Here is the plan:\n```\nADVPILOT 1\nHOME\nEND\n```", 1, PilotPlan.Reason.missingHeader);
    }

    @Test
    public void headerAndEnd() {
        expectFailure("", 0, PilotPlan.Reason.empty);
        expectFailure(" \n\r\n ; \t", 0, PilotPlan.Reason.empty);
        expectFailure("```\n```", 0, PilotPlan.Reason.empty);
        expectFailure("HOME\nEND", 1, PilotPlan.Reason.missingHeader);
        expectFailure("ADVPILOT1\nHOME\nEND", 1, PilotPlan.Reason.missingHeader);
        expectFailure("ＡＤＶＰＩＬＯＴ 1\nHOME\nEND", 1, PilotPlan.Reason.missingHeader);
        for (String version : new String[]{"2", "0", "1.0", "01", "1 2", "v1", "one", "１", ""}) {
            expectFailure("ADVPILOT " + version + "\nHOME\nEND", 1, PilotPlan.Reason.unsupportedVersion);
        }
        expectFailure("ADVPILOT 1\nHOME", 0, PilotPlan.Reason.missingEnd);
        expectFailure("ADVPILOT 1", 0, PilotPlan.Reason.missingEnd);
        expectFailure("ADVPILOT 1\nHOME\nEND\nBACK", 4, PilotPlan.Reason.textAfterEnd);
        expectFailure("ADVPILOT 1\nHOME\nEND\n\nEND", 4, PilotPlan.Reason.textAfterEnd);
        expectFailure("ADVPILOT 1\nHOME\nEND now", 3, PilotPlan.Reason.unexpectedArgument);
        expectFailure("ADVPILOT 1\nHOME\nENDED", 3, PilotPlan.Reason.unknownVerb);
        expectFailure(plan("HOME", "ADVPILOT 1"), 3, PilotPlan.Reason.unknownVerb);
    }

    @Test
    public void stepCountAndFirstBrokenLine() throws Exception {
        String[] sixteen = new String[16];
        Arrays.fill(sixteen, "HOME");
        assertEquals(16, steps(plan(sixteen)).size());
        String[] seventeen = new String[17];
        Arrays.fill(seventeen, "HOME");
        expectFailure(plan(seventeen), 0, PilotPlan.Reason.tooManySteps);
        expectFailure("ADVPILOT 1\nEND", 0, PilotPlan.Reason.empty);
        // A cut-short plan is reported as cut short, not as too long.
        StringBuilder cut = new StringBuilder("ADVPILOT 1");
        for (int i = 0; i < 17; i++) cut.append("\nHOME");
        expectFailure(cut.toString(), 0, PilotPlan.Reason.missingEnd);
        expectFailure(plan("HOME", "FOO", "TAP"), 3, PilotPlan.Reason.unknownVerb);
        expectFailure("ADVPILOT 1\n\n  \nHOME\n\n\nFOO\nEND", 3, PilotPlan.Reason.unknownVerb);
        expectFailure("ADVPILOT 1; HOME; BACK; TAP; END", 4, PilotPlan.Reason.missingArgument);
        expectFailure("ADVPILOT 1\nFOO", 2, PilotPlan.Reason.unknownVerb);
    }

    @Test
    public void verbsAreAsciiAndTakeWhatTheyTake() {
        for (String line : new String[]{"FOO", "CLICK 배터리", "SWIPE UP", "TAP: 배터리", "OPEN|설정",
                "ＨＯＭＥ", "ſee 배터리", "SCROLLDOWN"}) {
            expectFailure(plan("HOME", line), 3, PilotPlan.Reason.unknownVerb);
        }
        for (String verb : new String[]{"HOME", "BACK", "ENTER"}) {
            expectFailure(plan("HOME", verb + " now"), 3, PilotPlan.Reason.unexpectedArgument);
        }
        for (String verb : new String[]{"OPEN", "TAP", "SEE", "SCROLL", "WAIT", "TYPE"}) {
            expectFailure(plan("HOME", "BACK", verb), 4, PilotPlan.Reason.missingArgument);
        }
        for (String argument : new String[]{"LEFT", "DOWN UP", "DOWN 3", "DOWN|UP", "ｄｏｗｎ", "아래"}) {
            expectFailure(plan("SCROLL " + argument), 2, PilotPlan.Reason.missingArgument);
        }
    }

    @Test
    public void alternativesAndLabelLengths() throws Exception {
        String longest = repeat("x", 40);
        String longestKana = repeat("ｶﾞ", 40);   // a kana and its voicing mark are one character
        assertEquals(Collections.singletonList(PilotPlan.Step.labelled(PilotPlan.Verb.SEE, "a", "b", "c", "d")),
                steps(plan("SEE a|b |  c  |d")));
        assertEquals(1, steps(plan("SEE " + longest + " | " + longestKana)).size());
        // One character is enough to click on: "+" is a real button.
        for (String argument : new String[]{"+", "배터리 | x", "설 | 배터리", "\"x\""}) {
            assertEquals(1, steps(plan("TAP " + argument)).size());
        }
        for (String verb : new String[]{"OPEN", "TAP", "SEE"}) {
            expectFailure(plan(verb + " a | b | c | d | e"), 2, PilotPlan.Reason.tooManyAlternatives);
            expectFailure(plan(verb + " a | b | c | d | " + longest + "x"), 2,
                    PilotPlan.Reason.tooManyAlternatives);
            expectFailure(plan(verb + " a | " + longest + "x"), 2, PilotPlan.Reason.labelLength);
            expectFailure(plan(verb + " a | | b"), 2, PilotPlan.Reason.labelLength);
            expectFailure(plan(verb + " a |"), 2, PilotPlan.Reason.labelLength);
            expectFailure(plan(verb + " |"), 2, PilotPlan.Reason.labelLength);
        }
        // Labels are stored as written; folding happens when they meet the screen.
        assertEquals(Collections.singletonList(
                        PilotPlan.Step.labelled(PilotPlan.Verb.TAP, "Ｂａｔｔｅｒｙ　１００％", "BaTTery  Health")),
                steps(plan("TAP Ｂａｔｔｅｒｙ　１００％ | BaTTery  Health")));
        assertEquals(Arrays.asList(PilotPlan.Step.labelled(PilotPlan.Verb.TAP, "배터리"),
                        PilotPlan.Step.labelled(PilotPlan.Verb.SEE, "a", "b")),
                steps(plan("TAP \"배터리\"", "SEE \"a\" | \"b\"")));
        assertEquals(Collections.singletonList(PilotPlan.Step.labelled(PilotPlan.Verb.TAP, "\"배터리")),
                steps(plan("TAP \"배터리")));
        assertEquals(Collections.singletonList(PilotPlan.Step.labelled(PilotPlan.Verb.SEE, "설정｜일반；정보")),
                steps(plan("SEE 설정｜일반；정보")));
        assertEquals(Collections.singletonList(PilotPlan.Step.labelled(PilotPlan.Verb.TAP, "설정", "일반")),
                steps(plan("TAP　설정　|　일반　")));
    }

    @Test
    public void waitIsAPlainDecimalInRange() throws Exception {
        Object[][] accepted = {{"0.2", 0.2}, {"5", 5.0}, {"5.0", 5.0}, {"2", 2.0}, {"0.50", 0.5}, {"1.25", 1.25}};
        for (Object[] pair : accepted) {
            assertEquals(Collections.singletonList(PilotPlan.Step.waitSeconds((Double) pair[1])),
                    steps(plan("WAIT " + pair[0])));
        }
        for (String text : new String[]{"0", "0.1", "0.19", "5.01", "6", "60", "-1", "+1", "1e0", "0x1",
                "nan", "inf", "2s", "2 s", "1,5", ".5", "5.", "1.2.3", "２", "two"}) {
            expectFailure(plan("WAIT " + text), 2, PilotPlan.Reason.badNumber);
        }
    }

    @Test
    public void typeTakesUnicodeAndKeepsItsSpaces() throws Exception {
        assertEquals(Arrays.asList(
                        PilotPlan.Step.type("hello world"), PilotPlan.Step.type("hello world"),
                        PilotPlan.Step.type("  padded "), PilotPlan.Step.type("say \"hi\""),
                        PilotPlan.Step.type("\""), PilotPlan.Step.type("\"x")),
                steps(plan("TYPE hello world", "TYPE \"hello world\"", "TYPE \"  padded \"",
                        "TYPE \"say \"hi\"\"", "TYPE \"", "TYPE \"x")));
        // The guide still says ASCII / 48; the upstream code and Android both do better.
        assertEquals(Arrays.asList(PilotPlan.Step.type("안녕하세요 😊"), PilotPlan.Step.type("café"),
                        PilotPlan.Step.type("こんにちは")),
                steps(plan("TYPE 안녕하세요 😊", "TYPE café", "TYPE こんにちは")));
        String longest = repeat("가", 200);
        assertEquals(2, steps(plan("TYPE " + longest, "TYPE \"" + longest + "\"")).size());
        expectFailure(plan("TYPE " + longest + "가"), 2, PilotPlan.Reason.notTypeable);
        expectFailure(plan("TYPE \"\""), 2, PilotPlan.Reason.notTypeable);
        expectFailure(plan("TYPE a\tb"), 2, PilotPlan.Reason.notTypeable);
        expectFailure(plan("TYPE a\u007Fb"), 2, PilotPlan.Reason.notTypeable);
        expectFailure(plan("TYPE a;b"), 3, PilotPlan.Reason.unknownVerb);
    }

    @Test
    public void openNamesAndSearchQuery() throws Exception {
        assertEquals(2, steps(plan("OPEN 설정 | Settings", "OPEN 설정")).size());
        assertEquals("AppStore", PilotPlan.searchQuery(Collections.singletonList("App Store")));
        assertEquals("Settings", PilotPlan.searchQuery(Arrays.asList("Settings", "설정")));
        assertEquals("설정", PilotPlan.searchQuery(Arrays.asList("설정", "Settings")));
        assertEquals("WiFi6", PilotPlan.searchQuery(Collections.singletonList("Wi-Fi 6")));
        assertEquals("2", PilotPlan.searchQuery(Collections.singletonList("설정 2")));
        assertNull(PilotPlan.searchQuery(Collections.emptyList()));
    }

    @Test
    public void renderingRoundTrips() throws Exception {
        PilotPlan every = new PilotPlan(Arrays.asList(
                PilotPlan.Step.of(PilotPlan.Verb.HOME),
                PilotPlan.Step.labelled(PilotPlan.Verb.OPEN, "설정", "Play Store"),
                PilotPlan.Step.labelled(PilotPlan.Verb.TAP, "Ｂａｔｔｅｒｙ　１００％", "a  b", "1. 배터리", "END"),
                PilotPlan.Step.labelled(PilotPlan.Verb.SEE, repeat("x", 40)),
                PilotPlan.Step.of(PilotPlan.Verb.BACK),
                PilotPlan.Step.scroll(PilotPlan.Direction.DOWN),
                PilotPlan.Step.scroll(PilotPlan.Direction.UP),
                PilotPlan.Step.waitSeconds(0.2),
                PilotPlan.Step.waitSeconds(5),
                PilotPlan.Step.waitSeconds(0.1 + 0.2),
                PilotPlan.Step.type("  \"quoted\" | #1  "),
                PilotPlan.Step.type("\""),
                PilotPlan.Step.type("\"\""),
                PilotPlan.Step.type(" "),
                PilotPlan.Step.type(repeat("a", 200)),
                PilotPlan.Step.of(PilotPlan.Verb.ENTER)));
        assertEquals(PilotPlan.MAX_STEPS, every.steps.size());
        assertEquals(every, PilotPlan.parse(PilotPlan.render(every)));
        assertEquals(every, PilotPlan.parse(PilotPlan.oneLine(every)));
        assertEquals(PilotPlan.render(every).replace("\n", "; "), PilotPlan.oneLine(every));
        for (int tenths = 2; tenths <= 50; tenths++) {
            PilotPlan waited = new PilotPlan(
                    Collections.singletonList(PilotPlan.Step.waitSeconds(tenths / 10.0)));
            assertEquals(waited, PilotPlan.parse(PilotPlan.render(waited)));
        }
        assertEquals("ADVPILOT 1\nOPEN 설정 | Settings\nWAIT 2.5\nTYPE \"hi\"\nEND",
                PilotPlan.render(PilotPlan.parse(
                        "```\n1. advpilot 1\n2. open  설정|Settings \n3. wait 2.50\n4. type hi\n5. end\n```")));
        assertTrue(PilotPlan.render(every).startsWith("ADVPILOT 1\n"));
    }

    private static String repeat(String unit, int count) {
        StringBuilder b = new StringBuilder();
        for (int i = 0; i < count; i++) b.append(unit);
        return b.toString();
    }

    @Test
    public void waitUntilForms() throws Exception {
        assertEquals(Collections.singletonList(PilotPlan.Step.waitUntil(
                        PilotPlan.WaitCondition.TEXT, Arrays.asList("잔액", "Balance"), 60)),
                steps(plan("WAIT_UNTIL 60 TEXT 잔액 | Balance")));
        // Seconds optional: default 60. Label words after TEXT are free.
        assertEquals(Collections.singletonList(PilotPlan.Step.waitUntil(
                        PilotPlan.WaitCondition.TEXT,
                        Collections.singletonList("60초 뒤 잔액"), 60)),
                steps(plan("WAIT_UNTIL TEXT 60초 뒤 잔액")));
        assertEquals(Collections.singletonList(PilotPlan.Step.waitUntil(
                        PilotPlan.WaitCondition.PACKAGE,
                        Collections.singletonList("com.example.bank"), 30)),
                steps(plan("wait_until 30 package com.example.bank")));
        assertEquals(Collections.singletonList(PilotPlan.Step.waitUntil(
                        PilotPlan.WaitCondition.UNLOCKED, null, 45)),
                steps(plan("WAIT_UNTIL 45 UNLOCKED")));
        // Round trip through render.
        PilotPlan p = PilotPlan.parse(plan(
                "OPEN 은행", "TAP 로그인", "WAIT_UNTIL 60 TEXT 잔액", "SEE 잔액"));
        assertEquals(p, PilotPlan.parse(PilotPlan.render(p)));
    }

    @Test
    public void waitUntilRejectsBadForms() {
        expectFailure(plan("WAIT_UNTIL"), 2, PilotPlan.Reason.missingArgument);
        expectFailure(plan("WAIT_UNTIL 60"), 2, PilotPlan.Reason.missingArgument);
        expectFailure(plan("WAIT_UNTIL 0 TEXT 잔액"), 2, PilotPlan.Reason.badNumber);
        expectFailure(plan("WAIT_UNTIL 61 TEXT 잔액"), 2, PilotPlan.Reason.badNumber);
        expectFailure(plan("WAIT_UNTIL TEXT"), 2, PilotPlan.Reason.missingArgument);
        expectFailure(plan("WAIT_UNTIL PACKAGE bank"), 2, PilotPlan.Reason.badNumber);
        expectFailure(plan("WAIT_UNTIL PACKAGE com.example.bank extra"), 2,
                PilotPlan.Reason.badNumber);
        expectFailure(plan("WAIT_UNTIL UNLOCKED 잔액"), 2,
                PilotPlan.Reason.unexpectedArgument);
        expectFailure(plan("WAIT_UNTIL SOMETHING 잔액"), 2,
                PilotPlan.Reason.missingArgument);
    }
}
