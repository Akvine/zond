package ru.akvine.zond.rules;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import ru.akvine.zond.config.RuleSettings;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.models.ScanContext;
import ru.akvine.zond.models.ScanOptions;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.files.SpringVersions;
import ru.akvine.zond.rules.logical.IneffectiveTomcatLimitRule;
import ru.akvine.zond.rules.logical.TomcatPropertyBindingRule;
import ru.akvine.zond.rules.logical.TomcatSizeOverflowRule;
import ru.akvine.zond.rules.logical.TomcatSpareThreadLimitRule;
import ru.akvine.zond.rules.logical.TomcatSubmillisecondTimeoutRule;
import ru.akvine.zond.rules.logical.TomcatTimeoutOverflowRule;
import ru.akvine.zond.rules.logical.TomcatVirtualThreadSettingsRule;
import ru.akvine.zond.rules.logical.UnsupportedTomcatPropertyRule;
import ru.akvine.zond.services.RuleCatalog;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static ru.akvine.zond.rules.EnterpriseSamples.sample;

public class TomcatSettingsPrecisionTest {
    private static final String APP = "@@src/main/resources/application.properties\n";
    private static final String BOOT = """
            @@build.gradle
            plugins { id 'org.springframework.boot' version '3.4.4' }
            """;

    @Test
    public void resolvesClosestBuildAndKeepsDeclarationsWithinTheirModule() {
        String project = """
                @@build.gradle
                plugins { id 'org.springframework.boot' version '2.7.0' }
                @@cart/build.gradle.kts
                // id("org.springframework.boot") version "3.2.1"
                plugins { id("org.springframework.boot") version "2.4.5" }
                @@cart/src/main/resources/application.properties
                server.tomcat.max-threads=24
                @@billing/pom.xml
                <project>
                  <version>1.0</version><dependencyManagement><dependencies>
                    <dependency><groupId>org.springframework.boot</groupId>
                      <artifactId>spring-boot-dependencies</artifactId>
                      <version>${platform}</version>
                    </dependency>
                  </dependencies></dependencyManagement>
                  <properties><platform>3.4.4</platform></properties>
                </project>
                @@billing/src/main/resources/application.properties
                server.tomcat.max-threads=24
                """;
        ScanContext context = sample(project);
        assertThat(new UnsupportedTomcatPropertyRule().checkContext(context)).extracting(Violation::file)
                .containsExactly(Path.of("billing/src/main/resources/application.properties"));
        ScanContext child = context.forModule(List.of(), List.of(), List.of(context.textFiles().getLast()));
        assertThat(SpringVersions.module(child)).singleElement().satisfies(item ->
                assertThat(item.version()).isEqualTo(new SpringVersions.Version(3, 4, 4)));
        assertThat(SpringVersions.folder(child)).isSameAs(SpringVersions.folder(context)).hasSize(3);
    }

    @Test
    public void distinguishesBothGenerationsOfHeaderProperties() {
        String config = BOOT + APP + "server.max-http-header-size=16KB\nserver.max-http-request-header-size=16KB";
        UnsupportedTomcatPropertyRule rule = new UnsupportedTomcatPropertyRule();
        assertThat(rule.checkContext(sample(config))).extracting(Violation::line).containsExactly(1);
        assertThat(rule.checkContext(sample(config.replace("3.4.4", "2.7.0")))).extracting(Violation::line).containsExactly(2);
        assertThat(rule.checkContext(sample(config.replace("3.4.4", "3.1.6")))).isEmpty();
        assertThat(rule.checkContext(sample(config.replace(BOOT, "")))).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(strings = {"threads.max", "threads.min-spare", "threads.max-queue-capacity", "max-connections", "accept-count"})
    public void distinguishesUnboundIntegersFromIgnoredNonPositiveValues(String key) {
        String prefix = BOOT + APP + "server.tomcat." + key + "=";
        TomcatPropertyBindingRule binding = new TomcatPropertyBindingRule();
        IneffectiveTomcatLimitRule ignored = new IneffectiveTomcatLimitRule();
        assertThat(binding.checkContext(sample(prefix + "2147483648"))).hasSize(1);
        assertThat(binding.checkContext(sample(prefix + "${WORKERS}"))).isEmpty();
        assertThat(ignored.checkContext(sample(prefix + "-1"))).hasSize(1);
        assertThat(ignored.checkContext(sample(prefix + "0"))).hasSize(1);
        assertThat(ignored.checkContext(sample(prefix + "1"))).isEmpty();
    }

    @Test
    public void respectsCurrentProfileLocalSubstitutionsAndCycles() {
        String project = BOOT + APP + """
                pool.min=10
                server.tomcat.threads.min-spare=${pool.min}
                server.tomcat.threads.max=20
                @@src/main/resources/application-small.properties
                server.tomcat.threads.max=5
                @@src/main/resources/application-large.properties
                server.tomcat.threads.max=30
                """;
        TomcatSpareThreadLimitRule rule = new TomcatSpareThreadLimitRule();
        assertThat(rule.checkContext(sample(project))).singleElement().satisfies(issue -> {
            assertThat(issue.message()).contains("5");
            assertThat(issue.file().getFileName().toString()).isEqualTo("application-small.properties");
        });
        String recursive = project.replace("pool.min=10", "pool.min=${pool.min}");
        assertThat(rule.checkContext(sample(recursive))).isEmpty();
        assertThat(new TomcatPropertyBindingRule().checkContext(sample(recursive))).isEmpty();
    }

    @Test
    public void virtualThreadsDisablePoolTuningButKeepConnectorLimit() {
        String config = BOOT + APP + """
                server.tomcat.threads.max=21
                server.tomcat.max-connections=80
                @@src/main/resources/application-green.properties
                spring.threads.virtual.enabled=true
                """;
        TomcatVirtualThreadSettingsRule rule = new TomcatVirtualThreadSettingsRule();
        assertThat(rule.checkContext(sample(config))).singleElement()
                .satisfies(issue -> assertThat(issue.message()).contains("threads.max"));
        assertThat(rule.checkContext(sample(config.replace("true", "false")))).isEmpty();
        assertThat(rule.checkContext(sample(config.replace("3.4.4", "2.7.0")))).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(strings = {"max-swallow-size", "max-http-form-post-size", "max-http-response-header-size"})
    public void comparesBytesAfterConversion(String key) {
        String prefix = BOOT + APP + "server.tomcat." + key + "=";
        TomcatSizeOverflowRule rule = new TomcatSizeOverflowRule();
        assertThat(rule.checkContext(sample(prefix + "2147483647B"))).isEmpty();
        assertThat(rule.checkContext(sample(prefix + "2GB"))).hasSize(1);
        assertThat(rule.checkContext(sample(prefix + "4GB"))).hasSize(1);
        assertThat(rule.checkContext(sample(prefix + "-1"))).isEmpty();
        assertThat(new TomcatPropertyBindingRule().checkContext(sample(prefix + "1.5MB"))).hasSize(1);
    }

    @ParameterizedTest
    @ValueSource(strings = {"connection-timeout", "keep-alive-timeout"})
    public void protectsBothSidesOfSignedMillisAndSubmillisecondTimeouts(String key) {
        String prefix = APP + "server.tomcat." + key + "=";
        TomcatTimeoutOverflowRule rule = new TomcatTimeoutOverflowRule();
        assertThat(rule.checkContext(sample(prefix + "2147483647ms"))).isEmpty();
        assertThat(rule.checkContext(sample(prefix + "2147483648ms"))).hasSize(1);
        assertThat(rule.checkContext(sample(prefix + "-30d"))).hasSize(1);
        assertThat(rule.checkContext(sample(prefix + "P60D"))).hasSize(1);
        assertThat(rule.checkContext(sample(prefix + "PT0.5S"))).isEmpty();
        TomcatSubmillisecondTimeoutRule precision = new TomcatSubmillisecondTimeoutRule();
        assertThat(precision.checkContext(sample(prefix + "0ms"))).isEmpty();
        assertThat(precision.checkContext(sample(prefix + "1ms"))).isEmpty();
        assertThat(precision.checkContext(sample(prefix + "500us"))).hasSize(1);
    }

    @Test
    public void fourDigitRuleCodesWorkInSettings() {
        TomcatTimeoutOverflowRule rule = new TomcatTimeoutOverflowRule();
        RuleSettings settings = RuleSettings.of(Map.of("jr-1000.level", "MINOR"));
        rule.setSettings(settings);
        RuleCatalog catalog = new RuleCatalog(List.of(rule), settings);
        assertThat(catalog.findSettingsProblems()).isEmpty();
        assertThat(catalog.describe(ScanOptions.defaults())).singleElement()
                .satisfies(info -> assertThat(info.level()).isEqualTo(ErrorLevel.MINOR));
    }
}
