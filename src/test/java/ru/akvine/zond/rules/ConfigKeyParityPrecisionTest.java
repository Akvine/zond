package ru.akvine.zond.rules;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import ru.akvine.zond.config.RuleSettings;
import ru.akvine.zond.enums.Confidence;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.logical.ConflictingConfigValuesRule;
import ru.akvine.zond.rules.logical.ProfilePropertyMissingRule;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

public class ConfigKeyParityPrecisionTest {
    @TempDir
    private Path root;

    @Test
    public void equalCountsCanHideTwoDifferentMissingKeysAndNoValueGoesToTheReport() {
        ProjectFixture app = new ProjectFixture(root)
                .write("application.properties", "service.url=private-value\nservice.retry-count=2\n")
                .write("application.yml", """
                        service:
                          retryCount: 2
                          timeout: another-private-value
                        """);
        assertThat(app.check(new ProfilePropertyMissingRule())).isEmpty();
        assertThat(app.check(new ConflictingConfigValuesRule())).isEmpty();
        List<Violation> findings = app.check(strict());
        assertThat(findings).hasSize(2).allSatisfy(issue -> {
            assertThat(issue.message()).contains("application.properties", "application.yml", "2")
                    .doesNotContain("private-value", "retry", "another-private-value");
            assertThat(issue.confidenceOrDefault()).isEqualTo(Confidence.SUSPICION);
        });
        assertThat(findings).anySatisfy(issue -> {
            assertThat(issue.file().getFileName().toString()).isEqualTo("application.properties");
            assertThat(issue.message()).contains("service.timeout").doesNotContain("service.url");
        }).anySatisfy(issue -> {
            assertThat(issue.file().getFileName().toString()).isEqualTo("application.yml");
            assertThat(issue.message()).contains("service.url").doesNotContain("service.timeout");
        });
    }

    @Test
    public void countsUniqueKeysAndTreatsEmptyValuesAsPresentEvenInYaml() {
        ProjectFixture app = new ProjectFixture(root)
                .write("application-prod.properties", """
                        spring.datasource.url=first
                        spring.datasource.url=second
                        gateway.hosts[0].name=demo
                        gateway.optional=
                        gateway.a=1
                        """)
                .write("application-prod.yaml", """
                        gateway:
                          hosts:
                            - name: demo
                          optional: ""
                          a: 1
                        """);
        assertThat(app.check(strict())).singleElement().satisfies(issue -> {
            assertThat(issue.file().getFileName().toString()).isEqualTo("application-prod.yaml");
            assertThat(issue.message()).contains("spring.datasource.url", "3", "4")
                    .doesNotContain("gateway", "first", "second");
        });
        assertThat(app.check(new ConflictingConfigValuesRule())).isEmpty();
    }

    @Test
    public void sameProfileFilesThatIntentionallySplitSettingsAreOptIn() {
        ProjectFixture app = new ProjectFixture(root)
                .write("src/main/resources/application.yml", "server:\n  port: 8080\n")
                .write("src/main/resources/application.properties", "# empty\n")
                .write("src/main/resources/bootstrap.properties", "different=1\n")
                .write("another/src/main/resources/application.properties", "not.related=1\n");
        assertThat(app.check(new ProfilePropertyMissingRule())).isEmpty();
        assertThat(app.check(strict())).singleElement().satisfies(issue -> {
            assertThat(issue.file().endsWith("src/main/resources/application.properties")).isTrue();
            assertThat(issue.message()).contains("server.port").doesNotContain("different", "not.related");
        });
    }

    @Test
    public void profilesInsideOneYamlAreDistinctAndInheritCommonKeys() {
        ProjectFixture app = new ProjectFixture(root)
                .write("application.yml", """
                        service.endpoint: common
                        ---
                        spring.config.activate.on-profile: dev
                        service:
                          timeout-ms: 500
                          endpoint: dev
                          local-only: sample
                        ---
                        spring.config.activate.on-profile: prod
                        service:
                          timeoutMs: 200
                        """);
        assertThat(app.check(new ProfilePropertyMissingRule())).singleElement().satisfies(issue -> {
            assertThat(issue.line()).isEqualTo(9);
            assertThat(issue.message()).contains("'prod'", "service.local-only")
                    .doesNotContain("endpoint", "timeout", "activate", "sample");
        });
    }

    @Test
    public void profilesInPropertiesAndYamlAreComparedInTheRightDocument() {
        ProjectFixture app = new ProjectFixture(root)
                .write("application.properties", """
                        #---
                        spring.config.activate.on-profile=dev
                        app.retries=2
                        #---
                        spring.config.activate.on-profile=prod
                        app.retries=5
                        """)
                .write("application.yaml", """
                        spring.config.activate.on-profile: prod
                        app.retries: 5
                        ---
                        spring.config.activate.on-profile: dev
                        app.retries: 2
                        """);
        assertThat(app.check(strict())).isEmpty();
        assertThat(app.check(new ConflictingConfigValuesRule())).isEmpty();
        app.write("application.yaml", """
                spring.config.activate.on-profile: prod
                app.retries: 4
                ---
                spring.config.activate.on-profile: dev
                app.retries: 2
                """);
        assertThat(app.lines(new ConflictingConfigValuesRule())).containsExactly("application.yaml:2");
    }

    @Test
    public void standardSettingsAcrossProfilesCanBeIncludedExplicitly() {
        ProjectFixture app = new ProjectFixture(root)
                .write("application-dev.properties", "server.port=9090\napp.id=test\n")
                .write("application-prod.yaml", "app.id: production\n");
        assertThat(app.check(new ProfilePropertyMissingRule())).isEmpty();
        ProfilePropertyMissingRule rule = new ProfilePropertyMissingRule();
        rule.setSettings(RuleSettings.of(Map.of("jr-305.include-framework", "1")));
        assertThat(app.check(rule)).singleElement().satisfies(issue ->
                assertThat(issue.message()).contains("server.port", "prod").doesNotContain("9090"));
    }

    @Test
    public void aSharedProfileAndMultipleSpellingsOfOneKeyDoNotInflateTheCount() {
        ProjectFixture app = new ProjectFixture(root)
                .write("application.properties", "spring.profiles.include=common\n")
                .write("application-common.properties", "app.base-url=known\n")
                .write("application-dev.properties", "app.retry-count=2\n")
                .write("application-qa.yml", "app.retryCount: 3\n")
                .write("application-prod.properties", "# intentionally empty\n");
        assertThat(app.check(new ProfilePropertyMissingRule())).singleElement().satisfies(issue ->
                assertThat(issue.message()).contains("'prod'", "(1)").doesNotContain("base-url", "'common'"));
    }

    @Test
    public void doNotCompareMutuallyExclusiveOrUnknownActivationExpressionsAsCommonSettings() {
        ProjectFixture app = new ProjectFixture(root)
                .write("application.properties", "spring.config.activate.on-profile=dev\nservice.host=private\n")
                .write("application.yaml", "spring.config.activate.on-profile: prod & cloud\nservice.host: local\n");
        assertThat(app.check(new ConflictingConfigValuesRule())).isEmpty();
        assertThat(app.check(strict())).isEmpty();
    }

    private ProfilePropertyMissingRule strict() {
        ProfilePropertyMissingRule rule = new ProfilePropertyMissingRule();
        rule.setSettings(RuleSettings.of(Map.of("jr-305.compare-files", "1")));
        return rule;
    }
}
