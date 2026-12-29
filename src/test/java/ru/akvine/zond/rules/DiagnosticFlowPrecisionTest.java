package ru.akvine.zond.rules;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import ru.akvine.zond.enums.Confidence;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.security.PersonalDataLoggingRule;
import ru.akvine.zond.rules.security.SensitiveDataLoggingRule;
import ru.akvine.zond.rules.security.SensitiveExceptionMessageRule;

import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.params.provider.Arguments.arguments;

public class DiagnosticFlowPrecisionTest {
    private static final String EXAMPLE = """
            class Work {
                public record Profile(String password, String email, String maskedPhone) {}
                public static final String PATTERN = "status {}";
                public String mask(String source) { return "[hidden]"; }
                public String fakeMask(String source) { return source; }
                public String select(String first, String second) { return first; }
                public String prefix(String input) { return "id=" + input; }
                public String delegate(String input) { return prefix(input); }

                public void write(org.slf4j.Logger log, org.slf4j.Marker marker, String value, String password,
                                  String email, boolean flag, String apiKey, User user, Profile profile,
                                  java.util.Map<String, String> params, jakarta.servlet.http.HttpServletRequest request) {
                    %s
                }
            }
            """;

    public static Stream<Arguments> credentials() {
        return Stream.of(
                arguments("log.info(marker, PATTERN, password);", "log.info(marker, PATTERN, value, password);"),
                arguments("log.info(\"{}\", new Object[]{password, value});",
                        "log.info(\"{}\", new Object[]{value, password});"),
                arguments("log.atInfo().addArgument(password).log(\"{}\");",
                        "log.atInfo().addArgument(password).log(\"ready\");"),
                arguments("log.atInfo().addKeyValue(\"id\", password).log(\"done\");",
                        "log.atInfo().addKeyValue(\"id\", mask(password)).log(\"done\");"),
                arguments("log.atInfo().setMessage(password).log();", "log.atInfo().setMessage(password).log(value);"),
                arguments("log.atTrace().addArgument(() -> password).log(\"{}\");",
                        "log.atTrace().addArgument(() -> password.isBlank()).log(\"{}\");"),
                arguments("String x = password; log.info(x);", "String x = password; x = value; log.info(x);"),
                arguments("String x = value; if (flag) { x = password; } log.info(x);",
                        "String x = value; if (flag) { x = password; return; } log.info(x);"),
                arguments("String x = password; if (flag) { x = mask(x); } log.info(x);",
                        "String x = password; if (flag) { x = mask(x); } else { x = value; } log.info(x);"),
                arguments("String token = mask(value); token = apiKey; log.info(token);",
                        "String token = apiKey; token = mask(token); log.info(token);"),
                arguments("log.info(password);", "password = \"***\"; log.info(password);"),
                arguments("log.info(flag ? password : value);", "log.info(false ? password : value);"),
                arguments("log.info(System.getenv(\"DB_PASSWORD\"));", "log.info(System.getenv(\"PASSWORD_LENGTH\"));"),
                arguments("log.info(request.getHeader(\"Authorization\"));",
                        "log.info(request.getHeader(\"User-Agent\"));"),
                arguments("log.info(request.getParameter(\"pwd\"));", "log.info(request.getParameter(\"login\"));"),
                arguments("log.info(params.get(\"client_secret\"));", "log.info(params.get(\"password.expired\"));"),
                arguments("log.info(profile.password());", "log.info(\"{}\", profile.password().length());"),
                arguments("log.info(String.format(\"%s\", password, value));",
                        "log.info(String.format(\"%s\", value, password));"),
                arguments("log.info(\"%1$s\".formatted(password, value));",
                        "log.info(\"%2$s\".formatted(password, value));"),
                arguments("log.info(select(password, value));", "log.info(select(value, password));"),
                arguments("log.info(fakeMask(password));", "log.info(mask(password));"),
                arguments("log.info(delegate(password));", "log.info(delegate(value));"),
                arguments("log.info(java.util.Base64.getEncoder().encodeToString(password.getBytes()));",
                        "log.info(passwordEncoder.encode(password));"),
                arguments("log.info(\"{}\", java.util.Map.of(\"id\", password));",
                        "log.info(\"{}\", java.util.Map.of(\"set\", password != null));"),
                arguments("log.info(new StringBuilder().append(password).toString());",
                        "log.info(new StringBuilder().append(password.length()).toString());"),
                arguments("System.out.println(password);", "System.out.println(password.isEmpty());"),
                arguments("System.err.printf(\"%s\", password, value);", "System.err.printf(\"%s\", value, password);"),
                arguments("org.slf4j.MDC.put(\"id\", password);", "org.slf4j.MDC.put(\"id\", value);")
        );
    }

    @ParameterizedTest
    @MethodSource("credentials")
    public void followsOnlyDisplayedValues(String unsafe, String safe) {
        assertPair(new SensitiveDataLoggingRule(), unsafe, safe);
    }

    public static Stream<Arguments> personal() {
        return Stream.of(
                arguments("log.info(email);", "log.info(\"{}\", email.isBlank());"),
                arguments("log.info(user.getMobilePhone());", "log.info(\"{}\", user.getPhone().length());"),
                arguments("log.info(email.trim().toLowerCase());", "log.info(mask(email));"),
                arguments("log.info(profile.email());", "log.info(profile.maskedPhone());"),
                arguments("log.info(user.getIban());", "log.info(user.getMaskedIban());"),
                arguments("log.info(request.getParameter(\"email\"));", "log.info(request.getParameter(\"emailVerified\"));"),
                arguments("String x = email; log.info(x);", "String x = email; x = \"***\"; log.info(x);"),
                arguments("log.atInfo().addKeyValue(\"email\", value).log(\"event\");",
                        "log.atInfo().addKeyValue(\"emailVerified\", flag).log(\"event\");"),
                arguments("log.info(\"email={}\", value);", "log.info(\"email verified={}\", flag);"),
                arguments("org.slf4j.MDC.put(\"email\", value);", "org.slf4j.MDC.put(\"id\", value);")
        );
    }

    @ParameterizedTest
    @MethodSource("personal")
    public void recognizesContactAndIdFields(String unsafe, String safe) {
        assertPair(new PersonalDataLoggingRule(), unsafe, safe);
    }

    public static void assertPair(ProjectRule rule, String unsafe, String safe) {
        assertThat(RuleTests.check(rule, EXAMPLE.formatted(unsafe))).as(unsafe).hasSize(1);
        assertThat(RuleTests.check(rule, EXAMPLE.formatted(safe))).as(safe).isEmpty();
    }

    @Test
    public void exceptionMessageDependsOnTheSelectedParameter() {
        String source = """
                class Rejection extends RuntimeException {
                    public Rejection(String reason, String operation) { super("Failed " + reason); }
                }
                class Work {
                    public void reject(String email, String password, String status, boolean flag, Throwable error) {
                        java.util.Objects.requireNonNull(status, () -> "User " + email);
                        java.util.Objects.requireNonNull(status, "No password");
                        if (flag) { throw new Rejection(status, password); }
                        if (password == null) { throw new Rejection(email, status); }
                        if (status.isEmpty()) { throw new IllegalStateException("Status", error); }
                        if (status.isBlank()) { throw new IllegalStateException(email, error); }
                        throw new IllegalArgumentException("Invalid password " + password);
                    }
                }
                """;
        assertThat(RuleTests.lines(new SensitiveExceptionMessageRule(), source)).containsExactly(6, 9, 11, 12);
    }

    @Test
    public void bindsSpringKeysAndValidationAnnotationsToGenericNames() {
        String source = """
                class Request {
                    @Value("${db.password:}") String connection;
                    @Value("${db.password.expired:false}") String flag;
                    public void run(@RequestHeader("Authorization") String header,
                                    @CookieValue(name = "sessionId") String cookie, @Email String recipient) {
                        log.info(connection);
                        log.info(flag);
                        log.info(header);
                        log.info(cookie);
                        log.info(recipient);
                    }
                }
                """;
        assertThat(RuleTests.lines(new SensitiveDataLoggingRule(), source)).containsExactly(6, 8, 9);
        assertThat(RuleTests.lines(new PersonalDataLoggingRule(), source)).containsExactly(10);
    }

    @Test
    public void uniqueExternalMethodAndIndependentBindings() {
        Map<String, String> files = Map.of(
                "Format.java", """
                        class Format {
                            public static String first(String left, String right) { return left; }
                            public static String first(int a, int b) { return String.valueOf(b); }
                        }
                        """,
                "Caller.java", """
                        class Caller {
                            public void show(String email, String status, boolean allowed) {
                                log.info(Format.first(status, email));
                                log.info(Format.first(email, status));
                                if (false) { log.info(email); }
                                String selected = allowed ? email : status;
                                log.info(selected);
                            }
                        }
                        """);
        List<Violation> findings = RuleTests.checkProject(new PersonalDataLoggingRule(), files);
        assertThat(findings).extracting(Violation::line).containsExactly(4, 7);
        assertThat(findings.getLast().message()).contains("возможных путей");
        assertThat(findings.getLast().confidenceOrDefault()).isNotEqualTo(Confidence.CONFIRMED);
    }

    @Test
    public void rawCallArgumentsNeverBecomeFindingText() {
        String source = """
                class User {
                    public void show(User user) {
                        log.info("{}", lookup("fictional-test-sentinel").getPassword());
                        log.atInfo().addKeyValue("email", user.getEmail()).log("fictional-test-sentinel");
                    }
                }
                """;
        for (ProjectRule rule : List.of(new SensitiveDataLoggingRule(), new PersonalDataLoggingRule())) {
            assertThat(RuleTests.check(rule, source)).singleElement().satisfies(finding ->
                    assertThat(finding.message()).doesNotContain("fictional-test-sentinel", "lookup("));
        }
    }
}
