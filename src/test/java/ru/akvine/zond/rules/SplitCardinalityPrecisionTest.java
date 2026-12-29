package ru.akvine.zond.rules;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import ru.akvine.zond.enums.Confidence;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.logical.IndexWithoutLengthCheckRule;
import ru.akvine.zond.rules.logical.SplitDelimiter;

import java.util.List;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;

public class SplitCardinalityPrecisionTest {
    private final IndexWithoutLengthCheckRule rule = new IndexWithoutLengthCheckRule();

    @ParameterizedTest
    @ValueSource(strings = {":", ".", "!", "()", "xy", "aa", "aba", "<>", "💬", "|", "\\", "\\E"})
    public void comparesWithJdkIncludingTrailingEmptyFieldsAndOverlappingMatches(String separator) {
        Pattern pattern = Pattern.compile(separator, Pattern.LITERAL);
        SplitDelimiter delimiter = new SplitDelimiter(separator);
        for (String input : List.of("", separator, separator.repeat(3), separator + "x", "x" + separator,
                "ababa", "aaaa", "a" + separator.repeat(2) + "b" + separator, "nonmatching")) {
            for (int limit : new int[]{Integer.MIN_VALUE, -1, 0, 1, 2, 3, 5, Integer.MAX_VALUE}) {
                int fields = delimiter.count(input, limit, false);
                int tokens = delimiter.count(input, limit, true);
                assertThat(fields).isEqualTo(pattern.split(input, limit).length)
                        .isEqualTo(input.split(Pattern.quote(separator), limit).length);
                assertThat(tokens).isEqualTo(pattern.splitWithDelimiters(input, limit).length)
                        .isEqualTo(input.splitWithDelimiters(Pattern.quote(separator), limit).length);
            }
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {".", "", "(ab)+", "\\d", "[a-c]", "[^:]", "\\Qx\\E.\\Qy\\E", "foo(?=bar)", "\\s+"})
    public void doesNotAssumeArbitraryPatternsAreLiteral(String pattern) {
        assertThat(SplitDelimiter.pattern(pattern)).isNull();
    }

    @Test
    public void reportsOnlyOutOfBoundsAndNeverEchoesLiteralsInEvidence() {
        String source = """
                import java.util.regex.Pattern;
                class Data {
                    public static final Pattern CODE = Pattern.compile(".", Pattern.LITERAL);
                    public String first() { return "::".split(":")[0]; }
                    public String valid() { return "".split(":")[0]; }
                    public String end() { return "hidden-value|".split("\\\\|", 2)[1]; }
                    public String missing() { return "hidden-value|".split("\\\\|", 0)[1]; }
                    public String repeated() {
                        final int slot = 2;
                        String[] cells = CODE.split("x..", -1);
                        String[] copy = cells;
                        return copy[slot];
                    }
                    public String match() { return "c..".splitWithDelimiters(Pattern.quote(".."), 0)[1]; }
                    public String unknown(String text) { return text.splitWithDelimiters("[:=]", 2)[3]; }
                    public String token() { return CODE.splitWithDelimiters("x.", 0)[2]; }
                    public String later(String text) { return text.split("[:=]", 1)[1]; }
                }
                """;
        List<Violation> findings = RuleTests.check(rule, source);
        assertThat(findings).extracting(Violation::line).containsExactly(4, 7, 15, 16, 17);
        assertThat(findings).allSatisfy(issue -> {
            assertThat(issue.message()).doesNotContain("hidden-value");
            assertThat(issue.confidenceOrDefault()).isEqualTo(Confidence.CONFIRMED);
        });
    }

    @Test
    public void distinguishesLocalImplementationsAndTheArrayValueActuallyRead() {
        String source = """
                class Decoder {
                    public String[] split(String payload) { return new String[]{payload, "ok"}; }
                    public String custom(Decoder parser) { return parser.split("v")[1]; }
                    public String changed(String text) {
                        String[] parts = text.split("::");
                        parts = new String[]{"x", "y"};
                        return parts[1];
                    }
                    public String original(String text) {
                        String[] parts = text.split("::");
                        String[] original = parts;
                        parts = new String[]{"x", "y"};
                        return original[1];
                    }
                    public String assigned(String text) {
                        String[] parts;
                        parts = text.split("::");
                        return parts[1];
                    }
                    public String handled(String text) {
                        try {
                            return text.split("::")[1];
                        } catch (ArrayIndexOutOfBoundsException error) {
                            return "";
                        }
                    }
                }
                """;
        assertThat(RuleTests.lines(rule, source)).containsExactly(13, 18);
    }

    @Test
    public void guardsBeforeAndAfterSplittingHaveDifferentStrengthWithAndWithoutLimit() {
        String source = """
                import java.util.*;
                import java.util.regex.Pattern;
                class Guarded {
                    public static final Pattern COLON = Pattern.compile(":");
                    public String absent(String s) {
                        if (!s.contains(":")) { return null; }
                        return s.split(":")[1];
                    }
                    public String matched(String s) {
                        if (!s.contains(":ok")) { return null; }
                        return COLON.split(s)[1];
                    }
                    public String later(String s) {
                        String[] parts = s.split(":", 2);
                        return s.contains(":") ? parts[1] : null;
                    }
                    public String trimmed(String s) {
                        if (s.endsWith(":") || !s.contains(":")) { return null; }
                        return s.split(":")[1];
                    }
                    public String combined(String s) {
                        String[] parts = s.splitWithDelimiters(":", 0);
                        return Arrays.asList(parts).size() > 2 ? parts[2] : null;
                    }
                    public String repeated(String s) {
                        String[] parts = COLON.split(s, 2);
                        if (parts.length <= 1) { return ""; }
                        return s.split(":", 2)[1];
                    }
                    public String dropped(String s) {
                        String[] parts = COLON.split(s, 2);
                        if (parts.length <= 1) { return ""; }
                        return s.split(":")[1];
                    }
                    public String different(String s, String t) {
                        if (s.split(":").length <= 1) { return ""; }
                        return t.split(":")[1];
                    }
                    public String changed(String s) {
                        String[] parts = COLON.split(s);
                        s = "x:ok";
                        if (s.contains(":ok")) { return parts[1]; }
                        return null;
                    }
                    public String checked(String s) {
                        String[] parts = COLON.split(s);
                        Objects.checkIndex(1, parts.length);
                        return parts[1];
                    }
                }
                """;
        assertThat(RuleTests.lines(rule, source)).containsExactly(7, 33, 37, 42);
    }

    @ParameterizedTest
    @ValueSource(strings = {"[a-z]+:X+", "[A-Z_0-9]+:[^:]+", "[^:]*[:][0-9a-z]+", "a::[a-zA-Z]"})
    public void guaranteedTextAfterTheDelimiterSurvivesTruncation(String regex) {
        String source = """
                class Parsed {
                    public String part(String value) {
                        if (!value.matches("%s")) { return null; }
                        return value.split(":")[1];
                    }
                }
                """.formatted(regex);
        assertThat(RuleTests.lines(rule, source)).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(strings = {"[a-z]+:X*", "[a-z_]+:[:a]+", "[a-z]+:[^0-9]+", "a[:x]?", "[a-z]+[A-Z:]X+"})
    public void optionalSuffixOrPossibleDelimiterDoesNotProveTheElementExists(String regex) {
        String source = """
                class Parsed {
                    public String part(String value) {
                        if (!value.matches("%s")) { return null; }
                        return value.split(":")[1];
                    }
                }
                """.formatted(regex);
        assertThat(RuleTests.lines(rule, source)).containsExactly(4);
    }
}
