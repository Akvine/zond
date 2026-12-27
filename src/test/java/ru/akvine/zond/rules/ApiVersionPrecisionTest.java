package ru.akvine.zond.rules;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.logical.ContradictoryApiVersionDefaultRule;
import ru.akvine.zond.rules.logical.InvalidApiVersionRule;
import ru.akvine.zond.rules.logical.InvalidApiVersionSegmentRule;
import ru.akvine.zond.rules.logical.MissingApiVersionResolverRule;
import ru.akvine.zond.rules.logical.UnsupportedMappedApiVersionRule;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static ru.akvine.zond.rules.EnterpriseSamples.sample;

public class ApiVersionPrecisionTest {
    private static final String HEAD = """
            import org.springframework.web.bind.annotation.*;
            import org.springframework.web.servlet.config.annotation.*;
            @RestController @EnableWebMvc @RequestMapping("/api")
            class Items implements WebMvcConfigurer {
                @Override public void configureApiVersioning(ApiVersionConfigurer config) {
                    %s
                }
                @GetMapping(path="/{version}/items", version="%s")
                public String get() { return "items"; }
            }
            """;
    private static final String HEADER = "config.useRequestHeader(\"Api-Version\")";

    private List<Violation> scan(EnterpriseRule rule, String config, String version) {
        return rule.checkContext(sample(HEAD.formatted(config, version)));
    }

    private List<Violation> properties(EnterpriseRule rule, String version, String settings) {
        String controller = HEAD.formatted("", version).replace("@EnableWebMvc", "@SpringBootApplication");
        return rule.checkContext(sample("@@application.properties\n" + settings
                + "\n@@Items.java\n" + controller));
    }

    @ParameterizedTest
    @ValueSource(strings = {"latest", "1.0-beta", "1.2.3.4", "1++", "1..2", "1.0.", "2147483648"})
    public void validateOnlyVersionsUsingStandardParser(String version) {
        InvalidApiVersionRule rule = new InvalidApiVersionRule();
        assertThat(scan(rule, HEADER + ";", version)).hasSize(1);
        assertThat(scan(rule, HEADER + ".setVersionParser(new RawParser());", version)).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(strings = {"v1", "1+", "v02.02", "1.02.003+", "2026", "preview-1.0"})
    public void acceptValidSpringVersionsAndInclusiveRanges(String version) {
        assertThat(scan(new InvalidApiVersionRule(), HEADER + ";", version)).isEmpty();
    }

    @Test
    public void checkExplicitVersionsOutsideAnnotationsAndDoNotAssumeAPlusIsAllowed() {
        InvalidApiVersionRule rule = new InvalidApiVersionRule();
        assertThat(scan(rule, HEADER + ".setDefaultVersion(\"1+\");", "1")).hasSize(1);
        assertThat(scan(rule, HEADER + ".addSupportedVersions(\"1\", \"beta\");", "1")).hasSize(1);
        assertThat(scan(rule, HEADER + ".setDefaultVersion(getDefault());", "1")).isEmpty();
    }

    @Test
    public void requireAResolverOnlyWithApplicationEvidence() {
        MissingApiVersionResolverRule rule = new MissingApiVersionResolverRule();
        assertThat(scan(rule, "", "1")).hasSize(1);
        assertThat(scan(rule, "config.addSupportedVersions(\"1\");", "1")).hasSize(1);
        assertThat(scan(rule, "config.useVersionResolver(request -> \"1\");", "1")).isEmpty();
        assertThat(scan(rule, "config.useQueryParam(\"version\");", "1")).isEmpty();
        assertThat(scan(rule, "configureElsewhere(config);", "1")).isEmpty();
        assertThat(scan(rule, "", "")).isEmpty();
        assertThat(rule.checkContext(sample(HEAD.formatted("", "1").replace("@EnableWebMvc", "")))).isEmpty();
        assertThat(properties(rule, "1", "spring.mvc.apiversion.use.header=Api-Version")).isEmpty();
        assertThat(properties(rule, "1", "spring.config.import=optional:configserver:")).isEmpty();
    }

    @Test
    public void takeTheLastUnconditionalSettingAndRecognizeUnknownBranches() {
        ContradictoryApiVersionDefaultRule rule = new ContradictoryApiVersionDefaultRule();
        String both = HEADER + ".setDefaultVersion(\"1\").setVersionRequired(true);";
        assertThat(scan(rule, both, "1")).hasSize(1);
        assertThat(scan(rule, both + "config.setVersionRequired(false);", "1")).isEmpty();
        assertThat(scan(rule, "if (available()) { " + both + " }", "1")).isEmpty();
        assertThat(scan(rule, HEADER + ".setDefaultVersion(\"1\");", "1")).isEmpty();
        assertThat(properties(rule, "1", """
                spring.mvc.apiversion.use.header=Version
                spring.mvc.apiversion.default=1
                spring.mvc.apiversion.required=true
                """)).singleElement().extracting(Violation::line).isEqualTo(3);
    }

    @Test
    public void pathSegmentsCountTheClassPrefixAndIgnoreOtherResolvers() {
        InvalidApiVersionSegmentRule rule = new InvalidApiVersionSegmentRule();
        assertThat(scan(rule, "config.usePathSegment(3);", "1")).hasSize(1);
        assertThat(scan(rule, "config.usePathSegment(-1);", "1")).hasSize(1);
        assertThat(scan(rule, "config.usePathSegment(0);", "1")).hasSize(1);
        assertThat(scan(rule, "config.usePathSegment(1);", "1")).isEmpty();
        assertThat(scan(rule, "config.usePathSegment(3, path -> false);", "1")).isEmpty();
        assertThat(scan(rule, HEADER + ".usePathSegment(9);", "1")).isEmpty();
        assertThat(properties(rule, "1", "spring.mvc.apiversion.use.path-segment=2")).hasSize(1);
        assertThat(properties(rule, "1", "spring.mvc.apiversion.use.path-segment=1")).isEmpty();
    }

    @Test
    public void versionAllowListNeedsAtLeastOneMatchingVersionWhenDetectionIsOff() {
        UnsupportedMappedApiVersionRule rule = new UnsupportedMappedApiVersionRule();
        String only = HEADER + ".detectSupportedVersions(false).addSupportedVersions(\"v2\", \"1.10\");";
        assertThat(scan(rule, only, "1.2")).hasSize(1);
        assertThat(scan(rule, only, "1.2+")).isEmpty();
        assertThat(scan(rule, only, "2.0")).isEmpty();
        assertThat(scan(rule, only, "3+")).hasSize(1);
        assertThat(scan(rule, only.replace("false", "true"), "1")).isEmpty();
        assertThat(scan(rule, HEADER + ".detectSupportedVersions(false).addSupportedVersions(load());", "1"))
                .isEmpty();
        assertThat(properties(rule, "3", """
                spring.mvc.apiversion.use.query-parameter=version
                spring.mvc.apiversion.detect-supported=false
                spring.mvc.apiversion.supported=1,2
                """)).hasSize(1);
    }
}
