package ru.akvine.zond.rules;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.springframework.mock.env.MockEnvironment;
import ru.akvine.zond.config.RuleSettings;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.security.PersonalDataLoggingRule;
import ru.akvine.zond.rules.security.SensitiveDataLoggingRule;
import ru.akvine.zond.rules.security.SensitiveExceptionMessageRule;

import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.params.provider.Arguments.arguments;

public class DiagnosticCallersPrecisionTest {
    private static final String LOG = "public void audit(String value) { log.info(\"{}\", value); }";

    public static Stream<Arguments> delegates() {
        return Stream.of(
                arguments(LOG, "audit(status);", "audit(password);"),
                arguments("public void send(String first, String other) { log.info(first); }",
                        "send(status, password);", "send(password, status);"),
                arguments(LOG + " public void send(String v) { audit(v); }",
                        "send(status);", "send(password);"),
                arguments(LOG + " public void send(String v) { String x = \"code=\" + v; audit(x); }",
                        "send(status);", "send(password);"),
                arguments(LOG + " public String hide(String v) { return \"***\"; }",
                        "audit(hide(password));", "audit(password);"),
                arguments("public void emit(boolean print, String text) { if (print) { log.info(text); } }",
                        "emit(false, password);", "emit(true, password);"),
                arguments("public void emit(boolean safe, String text) { if (safe) { return; } log.info(text); }",
                        "emit(true, password);", "emit(false, password);"),
                arguments("public void emit(boolean safe, String text) { log.info(safe ? \"***\" : text); }",
                        "emit(true, password);", "emit(false, password);"),
                arguments("public void emit(boolean flag, String a, String b) { log.info(flag ? a : b); }",
                        "emit(true, status, password);", "emit(false, status, password);"),
                arguments("public void show(String template, String value) { log.info(template, value); }",
                        "show(\"done\", password);", "show(\"{}\", password);"),
                arguments("public void send(Object v) { log.info(\"{}\", v); }"
                                + " public void send(String v) { log.info(\"{}\", v.length()); }",
                        "send(password);", "send((Object) password);"),
                arguments(LOG + " public void audit(String a, String b) { log.info(b); }",
                        "audit(password, status);", "audit(status, password);"),
                arguments("public void show(String v) { org.slf4j.MDC.put(\"trace\", v); }",
                        "show(status);", "show(password);")
        );
    }

    @ParameterizedTest
    @MethodSource("delegates")
    public void keepsBindingsOfDifferentCallSitesSeparate(String helpers, String safe, String unsafe) {
        String source = """
                class Example {
                    private org.slf4j.Logger log;
                    %s
                    public void run(String password, String status) {
                        %s
                        %s
                    }
                }
                """.formatted(helpers, safe, unsafe);
        assertThat(RuleTests.lines(new SensitiveDataLoggingRule(), source)).containsExactly(6);
    }

    @Test
    public void crossFileContactAndExceptionWrappersUseActualInputs() {
        Map<String, String> files = Map.of(
                "Reporter.java", """
                        class Reporter {
                            private org.slf4j.Logger log;
                            public void trace(String value) { log.info(value.trim()); }
                            public void reject(String reason) { throw new IllegalArgumentException(reason); }
                        }
                        """,
                "Actions.java", """
                        class Actions {
                            public void submit(Reporter log, String email, String status, String apiKey) {
                                log.trace(status);
                                log.trace(email);
                                log.reject(status);
                                log.reject(apiKey);
                            }
                        }
                        """);
        PersonalDataLoggingRule rule = new PersonalDataLoggingRule();
        rule.setSettings(new RuleSettings(new MockEnvironment().withProperty("zond.report.explain-paths", "true")));
        List<Violation> findings = RuleTests.checkProject(rule, files);
        assertThat(findings).extracting(Violation::line).containsExactly(4);
        assertThat(findings.getFirst().steps()).extracting(step -> step.file().getFileName().toString())
                .contains("Actions.java", "Reporter.java");
        assertThat(RuleTests.checkProject(new SensitiveExceptionMessageRule(), files))
                .extracting(Violation::line).containsExactly(6);
    }

    @Test
    public void unrelatedTypesAndRecursionCannotInventASensitiveArgument() {
        String source = """
                class Real {
                    public void send(String v) { log.info(v); }
                }
                class Unrelated {
                    public void send(String v) { notify(); }
                }
                class Sample {
                    public void run(Real first, Unrelated second, String password, String status) {
                        first.send(status);
                        second.send(password);
                    }
                    public void cycle(String x) { log.info(x); cycle(x); }
                }
                """;
        assertThat(RuleTests.lines(new SensitiveDataLoggingRule(), source)).isEmpty();
    }

    @Test
    public void recordsBothGroupsWithNoDuplicateAtTheDelegatingSite() {
        String source = """
                class Reporter {
                    private org.slf4j.Logger log;
                    public void emit(String password, Object... parts) {
                        log.info("{} {}", password, parts[0]);
                    }
                    public void relay(String key, Object... args) {
                        emit(key, args);
                    }
                    public void send(String password, String email, String status) {
                        relay(password, status, email);
                        relay(password, email, status);
                        relay(password, status, status);
                    }
                }
                """;
        assertThat(RuleTests.lines(new SensitiveDataLoggingRule(), source)).containsExactly(4);
        assertThat(RuleTests.lines(new PersonalDataLoggingRule(), source)).containsExactly(11);
    }

    @Test
    public void continuesPastAnIntermediatePersonalArgumentAndChecksWhetherThePasswordIsHidden() {
        String source = """
                class Reporter {
                    private org.slf4j.Logger log;
                    public void emit(String label, boolean hidden, Object... parts) {
                        if (hidden) { parts[0] = "***"; }
                        log.info("{} {}", label, parts[0]);
                    }
                    public void relay(String email, boolean redact, Object... args) {
                        emit(email, redact, args);
                    }
                    public void send(String password, String email, String status) {
                        relay(email, true, password);
                        relay(email, false, status, password);
                        relay(email, false, password);
                    }
                }
                """;
        assertThat(RuleTests.lines(new PersonalDataLoggingRule(), source)).containsExactly(8);
        assertThat(RuleTests.lines(new SensitiveDataLoggingRule(), source)).containsExactly(13);
    }
}
