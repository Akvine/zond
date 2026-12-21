package ru.akvine.zond.rules;

import org.junit.jupiter.api.Test;
import ru.akvine.zond.rules.security.UnboundedAllocationSizeRule;
import ru.akvine.zond.rules.support.RegexFacts;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

public class DecimalSizePrecisionTest {
    private static final String VALIDATED = """
            import java.util.regex.Pattern;
            class Limits {
                private static Pattern plain = Pattern.compile("^[0-9]{1,3}(\\\\.[0-9]{1,3}){3}$");
                private static Pattern withLength = Pattern.compile("^([01]?\\\\d\\\\d?|2[0-4]\\\\d|25[0-5])\\\\.(\\\\d{1,3}\\\\.){2}\\\\d{1,3}/(\\\\d|[12]\\\\d|3[012])$");
                public static boolean valid(String text) {
                    return !text.isBlank() && (plain.matcher(text).matches() || withLength.matcher(text).matches());
                }
                public String render(String input) {
                    if (!valid(input) || !input.contains("/")) { return ""; }
                    String[] parts = input.split("/");
                    return StringUtils.leftPad("", Integer.parseInt(parts[1]), "1");
                }
            }
            """;

    @Test
    public void guardsBoundRunsOfDigitsEvenWhenTheWholeInputIsLong() {
        assertThat(RuleTests.check(new UnboundedAllocationSizeRule(), VALIDATED)).isEmpty();
        for (String code : List.of(VALIDATED.replace("3[012]", "[0-9]+"),
                VALIDATED.replace("3[012]", "[0-9]{2,30}"),
                VALIDATED.replace("!valid(input)", "!valid(others)"),
                VALIDATED.replace("!valid(input) ||", "!valid(input) &&"),
                VALIDATED.replace("return StringUtils", "parts[1] = external; return StringUtils"),
                VALIDATED.replace("return StringUtils", "mutate(parts); return StringUtils"),
                VALIDATED.replace("String[] parts", "input = read(); String[] parts"))) {
            assertThat(RuleTests.lines(new UnboundedAllocationSizeRule(), code)).as(code).containsExactly(11);
        }
    }

    @Test
    public void repetitionsAndEmptyAlternativesDoNotUnderestimateAdjacentDigits() {
        assertThat(longest("[0-9]{3}:[0-9]{1,2}")).isEqualTo(3);
        assertThat(longest("(?:[0-9]{1,3}\\.)+[0-9]{2}")).isEqualTo(3);
        assertThat(longest("\\d{2}(?:-)?\\d{2}")).isGreaterThanOrEqualTo(4);
        assertThat(longest("(?:\\d|x)*")).isGreaterThanOrEqualTo(10);
        assertThat(longest("([0-9]{2}x[0-9]{2}){2}")).isGreaterThanOrEqualTo(4);
        assertThat(longest("\\d{2}(a|)\\d{2}")).isGreaterThanOrEqualTo(4);
        assertThat(longest(".{1,20}")).isGreaterThanOrEqualTo(20);
        assertThat(longest("(?:\\d{100000}){100000}")).isGreaterThanOrEqualTo(100000);
        assertThat(RegexFacts.analyze("(?=prefix)", '/')).isEmpty();
    }

    public int longest(String pattern) {
        return RegexFacts.analyze(pattern, '/').orElseThrow().runs().longest();
    }
}
