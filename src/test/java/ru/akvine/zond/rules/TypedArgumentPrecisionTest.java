package ru.akvine.zond.rules;

import org.junit.jupiter.api.Test;
import ru.akvine.zond.enums.Confidence;
import ru.akvine.zond.rules.security.RegexFromArgumentRule;
import ru.akvine.zond.rules.security.RegexFromRequestRule;
import ru.akvine.zond.rules.security.ResponseWriteWithoutEscapingRule;

import static org.assertj.core.api.Assertions.assertThat;

public class TypedArgumentPrecisionTest {
    @Test
    public void distinguishesPatternAndInputForBothRegexRules() {
        String source = """
                import java.util.regex.Pattern;
                class Search {
                    static final Pattern DELIMITER = Pattern.compile(",");
                    @GetMapping void read(@RequestParam String text, @RequestParam String rule) {
                        DELIMITER.split(text);
                        Pattern.compile(",").split(text, 2);
                        String stringPattern = "test";
                        stringPattern.split(rule);
                        Pattern.compile(rule);
                        text.replaceAll(rule, "");
                    }
                    String[] words(String stringPattern, String[] params) {
                        DELIMITER.split(params[0]);
                        return stringPattern.split(params[0]);
                    }
                }
                """;
        assertThat(RuleTests.lines(new RegexFromRequestRule(), source)).containsExactly(8, 9, 10);
        assertThat(RuleTests.lines(new RegexFromArgumentRule(), source)).containsExactly(14);
    }

    @Test
    public void jsonResponseInATestFilterDoesNotImplyHtmlRendering() {
        String fixture = """
                class ApiTest {
                    @Test void check() {}
                    FilterChain mock() {
                        return (request, response) -> {
                            String value = request.getParameter("query");
                            response.setContentType("application/json; charset=utf-8");
                            response.getOutputStream().write(value.getBytes());
                        };
                    }
                }
                """;
        assertThat(RuleTests.check(new ResponseWriteWithoutEscapingRule(), fixture)).isEmpty();
        assertThat(RuleTests.lines(new ResponseWriteWithoutEscapingRule(),
                fixture.replace("application/json", "text/html"))).containsExactly(7);
    }

    @Test
    public void resolvesTheLastUnconditionalMediaTypeOnTheSameResponse() {
        String service = """
                class Handler {
                    @GetMapping void handle(@RequestParam String query, HttpServletResponse response,
                                            HttpServletResponse other, boolean html) {
                        response.setHeader("Content-Type", "application/problem+json");
                        other.getWriter().write(query);
                        response.getWriter().write(query);
                        response.setContentType("application/json");
                        if (html) { response.setContentType("text/html"); }
                        response.getWriter().write(query);
                    }
                }
                """;
        assertThat(RuleTests.check(new ResponseWriteWithoutEscapingRule(), service)).satisfiesExactly(
                first -> assertThat(first.message()).contains("HTML"),
                second -> {
                    assertThat(second.message()).contains("JSON").doesNotContain("HTML");
                    assertThat(second.confidence()).isEqualTo(Confidence.SUSPICION);
                },
                third -> assertThat(third.message()).contains("HTML"));
    }
}
