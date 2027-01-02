package io.github.papilion.musedive.phone;

import java.text.BreakIterator;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.Objects;

/**
 * A short script for the phone ("ADVPILOT 1"), and its text form.
 *
 * <p>New Android implementation of the plan format documented in the upstream
 * project's AGENT-GUIDE and exercised by its PlanText tests. The grammar is kept
 * compatible with the upstream <em>code</em>, which is a little wider than the
 * guide: TYPE accepts any printable Unicode up to 200 characters (the guide
 * still says ASCII / 48), a TAP label may be a single character, and OPEN
 * accepts names with no ASCII in them at all. Android can type Unicode
 * directly through the accessibility tree, so there is no reason to narrow
 * TYPE back; a plan written for the iPhone version still parses here.
 *
 * <p>Pure JVM: no Android types, so the parser is unit-testable off device.
 */
public final class PilotPlan {

    public static final int MAX_STEPS = 16;
    public static final int MAX_ALTERNATIVES = 4;
    public static final int MAX_LABEL_LENGTH = 40;
    public static final int MAX_TYPED_LENGTH = 200;
    public static final double MIN_WAIT_SECONDS = 0.2;
    public static final double MAX_WAIT_SECONDS = 5.0;
    /** WAIT_UNTIL timeout bounds: a user may need a while to reach the
     *  fingerprint sensor, but the plan cap (90 s) still governs the run. */
    public static final double MIN_WAIT_UNTIL_SECONDS = 1.0;
    public static final double MAX_WAIT_UNTIL_SECONDS = 60.0;
    public static final double DEFAULT_WAIT_UNTIL_SECONDS = 60.0;

    public enum Direction { DOWN, UP }

    public enum Verb { HOME, OPEN, TAP, SEE, BACK, SCROLL, WAIT, WAIT_UNTIL, TYPE, ENTER }

    /** What a WAIT_UNTIL step waits for. */
    public enum WaitCondition { TEXT, PACKAGE, UNLOCKED }

    /** One step. Only the fields the verb uses are set. */
    public static final class Step {
        public final Verb verb;
        /** OPEN names / TAP labels / SEE labels, as written; empty otherwise. */
        public final List<String> labels;
        public final Direction direction;   // SCROLL only
        public final double seconds;        // WAIT / WAIT_UNTIL timeout only
        public final String text;           // TYPE only
        public final WaitCondition condition; // WAIT_UNTIL only

        private Step(Verb verb, List<String> labels, Direction direction, double seconds, String text) {
            this(verb, labels, direction, seconds, text, null);
        }

        private Step(Verb verb, List<String> labels, Direction direction, double seconds,
                     String text, WaitCondition condition) {
            this.verb = verb;
            this.labels = labels == null ? Collections.emptyList()
                    : Collections.unmodifiableList(new ArrayList<>(labels));
            this.direction = direction;
            this.seconds = seconds;
            this.text = text;
            this.condition = condition;
        }

        public static Step of(Verb verb) { return new Step(verb, null, null, 0, null); }
        public static Step labelled(Verb verb, List<String> labels) { return new Step(verb, labels, null, 0, null); }
        public static Step labelled(Verb verb, String... labels) { return labelled(verb, Arrays.asList(labels)); }
        public static Step scroll(Direction d) { return new Step(Verb.SCROLL, null, d, 0, null); }
        public static Step waitSeconds(double s) { return new Step(Verb.WAIT, null, null, s, null); }
        public static Step waitUntil(WaitCondition c, List<String> labels, double s) {
            return new Step(Verb.WAIT_UNTIL, labels, null, s, null, c);
        }
        public static Step type(String t) { return new Step(Verb.TYPE, null, null, 0, t); }

        @Override public boolean equals(Object o) {
            if (!(o instanceof Step)) return false;
            Step s = (Step) o;
            return verb == s.verb && labels.equals(s.labels) && direction == s.direction
                    && Double.compare(seconds, s.seconds) == 0 && Objects.equals(text, s.text)
                    && condition == s.condition;
        }

        @Override public int hashCode() { return Objects.hash(verb, labels, direction, seconds, text, condition); }

        @Override public String toString() {
            return "Step(" + verb + (labels.isEmpty() ? "" : " " + labels)
                    + (direction != null ? " " + direction : "")
                    + (verb == Verb.WAIT || verb == Verb.WAIT_UNTIL ? " " + seconds : "")
                    + (condition != null ? " " + condition : "")
                    + (text != null ? " \"" + text + "\"" : "") + ")";
        }
    }

    /** Why a plan did not parse. Names match the upstream reason codes. */
    public enum Reason {
        empty, missingHeader, unsupportedVersion, missingEnd, textAfterEnd, unknownVerb,
        missingArgument, unexpectedArgument, tooManySteps, labelLength, tooManyAlternatives,
        badNumber, notTypeable
    }

    public static final class ParseError extends Exception {
        /** Lines that carry plan text, the header being 1; 0 when the plan as a whole is at fault. */
        public final int line;
        public final Reason reason;

        public ParseError(int line, Reason reason) {
            super(reason + (line > 0 ? " at line " + line : ""));
            this.line = line;
            this.reason = reason;
        }
    }

    public final List<Step> steps;

    public PilotPlan(List<Step> steps) {
        this.steps = Collections.unmodifiableList(new ArrayList<>(steps));
    }

    @Override public boolean equals(Object o) {
        return o instanceof PilotPlan && steps.equals(((PilotPlan) o).steps);
    }

    @Override public int hashCode() { return steps.hashCode(); }

    @Override public String toString() { return oneLine(this); }

    // ---------------------------------------------------------------- parsing

    private static final String HEADER_WORD = "advpilot";
    private static final String END_WORD = "end";
    private static final String VERSION = "1";
    private static final String CODE_FENCE = "```";

    public static PilotPlan parse(String text) throws ParseError {
        List<Line> lines = planLines(text == null ? "" : text);
        if (lines.isEmpty()) throw new ParseError(0, Reason.empty);
        Line header = lines.get(0);
        if (!header.word.equals(HEADER_WORD)) throw new ParseError(header.number, Reason.missingHeader);
        if (!header.argument.equals(VERSION)) throw new ParseError(header.number, Reason.unsupportedVersion);
        List<Step> steps = new ArrayList<>();
        boolean ended = false;
        for (int i = 1; i < lines.size(); i++) {
            Line line = lines.get(i);
            if (ended) throw new ParseError(line.number, Reason.textAfterEnd);
            if (line.word.equals(END_WORD)) {
                if (!line.argument.isEmpty()) throw new ParseError(line.number, Reason.unexpectedArgument);
                ended = true;
            } else {
                steps.add(step(line));
            }
        }
        if (!ended) throw new ParseError(0, Reason.missingEnd);
        if (steps.isEmpty()) throw new ParseError(0, Reason.empty);
        if (steps.size() > MAX_STEPS) throw new ParseError(0, Reason.tooManySteps);
        return new PilotPlan(steps);
    }

    private static final class Line {
        final int number;
        final String word;
        final String argument;

        Line(int number, String text) {
            this.number = number;
            int gap = 0;
            while (gap < text.length()) {
                int cp = text.codePointAt(gap);
                if (isWhitespace(cp)) break;
                gap += Character.charCount(cp);
            }
            this.word = keyword(text.substring(0, gap));
            this.argument = trimmed(text.substring(gap));
        }

        ParseError error(Reason r) { return new ParseError(number, r); }
    }

    private static List<Line> planLines(String text) {
        List<Line> out = new ArrayList<>();
        // Split on newline, carriage return or semicolon, by code point: a combining
        // mark must not fuse with the separator in front of it, and CRLF is one break
        // because the empty piece between them is dropped.
        List<String> pieces = new ArrayList<>();
        int start = 0;
        for (int i = 0; i < text.length();) {
            int cp = text.codePointAt(i);
            if (cp == '\n' || cp == '\r' || cp == ';') {
                pieces.add(text.substring(start, i));
                i += Character.charCount(cp);
                start = i;
            } else {
                i += Character.charCount(cp);
            }
        }
        pieces.add(text.substring(start));
        for (String piece : pieces) {
            String body = withoutStepNumber(trimmed(piece));
            if (body.isEmpty() || body.startsWith(CODE_FENCE)) continue;
            out.add(new Line(out.size() + 1, body));
        }
        return out;
    }

    static boolean isWhitespace(int cp) {
        // Java's isWhitespace misses NEL and the no-break spaces; Unicode White_Space has them.
        return Character.isWhitespace(cp) || Character.isSpaceChar(cp) || cp == 0x0085;
    }

    static String trimmed(String s) {
        int first = 0;
        while (first < s.length() && isWhitespace(s.codePointAt(first))) {
            first += Character.charCount(s.codePointAt(first));
        }
        int last = s.length();
        while (last > first && isWhitespace(s.codePointBefore(last))) {
            last -= Character.charCount(s.codePointBefore(last));
        }
        return s.substring(first, last);
    }

    /** Drops a leading list number ("1.", "2)", "3:", "4") when a keyword plainly follows it. */
    private static String withoutStepNumber(String line) {
        int digits = 0;
        while (digits < line.length() && isAsciiDigit(line.charAt(digits))) digits++;
        if (digits < 1 || digits > 2) return line;
        int rest = digits;
        if (rest < line.length() && ".):".indexOf(line.charAt(rest)) >= 0) rest++;
        int body = rest;
        while (body < line.length() && isWhitespace(line.codePointAt(body))) {
            body += Character.charCount(line.codePointAt(body));
        }
        if (body <= rest || body >= line.length() || !isAsciiLetter(line.charAt(body))) return line;
        return line.substring(body);
    }

    /** Keywords are plain ASCII: Unicode case mapping would let look-alikes through. */
    private static String keyword(String word) {
        for (int i = 0; i < word.length(); i++) {
            if (word.charAt(i) > 0x7F) return word;
        }
        return word.toLowerCase(Locale.ROOT);
    }

    private static boolean isAsciiDigit(char c) { return c >= '0' && c <= '9'; }
    private static boolean isAsciiLetter(char c) { return (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z'); }

    private static Step step(Line line) throws ParseError {
        Verb verb = null;
        for (Verb candidate : Verb.values()) {
            // Exact ASCII comparison only: "ſee".toUpperCase() is "SEE", and that is not a verb.
            if (candidate.name().toLowerCase(Locale.ROOT).equals(line.word)) verb = candidate;
        }
        if (verb == null) throw line.error(Reason.unknownVerb);
        switch (verb) {
            case HOME:
            case BACK:
            case ENTER:
                if (!line.argument.isEmpty()) throw line.error(Reason.unexpectedArgument);
                return Step.of(verb);
            case OPEN:
            case TAP:
            case SEE:
                // Upstream code allows a one-character TAP label ("+"), whatever the guide says.
                return Step.labelled(verb, alternatives(line));
            case SCROLL:
                return Step.scroll(direction(line));
            case WAIT:
                return Step.waitSeconds(seconds(line));
            case WAIT_UNTIL:
                return waitUntilStep(line);
            case TYPE:
                return Step.type(typedText(line));
            default:
                throw line.error(Reason.unknownVerb);
        }
    }

    private static List<String> alternatives(Line line) throws ParseError {
        if (line.argument.isEmpty()) throw line.error(Reason.missingArgument);
        List<String> labels = new ArrayList<>();
        int start = 0;
        for (int i = 0; i <= line.argument.length(); i++) {
            if (i == line.argument.length() || line.argument.charAt(i) == '|') {
                labels.add(unquoted(trimmed(line.argument.substring(start, i))));
                start = i + 1;
            }
        }
        if (labels.size() > MAX_ALTERNATIVES) throw line.error(Reason.tooManyAlternatives);
        for (String label : labels) {
            int n = characterCount(label);
            if (n < 1 || n > MAX_LABEL_LENGTH) throw line.error(Reason.labelLength);
        }
        return labels;
    }

    /** Language models like to write {@code TAP "Battery"}; the quotes are not on the screen. */
    private static String unquoted(String label) {
        if (characterCount(label) >= 2 && label.startsWith("\"") && label.endsWith("\"")) {
            return label.substring(1, label.length() - 1);
        }
        return label;
    }

    private static Direction direction(Line line) throws ParseError {
        String word = keyword(line.argument);
        if (word.equals("down")) return Direction.DOWN;
        if (word.equals("up")) return Direction.UP;
        throw line.error(Reason.missingArgument);
    }

    private static double seconds(Line line) throws ParseError {
        if (line.argument.isEmpty()) throw line.error(Reason.missingArgument);
        if (!isPlainDecimal(line.argument)) throw line.error(Reason.badNumber);
        double value;
        try {
            value = Double.parseDouble(line.argument);
        } catch (NumberFormatException e) {
            throw line.error(Reason.badNumber);
        }
        if (value < MIN_WAIT_SECONDS || value > MAX_WAIT_SECONDS) throw line.error(Reason.badNumber);
        return value;
    }

    /** Stricter than Double.parseDouble, which also takes "1e0", "+1", ".5", "inf" and "nan". */
    private static boolean isPlainDecimal(String s) {
        String[] parts = s.split("\\.", -1);
        if (parts.length > 2) return false;
        for (String part : parts) {
            if (part.isEmpty()) return false;
            for (int i = 0; i < part.length(); i++) if (!isAsciiDigit(part.charAt(i))) return false;
        }
        return true;
    }

    /**
     * WAIT_UNTIL [seconds] TEXT label | alt | ...
     * WAIT_UNTIL [seconds] PACKAGE com.example.app
     * WAIT_UNTIL [seconds] UNLOCKED
     *
     * The seconds come first so a label may contain any words (including
     * numbers) after TEXT. Without seconds the timeout is the default
     * (60 s); the plan's own 90 s cap still bounds the whole run. This is
     * the biometric hand-off: the step holds the phone.run call open while
     * the user authenticates, then the following steps continue in the
     * same run instead of the agent's turn ending on the lock screen.
     */
    private static Step waitUntilStep(Line line) throws ParseError {
        String rest = line.argument;
        if (rest.isEmpty()) throw line.error(Reason.missingArgument);
        double timeout = DEFAULT_WAIT_UNTIL_SECONDS;
        String first = firstWord(rest);
        if (isPlainDecimal(first)) {
            timeout = Double.parseDouble(first);
            if (timeout < MIN_WAIT_UNTIL_SECONDS || timeout > MAX_WAIT_UNTIL_SECONDS) {
                throw line.error(Reason.badNumber);
            }
            rest = trimmed(rest.substring(first.length()));
            if (rest.isEmpty()) throw line.error(Reason.missingArgument);
            first = firstWord(rest);
        }
        String kind = keyword(first);
        String tail = trimmed(rest.substring(first.length()));
        switch (kind) {
            case "text": {
                if (tail.isEmpty()) throw line.error(Reason.missingArgument);
                Line fake = new Line(line.number, "see " + tail);
                return Step.waitUntil(WaitCondition.TEXT, alternatives(fake), timeout);
            }
            case "package": {
                if (tail.isEmpty()) throw line.error(Reason.missingArgument);
                if (!isPackageName(tail)) throw line.error(Reason.badNumber);
                return Step.waitUntil(WaitCondition.PACKAGE,
                        Collections.singletonList(tail), timeout);
            }
            case "unlocked":
                if (!tail.isEmpty()) throw line.error(Reason.unexpectedArgument);
                return Step.waitUntil(WaitCondition.UNLOCKED, null, timeout);
            default:
                throw line.error(Reason.missingArgument);
        }
    }

    private static String firstWord(String s) {
        int i = 0;
        while (i < s.length() && !isWhitespace(s.codePointAt(i))) {
            i += Character.charCount(s.codePointAt(i));
        }
        return s.substring(0, i);
    }

    /** A dotted package name: segments of letters/digits/underscore, no leading digit. */
    static boolean isPackageName(String s) {
        if (s.length() < 3 || s.length() > 255) return false;
        String[] parts = s.split("\\.", -1);
        if (parts.length < 2) return false;
        for (String part : parts) {
            if (part.isEmpty() || isAsciiDigit(part.charAt(0))) return false;
            for (int i = 0; i < part.length(); i++) {
                char c = part.charAt(i);
                if (!isAsciiLetter(c) && !isAsciiDigit(c) && c != '_') return false;
            }
        }
        return true;
    }

    private static String typedText(Line line) throws ParseError {
        if (line.argument.isEmpty()) throw line.error(Reason.missingArgument);
        String value = line.argument;
        if (value.codePointCount(0, value.length()) >= 2 && value.startsWith("\"") && value.endsWith("\"")) {
            value = value.substring(1, value.length() - 1);
        }
        boolean control = value.codePoints().anyMatch(cp -> cp < 0x20 || cp == 0x7F);
        if (value.isEmpty() || characterCount(value) > MAX_TYPED_LENGTH || control) {
            throw line.error(Reason.notTypeable);
        }
        return value;
    }

    /** Grapheme clusters, the way a person counts characters (a kana and its voicing mark are one). */
    static int characterCount(String s) {
        BreakIterator it = BreakIterator.getCharacterInstance(Locale.ROOT);
        it.setText(s);
        int n = 0;
        int from = it.first();
        for (int to = it.next(); to != BreakIterator.DONE; from = to, to = it.next()) {
            int cp = s.codePointAt(from);
            // Java's iterator leaves a half-width kana's voicing mark (and a few other
            // combining marks) as a character of its own; a person does not.
            if (n > 0 && (cp == 0xFF9E || cp == 0xFF9F || cp == 0x3099 || cp == 0x309A
                    || Character.getType(cp) == Character.NON_SPACING_MARK
                    || Character.getType(cp) == Character.ENCLOSING_MARK)) {
                continue;
            }
            n++;
        }
        return n;
    }

    /**
     * What the iPhone version types into Spotlight to find an app: the ASCII letters and
     * digits of the first name that has any, else the name as written. Android looks the
     * launcher label up directly and does not need it, but it is kept so the two plan
     * implementations stay comparable.
     */
    public static String searchQuery(List<String> names) {
        for (String name : names) {
            StringBuilder ascii = new StringBuilder();
            for (int i = 0; i < name.length(); i++) {
                char c = name.charAt(i);
                if (c < 0x80 && (isAsciiLetter(c) || isAsciiDigit(c))) ascii.append(c);
            }
            String query = ascii.length() == 0 ? name : ascii.toString();
            if (!query.isEmpty()) return query;
        }
        return null;
    }

    // --------------------------------------------------------------- rendering

    public static String render(PilotPlan plan) { return String.join("\n", canonicalLines(plan)); }

    public static String oneLine(PilotPlan plan) { return String.join("; ", canonicalLines(plan)); }

    private static List<String> canonicalLines(PilotPlan plan) {
        List<String> lines = new ArrayList<>();
        lines.add("ADVPILOT " + VERSION);
        for (Step step : plan.steps) lines.add(canonicalLine(step));
        lines.add("END");
        return lines;
    }

    private static String canonicalLine(Step step) {
        switch (step.verb) {
            case OPEN:
            case TAP:
            case SEE:
                return step.verb.name() + " " + String.join(" | ", step.labels);
            case SCROLL:
                return "SCROLL " + step.direction.name();
            case WAIT:
                return "WAIT " + decimal(step.seconds);
            case WAIT_UNTIL: {
                String head = "WAIT_UNTIL " + decimal(step.seconds) + " " + step.condition.name();
                return step.labels.isEmpty() ? head
                        : head + " " + String.join(" | ", step.labels);
            }
            case TYPE:
                // Always quoted: outer spaces would not survive parse otherwise.
                return "TYPE \"" + step.text + "\"";
            default:
                return step.verb.name();
        }
    }

    private static String decimal(double seconds) {
        String s = Double.toString(seconds);
        return s.endsWith(".0") ? s.substring(0, s.length() - 2) : s;
    }
}
