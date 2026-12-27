package ru.akvine.zond.rules;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import ru.akvine.zond.rules.logical.IndexWithoutLengthCheckRule;
import ru.akvine.zond.rules.logical.IndexOutOfBoundsRule;
import ru.akvine.zond.rules.support.text.TextPredicates;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

public class TextIndexPrecisionTest {
    private static String parser(String body) {
        return """
                class Contact {
                    public void mask(String text, String other, int point) {
                        %s
                    }
                }
                """.formatted(body);
    }

    private static void safe(String body) {
        String source = parser(body);
        assertThat(RuleTests.lines(new IndexWithoutLengthCheckRule(), source)).isEmpty();
        assertThat(RuleTests.lines(new IndexOutOfBoundsRule(), source)).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(strings = {"text.indexOf('@')", "text.lastIndexOf(\"@\")", "text.indexOf(point)"})
    public void successfulSearchProvidesALowerBoundForTheSameString(String search) {
        String guard = "int at = " + search + "; if (at < 1) { return; } ";
        safe(guard + "String masked = text.charAt(0) + \"***\" + text.substring(at);");
        safe(guard + "text.charAt(1);");
        safe(guard + "text.substring(text.length() - 2);");
        IndexWithoutLengthCheckRule rule = new IndexWithoutLengthCheckRule();
        assertThat(RuleTests.lines(rule, parser(guard + "text.charAt(2);"))).containsExactly(3);
        assertThat(RuleTests.lines(rule, parser(guard + "text = other; text.charAt(0);"))).containsExactly(3);
    }

    @Test
    public void distinguishesEmptyStringsFromCodePointsAndCountsTheFullNeedle() {
        safe("if (text.indexOf(0x1F600) != -1) { text.substring(0, 2); }");
        safe("if (text.indexOf(\"::\") >= 0) { text.codePointAt(1); }");
        safe("if (text.indexOf(point) >= 0) { text.charAt(0); }");
        for (String value : new String[]{"other", "\"\""}) {
            String body = "if (text.indexOf(" + value + ") >= 0) { text.charAt(0); }";
            assertThat(RuleTests.lines(new IndexWithoutLengthCheckRule(), parser(body))).containsExactly(3);
        }
        assertThat("".indexOf("")).isZero();
        assertThat(Character.charCount(0x1F600)).isEqualTo(2);
    }

    @Test
    public void relatesBothEndpointsToOneLengthAndKeepsTheOriginalReference() {
        String first = "String alias = text; int n = alias.length(); ";
        String cut = "text.substring(3, n - 2);";
        safe(first + "if (alias.length() >= 5) { " + cut + " }");
        String shortGuard = first + "if (n >= 4) { " + cut + " }";
        assertThat(RuleTests.lines(new IndexWithoutLengthCheckRule(), parser(shortGuard))).containsExactly(3);
        String changed = first + "text = other; if (!alias.isEmpty()) { text.charAt(0); }";
        assertThat(RuleTests.lines(new IndexWithoutLengthCheckRule(), parser(changed))).containsExactly(3);
        assertThatThrownBy(() -> "abcd".substring(3, 2)).isInstanceOf(IndexOutOfBoundsException.class);
    }

    @Test
    public void presenceOfASeparatorOnlyGuaranteesTheNextPartWhenTrailingFieldsSurvive() {
        String guard = "if (text.lastIndexOf(':') < 0) { return; } ";
        safe(guard + "String second = text.split(\":\", -1)[1];");
        safe(guard + "String second = text.split(\":\", 2)[1];");
        assertThat(RuleTests.lines(new IndexWithoutLengthCheckRule(),
                parser(guard + "String second = text.split(\":\")[1];"))).containsExactly(3);
        assertThat("key:".split(":")).containsExactly("key");
        assertThat("key:".split(":", 2)).containsExactly("key", "");
    }

    @ParameterizedTest
    @ValueSource(strings = {"text = other;", "text = text.replace(\"@\", \"\");", "text = text.substring(0, 0);"})
    public void anEarlierMembershipTestDoesNotProtectAnotherValue(String change) {
        String guard = "if (!text.contains(\"@\")) { return; } ";
        String use = " text.substring(text.indexOf('@'));";
        safe(guard + "text = text.trim();" + use);
        assertThat(RuleTests.lines(new IndexOutOfBoundsRule(), parser(guard + change + use))).containsExactly(3);
        assertThat(RuleTests.lines(new IndexOutOfBoundsRule(),
                parser((guard + "text = text.strip();" + use).replace("@", " ")))).containsExactly(3);
    }

    @ParameterizedTest
    @ValueSource(strings = {"Long", "Integer", "long", "int"})
    public void preservesNumericBoundsWhenFormattingPrimitiveAndBoxedAmounts(String type) {
        String code = """
                class Receipt {
                    private static final int SCALE = 2;
                    public String majorUnits(%s amount) {
                        if (amount < 100) { return ""; }
                        String digits = String.valueOf(amount);
                        return digits.substring(0, digits.length() - SCALE);
                    }
                }
                """.formatted(type);
        IndexWithoutLengthCheckRule rule = new IndexWithoutLengthCheckRule();
        assertThat(RuleTests.lines(rule, code)).isEmpty();
        assertThat(RuleTests.lines(rule, code.replace("< 100", "< 9"))).containsExactly(6);
        assertThat(RuleTests.lines(rule, code.replace("< 100", ">= 0"))).isEmpty();
        assertThat(RuleTests.lines(rule, code.replace("< 100", "> 0"))).containsExactly(6);
        assertThat(RuleTests.lines(rule, code.replace("< 100", "> -10").replace("SCALE = 2", "SCALE = 3"))).isEmpty();
    }

    @Test
    public void computesOnlyTheNonOverlappingPartOfBothGuards() {
        String html = "if (text.startsWith(\"<p>\") && text.endsWith(\"</p>\")) {"
                + " text = text.substring(3, text.length() - 4); }";
        safe(html);
        IndexWithoutLengthCheckRule rule = new IndexWithoutLengthCheckRule();
        assertThat(RuleTests.lines(rule, parser(html.replace("</p>", "p>yz")))).containsExactly(3);
        assertThat(RuleTests.lines(rule, parser(html.replace("text.endsWith", "other.endsWith")))).containsExactly(3);
        assertThat(RuleTests.lines(rule, parser(html.replace("&&", "||")))).containsExactly(3);
        assertThat(TextPredicates.minimum("abab", "abab")).isEqualTo(4);
        assertThat(TextPredicates.minimum("xyab", "abab")).isEqualTo(6);
    }

    @Test
    public void comparesAllShortOverlapsWithAnIndependentSearch() {
        for (int first = 2; first < 64; first++) {
            for (int second = 2; second < 64; second++) {
                String prefix = Integer.toBinaryString(first).substring(1);
                String suffix = Integer.toBinaryString(second).substring(1);
                int n = Math.min(prefix.length(), suffix.length());
                while (!prefix.endsWith(suffix.substring(0, n))) {
                    --n;
                }
                assertThat(TextPredicates.minimum(prefix, suffix)).isEqualTo(prefix.length() + suffix.length() - n);
            }
        }
    }

    @Test
    public void bindsTheRightLengthAndParameterOfAStaticallyResolvedHelper() {
        String source = """
                import lombok.experimental.UtilityClass;
                @UtilityClass
                public class Receiver {
                    private final int PAYLOAD = 14;
                    public boolean valid(String value, int expected) {
                        return value != null && value.length() == expected && value.chars().allMatch(Character::isDigit);
                    }
                    public String extract(String text, String other) {
                        if (!valid(text, PAYLOAD + 1)) { return ""; }
                        return text.substring(0, PAYLOAD);
                    }
                }
                """;
        IndexWithoutLengthCheckRule rule = new IndexWithoutLengthCheckRule();
        assertThat(RuleTests.lines(rule, source)).isEmpty();
        assertThat(RuleTests.lines(rule, source.replace("PAYLOAD + 1", "PAYLOAD - 1"))).containsExactly(10);
        assertThat(RuleTests.lines(rule, source.replace("valid(text", "valid(other"))).containsExactly(10);
        assertThat(RuleTests.lines(rule, source.replace("@UtilityClass", ""))).containsExactly(10);
        assertThat(RuleTests.lines(rule, source.replace("== expected", "< expected"))).containsExactly(10);
    }
}
