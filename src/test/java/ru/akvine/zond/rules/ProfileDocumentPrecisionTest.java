package ru.akvine.zond.rules;

import org.junit.jupiter.api.Test;
import ru.akvine.zond.enums.TextFileType;
import ru.akvine.zond.models.ConfigFile;
import ru.akvine.zond.models.ConfigProperty;
import ru.akvine.zond.models.ScanContext;
import ru.akvine.zond.models.TextFile;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.performance.MissingLimitsInConfigRule;
import ru.akvine.zond.rules.performance.OpenInViewRule;
import ru.akvine.zond.rules.security.ActuatorExposureRule;
import ru.akvine.zond.rules.security.SecretInConfigRule;
import ru.akvine.zond.rules.security.StacktraceExposureRule;

import java.nio.file.Path;
import java.util.List;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

public class ProfileDocumentPrecisionTest {
    @Test
    public void additionalConfigurationInheritsPackagedJpaSettings() {
        ConfigFile base = new ConfigFile(Path.of("server/src/main/resources/application.properties"),
                List.of(new ConfigProperty("spring.jpa.open-in-view", "false", 1)));
        ConfigFile overlay = new ConfigFile(Path.of("deploy/charts/app/files/application.properties"),
                List.of(new ConfigProperty("spring.jpa.properties.hibernate.format_sql", "true", 1)));
        TextFile additional = new TextFile(Path.of("deploy/charts/app/values.yaml"),
                List.of("spring_config_additional-location: file:///opt/application.properties"), TextFileType.HELM_VALUES);
        OpenInViewRule rule = new OpenInViewRule();
        assertThat(rule.checkContext(context(List.of(base, overlay), additional))).isEmpty();
        assertThat(rule.checkContext(context(List.of(overlay), additional))).hasSize(1);
        TextFile replacement = new TextFile(additional.path(), List.of("SPRING_CONFIG_LOCATION: file:/opt/application.properties"),
                TextFileType.HELM_VALUES);
        assertThat(rule.checkContext(context(List.of(base, overlay), replacement))).hasSize(1);
        ConfigFile enabled = new ConfigFile(overlay.path(), List.of(new ConfigProperty("spring.jpa.open-in-view", "true", 2)));
        assertThat(rule.checkContext(context(List.of(base, enabled), additional)))
                .extracting(Violation::line).containsExactly(2);
    }

    @Test
    public void differentSettingsDescribeDifferentResponseDetails() {
        String key = "server.error.include-message";
        ConfigFile file = new ConfigFile(Path.of("application.yml"),
                List.of(new ConfigProperty("server.error.include-stacktrace", "always", 1),
                        new ConfigProperty(key, "never", 2),
                        new ConfigProperty(key, "always", 6),
                        new ConfigProperty("server.error.include-exception", "true", 7)),
                Set.of(1, 2), List.of(2, 4));
        List<Violation> findings = new StacktraceExposureRule().checkConfig(file);
        assertThat(findings).extracting(Violation::line).containsExactly(6, 7);
        assertThat(findings.getFirst().message()).contains("текст ошибки").doesNotContain("стек");
        assertThat(findings.getLast().message()).contains("тип исключения").doesNotContain("стек");
    }

    @Test
    public void lastValueWinsPerDocumentAndDevelopmentDoesNotMaskProduction() {
        String key = "management.endpoints.web.exposure.include";
        ConfigFile file = new ConfigFile(Path.of("application.yml"), List.of(
                new ConfigProperty(key, "health", 3),
                new ConfigProperty(key, "*", 6),
                new ConfigProperty(key, "*", 10),
                new ConfigProperty(key, "health", 11)), Set.of(3), List.of(1, 2, 4));
        assertThat(new ActuatorExposureRule().checkConfig(file)).extracting(Violation::line).containsExactly(6);
    }

    @Test
    public void sensitiveLiteralDoesNotAppearInTheFinding() {
        ConfigFile file = new ConfigFile(Path.of("application.properties"),
                List.of(new ConfigProperty("db.password", "onlyForUnitTest42", 1)));
        assertThat(new SecretInConfigRule().checkConfig(file)).singleElement().extracting(Violation::message)
                .asString().contains("db.password").doesNotContain("onlyForUnitTest42");
    }

    @Test
    public void onlyAdditionalSettingsInheritThePoolLimit() {
        ConfigFile base = new ConfigFile(Path.of("service/src/main/resources/application.properties"),
                List.of(new ConfigProperty("spring.datasource.hikari.maximumPoolSize", "15", 2)));
        ConfigFile overlay = new ConfigFile(Path.of("deploy/app/files/application.properties"),
                List.of(new ConfigProperty("spring.datasource.url", "${APP_URL}", 6)));
        TextFile additional = new TextFile(Path.of("deploy/app/values.yaml"),
                List.of("SPRING_CONFIG_ADDITIONAL_LOCATION: file:/opt/application.properties"), TextFileType.HELM_VALUES);
        MissingLimitsInConfigRule rule = new MissingLimitsInConfigRule();
        assertThat(rule.checkContext(context(List.of(base, overlay), additional))).isEmpty();
        assertThat(rule.checkContext(context(List.of(overlay), additional))).hasSize(1);
        TextFile replaced = new TextFile(additional.path(),
                List.of("SPRING_CONFIG_LOCATION: file:/opt/application.properties"), TextFileType.HELM_VALUES);
        assertThat(rule.checkContext(context(List.of(base, overlay), replaced)))
                .extracting(Violation::line).containsExactly(6);
    }

    @Test
    public void otherPoolDisabledUploadsAndLimitsAvailableOnlyInDevelopment() {
        ConfigFile file = new ConfigFile(Path.of("application.yml"), List.of(
                new ConfigProperty("spring.datasource.url", "${APP_URL}", 2),
                new ConfigProperty("spring.servlet.multipart.enabled", "true", 3),
                new ConfigProperty("spring.datasource.hikari.maximum-pool-size", "3", 5),
                new ConfigProperty("spring.servlet.multipart.max-file-size", "2MB", 6)), Set.of(5, 6), List.of(2, 4));
        MissingLimitsInConfigRule rule = new MissingLimitsInConfigRule();
        assertThat(rule.checkConfig(file)).extracting(Violation::line).containsExactly(2, 3);
        ConfigFile custom = new ConfigFile(file.path(), List.of(
                new ConfigProperty("spring.datasource.url", "${APP_URL}", 2),
                new ConfigProperty("spring.datasource.type", "org.apache.tomcat.jdbc.pool.DataSource", 3),
                new ConfigProperty("spring.servlet.multipart.enabled", "false", 4)));
        assertThat(rule.checkConfig(custom)).isEmpty();
    }

    private ScanContext context(List<ConfigFile> configs, TextFile values) {
        return new ScanContext(Path.of("."), List.of(), configs, List.of(values));
    }
}
