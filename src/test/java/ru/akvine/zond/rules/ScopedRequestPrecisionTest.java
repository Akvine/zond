package ru.akvine.zond.rules;

import org.junit.jupiter.api.Test;
import ru.akvine.zond.rules.security.DisabledSecurityRule;
import ru.akvine.zond.rules.security.UnboundedRequestCollectionRule;
import ru.akvine.zond.rules.support.privacy.PrivateText;
import ru.akvine.zond.rules.support.privacy.SensitiveFindings;

import java.nio.file.Path;

import static org.assertj.core.api.Assertions.assertThat;

public class ScopedRequestPrecisionTest {
    private static final String SETUP = """
            class Settings {
                public void configure(HttpSecurity http, HttpSecurity other, String route) {
                    %s
                }
            }
            """;
    private static final String PERMIT = ".authorizeHttpRequests(auth -> auth.anyRequest().permitAll())";
    private static final String DEMO = "eyJ" + "UnitSample123WithNoPayload";
    private static final String HEADER = "Authorization: Bearer ";

    public static boolean warned(String statements) {
        return !RuleTests.check(new DisabledSecurityRule(), SETUP.formatted(statements)).isEmpty();
    }

    @Test
    public void scopedFilterIsNotAnApplicationWidePermission() {
        assertThat(warned("http.securityMatcher(\"/public/**\")" + PERMIT + ";")).isFalse();
        assertThat(warned("http.securityMatcher(\"/docs/**\", \"/health\")" + PERMIT + ".build();")).isFalse();
    }

    @Test
    public void priorScopeIsLimitedToTheSameBuilder() {
        assertThat(warned("http.securityMatcher(\"/static/**\"); http" + PERMIT + ";")).isFalse();
        assertThat(warned("other.securityMatcher(\"/static/**\"); http" + PERMIT + ";")).isTrue();
    }

    @Test
    public void legacyChainHasAnExplicitScope() {
        assertThat(warned("http.antMatcher(\"/health\").authorizeRequests().anyRequest().permitAll();")).isFalse();
    }

    @Test
    public void conditionalAndUnresolvedMatchersKeepTheSignal() {
        assertThat(warned("http.securityMatcher(route)" + PERMIT + ";")).isTrue();
        assertThat(warned("if (limited) { http.securityMatcher(\"/docs/**\"); } http" + PERMIT + ";")).isTrue();
    }

    @Test
    public void wildcardAndReplacementAreNotAProofOfRestriction() {
        assertThat(warned("http.securityMatcher(\"/docs\", \"/**\")" + PERMIT + ";")).isTrue();
        assertThat(warned("http.securityMatcher(\"/docs\").securityMatcher(\"/**\")" + PERMIT + ";")).isTrue();
        assertThat(warned("http.securityMatcher(\"/docs\")" + PERMIT + ".securityMatcher(\"/**\");")).isTrue();
        assertThat(warned("http.securityMatcher(\"/docs\"); http = other; http" + PERMIT + ";")).isTrue();
    }

    @Test
    public void ruleMatchersAreDifferentFromWholeChainMatchers() {
        assertThat(warned("http.authorizeHttpRequests(a -> a.requestMatchers(\"/health\").authenticated()"
                + ".anyRequest().permitAll());")).isTrue();
        assertThat(warned("http.securityMatcher(\"/docs\").authorizeHttpRequests(a -> other.anyRequest().permitAll());"))
                .isTrue();
    }

    @Test
    public void csrfConfigurationStillHasItsOwnFinding() {
        String body = "http.securityMatcher(\"/health\")" + PERMIT + ".csrf().disable();";
        assertThat(RuleTests.check(new DisabledSecurityRule(), SETUP.formatted(body))).singleElement()
                .satisfies(item -> assertThat(item.message()).contains("CSRF"));
    }

    @Test
    public void namesOfTestFixturesAreInsufficientForAnInboundContract() {
        String code = """
                class Recorder {
                    public record CapturedRequest(Map<String, String> headers) {}
                    public static class ExampleForm {
                        List<String> fields;
                    }
                }
                """;
        UnboundedRequestCollectionRule rule = new UnboundedRequestCollectionRule();
        assertThat(RuleTests.check(rule, Path.of("src/test/java/samples/Recorder.java"), code)).isEmpty();
        assertThat(RuleTests.check(rule, Path.of("src/main/java/example/test/Recorder.java"), code)).hasSize(2);
    }

    @Test
    public void explicitInputKeepsPriorityOverTestDirectory() {
        String code = """
                record BatchRequest(List<Long> ids) {}
                @RestController class Endpoint {
                    public void importItems(@RequestBody BatchRequest batch) {}
                }
                """;
        assertThat(RuleTests.check(new UnboundedRequestCollectionRule(),
                Path.of("src/test/java/demo/Api.java"), code)).hasSize(1);
    }

    public static boolean found(String text) {
        return new SensitiveFindings(Path.of("document.json")).content(1, text, false, true);
    }

    @Test
    public void clippedHeaderInEmbeddedDocumentationIsStillRedacted() {
        String sample = "```http\\n" + HEADER + DEMO + "...\\n```";
        assertThat(found(sample)).isFalse();
        assertThat(PrivateText.mask(sample)).contains(PrivateText.MASK).doesNotContain(DEMO);
    }

    @Test
    public void completeValueWithinTheSameExampleRemainsDetectable() {
        String value = HEADER + DEMO + ".unitPayload123456789.unitSignature123456789";
        assertThat(found("```http\\n" + value + "\\n```")).isTrue();
        assertThat(found("```http\\n" + HEADER + DEMO + "...\\n" + value + "\\n```")).isTrue();
    }

    @Test
    public void aStandaloneValueOrOpaqueKeyIsNeverExemptByPunctuationAlone() {
        assertThat(found(HEADER + DEMO + "...")).isTrue();
        assertThat(found("```http\\n" + HEADER + "unit9SampleKeyOnly...\\n```")).isTrue();
        assertThat(found("```http\\n" + HEADER + DEMO + "\\n```")).isTrue();
    }

    @Test
    public void unrelatedMarkdownFencesCannotExcuseConfigurationBetweenThem() {
        String example = "```http\\nGET /\\n```\\n";
        assertThat(found(example + HEADER + DEMO + "...\\n" + example)).isTrue();
    }

    @Test
    public void isolatedPathRestrictionsDoNotSuppressOtherChains() {
        String body = "http.securityMatcher(\"/static/**\")" + PERMIT + "; other" + PERMIT + ";";
        assertThat(RuleTests.check(new DisabledSecurityRule(), SETUP.formatted(body))).hasSize(1);
    }
}
