package ru.akvine.zond.rules;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.springframework.mock.env.MockEnvironment;
import ru.akvine.zond.config.RuleSettings;
import ru.akvine.zond.enums.Confidence;
import ru.akvine.zond.models.ScanContext;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.security.PersonalDataLoggingRule;
import ru.akvine.zond.rules.security.SensitiveDataLoggingRule;
import ru.akvine.zond.rules.security.SensitiveExceptionMessageRule;

import java.nio.file.Path;
import java.util.List;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.params.provider.Arguments.arguments;

public class DiagnosticBindingsPrecisionTest {
    private static final String SETTINGS = """
            relay.value=${DB_PASSWORD}
            relay.hidden=${relay.value}
            relay.mix=${APP_USER}:${relay.hidden}
            relay.alt=${APP_NAME:${CLIENT_SECRET}}
            relay.contact=${CLIENT_EMAIL}
            relay.info=${USER_PHONE}
            relay.label=${APP_NAME}
            relay.api-text=${ACCESS_TOKEN}
            relay.cycle=${relay.next}
            relay.next=${relay.cycle}
            relay.deep.current=${relay.value}
            relay.known=safe
            """;
    private static final String PROGRAM = """
            import org.springframework.beans.factory.annotation.Value;
            class App {
                org.slf4j.Logger log;
                @Value("%s") private String info;
                public void run() { log.info(info); }
            }
            """;

    @TempDir
    public Path folder;

    public static Stream<Arguments> placeholders() {
        return Stream.of(
                arguments("${relay.value}", "${relay.label}"),
                arguments("${relay.hidden}", "${relay.cycle}"),
                arguments("${relay.mix}", "${relay.known:${relay.value}}"),
                arguments("${relay.alt}", "${missing:${relay.label}}"),
                arguments("prefix:${relay.hidden}!", "${relay.other:}"),
                arguments("${missing:${relay.value}}", "${relay.label:${relay.value}}"),
                arguments("${relay.value:}", "${relay.cycle:}"));
    }

    @ParameterizedTest
    @MethodSource("placeholders")
    public void followsAliasesAndOnlyUsefulFallbacks(String bad, String good) {
        SensitiveDataLoggingRule rule = new SensitiveDataLoggingRule();
        assertThat(rule.checkContext(injection(bad))).as(bad).hasSize(1);
        assertThat(rule.checkContext(injection(good))).as(good).isEmpty();
    }

    public ScanContext injection(String value) {
        return new ProjectFixture(folder).write("application.properties", SETTINGS)
                .source("App.java", PROGRAM.formatted(value)).context();
    }

    @Test
    public void usesTheSameFallbackAsSpringWhenTheFirstSettingExists() {
        MockEnvironment env = new MockEnvironment().withProperty("relay.value", "${DB_PASSWORD}")
                .withProperty("relay.known", "safe").withProperty("DB_PASSWORD", "sample-only");
        String fallback = "${unknown:${relay.value}}";
        String chosen = "${relay.known:${relay.value}}";
        assertThat(env.resolveRequiredPlaceholders(fallback)).isEqualTo("sample-only");
        assertThat(env.resolveRequiredPlaceholders(chosen)).isEqualTo("safe");
        SensitiveDataLoggingRule rule = new SensitiveDataLoggingRule();
        assertThat(rule.checkContext(injection(fallback))).hasSize(1);
        assertThat(rule.checkContext(injection(chosen))).isEmpty();
    }

    @Test
    public void retainsOriginsAcrossFilesAndNeverSerializesTheirValues() {
        ScanContext context = injection("${relay.hidden}");
        SensitiveDataLoggingRule rule = new SensitiveDataLoggingRule();
        assertThat(rule.checkContext(context).getFirst().steps()).isEmpty();
        rule.setSettings(new RuleSettings(new MockEnvironment().withProperty("zond.report.explain-paths", "true")));
        Violation report = rule.checkContext(context).getFirst();
        assertThat(report.steps()).extracting(step -> step.file().getFileName() + ":" + step.line())
                .containsSubsequence("application.properties:1", "application.properties:2", "App.java:4", "App.java:5");
        assertThat(report.toString()).doesNotContain("DB_PASSWORD", "relay.hidden");
    }

    @Test
    public void readsBothYamlAndEnvironmentWithoutTreatingEveryMapAsSpring() {
        ScanContext app = new ProjectFixture(folder)
                .write("application.yml", """
                        remote:
                          data: ${CLIENT_SECRET}
                          ref: ${remote.data}
                          label: ${USER_PHONE}
                        """)
                .source("App.java", """
                        class App {
                            @ConfigProperty(name="remote.ref") String value;
                            public void show(org.slf4j.Logger log, Environment env, CustomProperties local) {
                                log.info(env.getProperty("remote.ref"));
                                log.info(env.getProperty("remote.label"));
                                log.info(local.getProperty("remote.ref"));
                                log.info(value);
                                log.info("{}", env.getProperty("remote.ref").length());
                                throw new IllegalStateException(env.getRequiredProperty("remote.data"));
                            }
                        }
                        """).context();
        assertThat(new SensitiveDataLoggingRule().checkContext(app)).extracting(Violation::line).containsExactly(4, 7);
        assertThat(new PersonalDataLoggingRule().checkContext(app)).extracting(Violation::line).containsExactly(5);
        assertThat(new SensitiveExceptionMessageRule().checkContext(app)).extracting(Violation::line).containsExactly(9);
    }

    @Test
    public void honorsConfigurationPrefixesRecordComponentsAndRelaxedFieldNames() {
        ScanContext app = new ProjectFixture(folder).write("application.properties", SETTINGS)
                .source("App.java", """
                        @ConfigurationProperties(prefix="relay") record Params(String value, String contact, Nested deep) {}
                        @ConfigurationProperties("labels") record Labels(String value) {}
                        @ConfigurationProperties("relay") @Data class Props { private String apiText; }
                        record Nested(String current) {}
                        class App {
                            public void run(org.slf4j.Logger log, Params params, Props props, Labels labels) {
                                log.info(params.value());
                                log.info(params.contact());
                                log.info(params.deep().current());
                                log.info(props.getApiText());
                                log.info("{}",props);
                                log.info("{}",labels);
                                log.info(labels.value());
                            }
                        }
                        """).context();
        assertThat(new SensitiveDataLoggingRule().checkContext(app)).extracting(Violation::line).containsExactly(7, 9, 10, 11);
        assertThat(new PersonalDataLoggingRule().checkContext(app)).extracting(Violation::line).containsExactly(8);
    }

    @Test
    public void configIsolationUsesModuleAndProfileInsteadOfStaticCache() {
        ScanContext local = new ProjectFixture(folder)
                .source("App.java", PROGRAM.formatted("${relay.hidden}"))
                .write("application-test.properties", "relay.hidden=${DB_PASSWORD}").context();
        ScanContext other = local.forModule(local.sources(), List.of(), List.of());
        SensitiveDataLoggingRule rule = new SensitiveDataLoggingRule();
        assertThat(rule.checkContext(other)).isEmpty();
        assertThat(rule.checkContext(local)).extracting(Violation::confidence).containsExactly(Confidence.SUSPICION);
        assertThat(rule.checkContext(other)).isEmpty();
    }

    @Test
    public void metadataIsAttachedToItsOwnProperty() {
        String source = """
                @Data class Message {
                    @JsonProperty("access_token") private String text;
                    @Email private String value;
                    private String state;
                }
                class App {
                    public void run(org.slf4j.Logger log, Message message) {
                        log.info(message.getText());
                        log.info(message.getValue());
                        log.info(message.getState());
                    }
                }
                """;
        assertThat(RuleTests.lines(new SensitiveDataLoggingRule(), source)).containsExactly(8);
        assertThat(RuleTests.lines(new PersonalDataLoggingRule(), source)).containsExactly(9);
    }
}
