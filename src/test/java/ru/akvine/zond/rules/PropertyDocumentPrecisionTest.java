package ru.akvine.zond.rules;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import ru.akvine.zond.config.RuleSettings;
import ru.akvine.zond.models.ConfigFile;
import ru.akvine.zond.models.ConfigProperty;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.logical.ConflictingConfigValuesRule;
import ru.akvine.zond.rules.logical.DuplicatePropertyKeyRule;
import ru.akvine.zond.rules.logical.ProfilePropertyMissingRule;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

public class PropertyDocumentPrecisionTest {
    @TempDir
    private Path root;

    @Test
    public void aKeyMayRepeatAcrossDocumentsButNotInsideEitherOne() {
        ProjectFixture app = new ProjectFixture(root)
                .write("application.properties", """
                        app.limit=default
                        #---
                        spring.config.activate.on-profile=dev
                        app.limit=dev
                        app.limit=duplicate-dev
                        !---
                        spring.config.activate.on-profile=prod
                        app.limit=prod
                        app.limit=duplicate-prod
                        """);
        assertThat(app.lines(new DuplicatePropertyKeyRule())).containsExactly(
                "application.properties:5", "application.properties:9");
        assertThat(app.check(new DuplicatePropertyKeyRule())).allSatisfy(issue ->
                assertThat(issue.message()).contains("app.limit").doesNotContain("duplicate-dev", "duplicate-prod"));
        assertThat(app.check(new ProfilePropertyMissingRule())).isEmpty();
    }

    @Test
    public void yamlDuplicatesIncludeDottedKeysAndRepeatedMappings() {
        ProjectFixture app = new ProjectFixture(root)
                .write("application.yml", """
                        app:
                          pool:
                            max: 1
                            max: 2
                          workers: 4
                        app.workers: 6
                        other:
                          label: one
                        other:
                          data: two
                        ---
                        spring.config.activate.on-profile: dev
                        app.workers: 8
                        """);
        assertThat(app.check(new DuplicatePropertyKeyRule())).extracting(Violation::line)
                .containsExactlyInAnyOrder(4, 6, 9);
        assertThat(app.check(new DuplicatePropertyKeyRule())).anySatisfy(issue ->
                assertThat(issue.message()).contains("app.pool.max", "3"));
    }

    @Test
    public void yamlMergesRespectExplicitOverridesAndOrderWithoutInventingAKey() {
        ProjectFixture app = new ProjectFixture(root)
                .write("application.yml", """
                        defaults: &base
                          timeout: 1
                          enabled: true
                        second: &other
                          timeout: 9
                          retries: 3
                        request:
                          enabled: false
                          <<: [*base, *other]
                        """)
                .write("application.properties", """
                        defaults.timeout=1
                        defaults.enabled=true
                        second.timeout=9
                        second.retries=3
                        request.timeout=1
                        request.retries=3
                        request.enabled=false
                        """);
        assertThat(app.check(new DuplicatePropertyKeyRule())).isEmpty();
        assertThat(app.check(new ConflictingConfigValuesRule())).isEmpty();
        assertThat(app.check(strict())).isEmpty();
        ConfigFile yaml = app.context().configFiles().stream()
                .filter(file -> file.path().endsWith("application.yml")).findFirst().orElseThrow();
        assertThat(yaml.find("request.timeout")).map(ConfigProperty::value).contains("1");
        assertThat(yaml.properties()).noneMatch(property -> property.key().contains("<<"));
    }

    @Test
    public void recursiveAnchorsCannotExpandIntoPhantomSettings() {
        ProjectFixture app = new ProjectFixture(root).write("application.yml", """
                app: &base
                  self: *base
                  port: 8080
                """);
        ConfigFile yaml = app.context().configFiles().getFirst();
        assertThat(yaml.properties()).extracting(ConfigProperty::key).containsExactly("app.port");
    }

    @Test
    public void javaPropertyEscapesHaveTheSameMeaningForMessagesAndConfiguration() {
        ProjectFixture app = new ProjectFixture(root)
                .write("application.properties", "service.la\\u0062el=one\nservice.label=two\n"
                        + "app.quoted\\:key=value\napp.key\\ with\\ space=demo\n")
                .write("application.yaml", "service.label: two\n'app.quoted:key': value\n'app.key with space': demo\n")
                .write("messages.properties", "button.\\u006fk=One\nbutton.ok=Two\n");
        assertThat(app.lines(new DuplicatePropertyKeyRule())).containsExactly("application.properties:2", "messages.properties:2");
        assertThat(app.check(new ConflictingConfigValuesRule())).isEmpty();
        assertThat(app.check(strict())).isEmpty();
    }

    @Test
    public void continuationsEscapedDelimitersAndMalformedUnicodeDoNotDropTheFollowingKey() {
        ProjectFixture app = new ProjectFixture(root)
                .write("application.properties", "one=value\\\n  #---\n"
                        + "broken=\\uXXZZ\nliteral\\=key=1\nliteral\\=key=2\none=actual\n");
        ConfigFile settings = app.context().configFiles().getFirst();
        assertThat(settings.documents()).hasSize(1);
        assertThat(settings.properties()).extracting(ConfigProperty::key)
                .containsExactly("one", "broken", "literal=key", "literal=key", "one");
        assertThat(app.lines(new DuplicatePropertyKeyRule())).containsExactly("application.properties:5", "application.properties:6");
    }

    @Test
    public void longListsCanBeShownInFullAndComparisonIsSymmetric() {
        ProjectFixture app = new ProjectFixture(root)
                .write("application.properties", "x1=ok\nx2=ok\nx3=ok\nx4=ok\nx5=ok\nx6=ok\n")
                .write("application.yml", "x7: ok\n")
                .write("application.yaml", "x7: ok\n");
        List<Violation> findings = app.check(strict());
        assertThat(findings).hasSize(3).filteredOn(issue -> !issue.file().endsWith("application.properties"))
                .allSatisfy(issue -> assertThat(issue.message()).contains("x1", "x5", "x6").doesNotContain("и другие"));
    }

    private ProfilePropertyMissingRule strict() {
        ProfilePropertyMissingRule rule = new ProfilePropertyMissingRule();
        rule.setSettings(RuleSettings.of(Map.of("jr-305.compare-files", "1", "jr-305.max-shown-keys", "0")));
        return rule;
    }
}
