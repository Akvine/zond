package ru.akvine.zond.rules;

import com.github.javaparser.ast.expr.MethodCallExpr;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import ru.akvine.zond.enums.Confidence;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.logical.IndexWithoutLengthCheckRule;
import ru.akvine.zond.rules.logical.TextWindow;

import java.nio.file.Path;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

public class TextWindowPrecisionTest {
    private final IndexWithoutLengthCheckRule rule = new IndexWithoutLengthCheckRule();

    @ParameterizedTest
    @ValueSource(strings = {"charAt", "codePointAt", "codePointBefore", "substring", "subSequence"})
    public void agreesWithJavaOnEveryPairOfAbsoluteAndEndRelativeOffsets(String operation) {
        for (int first = -2; first <= 4; first++) {
            for (int last = -2; last <= 4; last++) {
                for (int mask = 0; mask <= 3; mask++) {
                    if (mask > 1 && !operation.equals("substring") && !operation.equals("subSequence")) {
                        continue;
                    }
                    String lower = offset(first, (mask & 1) != 0);
                    String upper = offset(last, (mask & 2) != 0);
                    String arguments = operation.equals("substring") || operation.equals("subSequence")
                            ? lower + ", " + upper : lower;
                    String source = "class Check { public Object run(String s) { return s."
                            + operation + "(" + arguments + "); } }";
                    SourceFile file = RuleTests.parse(Path.of("Check.java"), source);
                    MethodCallExpr call = file.nodesOf(MethodCallExpr.class).getFirst();
                    TextWindow window = TextWindow.forCall(call);
                    for (String value : List.of("", "x", "💡", "abc", "ab💡", "01234", "abcd💡", "123456789")) {
                        int start = first + ((mask & 1) != 0 ? value.length() : 0);
                        int end = last + ((mask & 2) != 0 ? value.length() : 0);
                        assertThat(window.includes(value.length())).as("%s, длина %d", call, value.length())
                                .isEqualTo(succeeds(value, operation, start, end));
                    }
                }
            }
        }
    }

    public static boolean succeeds(String value, String operation, int first, int last) {
        try {
            switch (operation) {
                case "charAt" -> value.charAt(first);
                case "codePointAt" -> value.codePointAt(first);
                case "codePointBefore" -> value.codePointBefore(first);
                case "substring" -> value.substring(first, last);
                case "subSequence" -> value.subSequence(first, last);
                default -> throw new IllegalArgumentException(operation);
            }
            return true;
        } catch (IndexOutOfBoundsException error) {
            return false;
        }
    }

    public static String offset(int delta, boolean relative) {
        if (!relative) {
            return Integer.toString(delta);
        }
        return "s.length()" + (delta >= 0 ? "+" : "") + delta;
    }

    @Test
    public void derivesKnownLengthsWithoutRepeatingTheInputAndKeepsTheStrongestRequirement() {
        String source = """
                class Label {
                    public String combine(String s) {
                        return s.substring(0, 3) + "***" + s.substring(6);
                    }
                    public String invalid(String s) { return s.substring(s.length() - 2, 4); }
                    public String bounded(String s) {
                        if (s.length() < 4 || s.length() > 6) { return null; }
                        return s.substring(s.length() - 2, 4);
                    }
                    public String shortValue() { return "hidden-value ".strip().substring(14); }
                    public String valid() { return "    a-b   ".trim().replace("-", "").substring(2); }
                    public int before(String s) { return s.codePointBefore(0); }
                    public char outside(String s) { return s.charAt(s.length()); }
                    public char range(String s) {
                        if (!s.matches("[a-z]{3,5}")) { return ' '; }
                        return s.charAt(2);
                    }
                }
                """;
        List<Violation> findings = RuleTests.check(rule, source);
        assertThat(findings).extracting(Violation::line).containsExactly(3, 5, 10, 12, 13);
        assertThat(findings.getFirst().message()).contains("не менее 6");
        assertThat(findings.get(1).message()).contains("от 4 до 6");
        assertThat(findings.subList(2, 5)).allSatisfy(issue -> {
            assertThat(issue.message()).doesNotContain("hidden-value");
            assertThat(issue.confidenceOrDefault()).isEqualTo(Confidence.CONFIRMED);
        });
    }

    @Test
    public void sameProjectionAndValueAreRequiredEvenWhenGuardUsesAnAlias() {
        String source = """
                class Parsed {
                    public String trimmed(String s) {
                        if (s.length() < 3) { return ""; }
                        return s.trim().substring(3);
                    }
                    public String safe(String s) {
                        String digits = s.replaceAll("[^0-9]", "");
                        if (digits.length() < 8) { return ""; }
                        return s.replaceAll("[^0-9]", "").substring(3, 8);
                    }
                    public String changed(String s) {
                        String clean = s.replaceAll("[^0-9]", "");
                        if (clean.length() < 3) { return ""; }
                        s = fetch();
                        return s.replaceAll("[^0-9]", "").substring(3);
                    }
                    public String other(String s) {
                        if (s.replaceAll("_", "").length() < 3) { return ""; }
                        return s.replaceAll("-", "").substring(3);
                    }
                    public String alternatives(boolean flag, String s) {
                        return flag ? s.substring(2) : s.substring(5);
                    }
                    public String fetch() { return ""; }
                }
                """;
        assertThat(RuleTests.lines(rule, source)).containsExactly(4, 15, 19, 22, 22);
    }
}
