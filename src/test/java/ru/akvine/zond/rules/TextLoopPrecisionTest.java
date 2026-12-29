package ru.akvine.zond.rules;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import ru.akvine.zond.rules.logical.IndexWithoutLengthCheckRule;
import ru.akvine.zond.rules.support.CounterProgression;

import static org.assertj.core.api.Assertions.assertThat;

public class TextLoopPrecisionTest {
    private final IndexWithoutLengthCheckRule rule = new IndexWithoutLengthCheckRule();

    @Test
    public void computesExactExitForFixedStrideAndRejectsWrappingCounters() {
        for (int step = -4; step <= 4; step++) {
            if (step == 0) {
                continue;
            }
            for (int start = -5; start <= 5; start++) {
                for (int end = -9; end <= 9; end++) {
                    int exit = start;
                    while (step > 0 ? exit < end : exit > end) {
                        exit += step;
                    }
                    assertThat(CounterProgression.exit(start, end, step, true, false)).isEqualTo((long) exit);
                    exit = start;
                    while (step > 0 ? exit <= end : exit >= end) {
                        exit += step;
                    }
                    assertThat(CounterProgression.exit(start, end, step, false, false)).isEqualTo((long) exit);
                }
            }
        }
        assertThat(CounterProgression.exit(0, Integer.MAX_VALUE, 2, true, false)).isNull();
        assertThat(CounterProgression.exit(0, Long.MAX_VALUE, 1, false, true)).isNull();
        assertThat(CounterProgression.exit(0, Long.MIN_VALUE, -1, false, true)).isNull();
        assertThat(CounterProgression.exit(0, Long.MAX_VALUE, 1, true, true)).isEqualTo(Long.MAX_VALUE);
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
            "int i=0; i<6; i+=2 | s.charAt(i) | 5",
            "int i=0; i<6; ++i | s.codePointAt(i+1) | 7",
            "int i=8; i>=1; i-=2 | s.codePointBefore(i) | 8",
            "int i=1; i<=8; i+=3 | s.substring(0,i) | 7",
            "int i=0; 8>i; i++ | s.subSequence(0,i+2) | 9",
            "int i=0; i<=7; ++i | s.substring(i+1) | 8"
    })
    public void usesTheLastReachableIndexAndHonorsTheGuard(String loop, String operation, int minimum) {
        String source = """
                class Token {
                    public Object last(String s) {
                        if (s.length() < %d) { return ""; }
                        Object result = null;
                        for (%s) { result = %s; }
                        return result;
                    }
                }
                """;
        assertThat(RuleTests.lines(rule, source.formatted(minimum, loop, operation))).isEmpty();
        assertThat(RuleTests.lines(rule, source.formatted(minimum - 1, loop, operation))).containsExactly(5);
    }

    @Test
    public void matchesTheReceiverAndTheExactBoundaryIncludingEarlyExits() {
        String source = """
                class Token {
                    public void read(String s, String other) {
                        String snapshot = s;
                        int n = s.length();
                        for (int i=0; i<n; i++) { s.charAt(i); }
                        for (int i=0; i<n; i++) { s.charAt(i + 1); }
                        for (int i=0; i<n; i++) { s.substring(i + 1); }
                        for (int i=0; i<=n; i++) {
                            if (i == snapshot.length()) { break; }
                            s.charAt(i);
                        }
                        for (int i=0; i<=n; i++) {
                            if (i == other.length()) { continue; }
                            s.charAt(i);
                        }
                        for (int i=0; i<8; i++) {
                            if (i >= s.length()) { break; }
                            s.charAt(i);
                        }
                        for (int i=0; i<=n; i++) {
                            int position = i;
                            s.charAt(position);
                        }
                    }
                }
                """;
        assertThat(RuleTests.lines(rule, source)).containsExactly(6, 14, 22);
    }

    @Test
    public void distinguishesLowerBoundsAndLeavingALoopFromSkippingOneIteration() {
        String source = """
                class Parsed {
                    public void use(String s) {
                        for (int i=0; i<s.length(); i++) { s.charAt(i-1); }
                        for (int i=0; i<s.length(); i++) {
                            boolean valid = i > 0;
                            if (!valid) { continue; }
                            s.codePointBefore(i);
                        }
                        for (int i=0; i<s.length(); i++) { s.codePointBefore(i); }
                        for (int i=0; i<10; i++) {
                            if (i == s.length()) { break; }
                            s.charAt(i);
                        }
                        for (int i=0; i<10; i++) {
                            if (i == s.length()) { continue; }
                            s.charAt(i);
                        }
                        for (int i=0; i<=s.length() + 1; i++) {
                            if (i == s.length()) { continue; }
                            s.charAt(i);
                        }
                        for (int i=0; i<0; i++) { s.charAt(i-1); }
                    }
                }
                """;
        assertThat(RuleTests.lines(rule, source)).containsExactly(3, 9, 16, 20);
    }
}
