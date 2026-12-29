package ru.akvine.zond.rules;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import ru.akvine.zond.enums.Confidence;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.logical.IndexOutOfBoundsRule;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

public class StringIndexFlowPrecisionTest {
    private final IndexOutOfBoundsRule rule = new IndexOutOfBoundsRule();

    @ParameterizedTest
    @CsvSource({
            "s.charAt(i), 2, 3",
            "s.codePointAt(i), 2, 3",
            "s.codePointBefore(i), 3, 0",
            "s.codePointBefore(i), 3, 4",
            "s.substring(i), 3, 4",
            "'s.substring(0,i)', 3, 4",
            "'s.subSequence(1,i)', 3, 0"
    })
    public void carriesLengthAndIndexAcrossProjectCallsWithIndependentContexts(String operation, int safe, int invalid) {
        String worker = """
                public final class Extract {
                    public static Object read(String s, int i) {
                        return %s;
                    }
                    public static Object forward(int at, String value) {
                        return read(value, at);
                    }
                }
                """.formatted(operation);
        String caller = """
                public class Caller {
                    public static final String INPUT = "a💡";
                    public Object valid() { return Extract.forward(%1$d, INPUT); }
                    public Object invalid() { return Extract.forward(%2$d, INPUT); }
                    public Object local() {
                        String data = "    a💡 ".strip();
                        return Extract.read(data, %2$d);
                    }
                    public Object again() { return Extract.read(value(), %1$d); }
                    public String value() { return "xyz"; }
                }
                """.formatted(safe, invalid);
        List<Violation> findings = RuleTests.checkProject(rule, Map.of("Caller.java", caller, "Extract.java", worker));
        assertThat(findings).extracting(Violation::line).containsExactlyInAnyOrder(4, 7);
        assertThat(findings).allSatisfy(issue -> {
            assertThat(issue.message()).doesNotContain("a💡");
            assertThat(issue.confidenceOrDefault()).isEqualTo(Confidence.CONFIRMED);
        });
    }

    @Test
    public void preservesSnapshotsAndHonorsArgumentEvaluationOrder() {
        String source = """
                class Snapshot {
                    public static char read(String s, int i) {
                        String saved = s;
                        s = "long enough";
                        return saved.charAt(i);
                    }
                    public static char copied() { return read("abc", 3); }
                    public static char safe() { return read("abcd", 3); }
                    public static char first() {
                        String s = "abc";
                        return s.charAt((s = "xxxx").length() - 1);
                    }
                    public static char second() {
                        String s = "abc";
                        return s.charAt((s = "x").length());
                    }
                    public static char literal() { return read(value(), 3); }
                    public static String value() { return "abc"; }
                }
                """;
        assertThat(RuleTests.lines(rule, source)).containsExactly(7, 11, 17);
    }

    @Test
    public void recoveredExceptionsAndOverloadsAreNotFailures() {
        String source = """
                class SafeRead {
                    public static char at(String s, int i) { return s.charAt(i); }
                    public char safe() {
                        try { return at("x", 1); }
                        catch (IndexOutOfBoundsException error) { return '?'; }
                    }
                    public char fail() {
                        try { return at("x", 1); }
                        catch (IndexOutOfBoundsException error) { throw error; }
                    }
                    public char unsafe() {
                        try { return at("x", 1); }
                        catch (IllegalStateException error) { return '?'; }
                    }
                    public int codePointBefore(int i) { return i; }
                    public int custom() { return this.codePointBefore(0); }
                }
                """;
        assertThat(RuleTests.lines(rule, source)).containsExactly(8, 12);
    }

    @Test
    public void mixedResultsDoNotProveAnInvalidIndexOnEveryPath() {
        String source = """
                class Choice {
                    public static String value(boolean flag) { return flag ? "a" : "abcd"; }
                    public char read(boolean flag) { return value(flag).charAt(2); }
                    public int point(String text, int index) {
                        if (index <= 0 || index > text.length()) { return 0; }
                        return text.codePointBefore(index);
                    }
                }
                """;
        assertThat(RuleTests.lines(rule, source)).isEmpty();
    }
}
