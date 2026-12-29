package ru.akvine.zond.rules;

import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.annotation.JsonProperty;
import com.google.gson.Gson;
import lombok.Data;
import lombok.ToString;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.springframework.mock.env.MockEnvironment;
import ru.akvine.zond.config.RuleSettings;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.security.PersonalDataLoggingRule;
import ru.akvine.zond.rules.security.SecretInToStringRule;
import ru.akvine.zond.rules.security.SensitiveDataLoggingRule;
import tools.jackson.databind.ObjectMapper;

import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.params.provider.Arguments.arguments;

public class RenderedTypesPrecisionTest {
    private static final String SENTINEL = "fictional-test-sentinel";

    public record Session(String status, @JsonIgnore String password) {
    }

    public record Input(String status, @JsonProperty(access = JsonProperty.Access.WRITE_ONLY) String password) {
    }

    public record Overridden(String status, String password) {
        @Override
        public String toString() {
            return status;
        }
    }

    @Data
    public static class LombokExcluded {
        private final String status;
        @ToString.Exclude
        private final String password;
    }

    @Data
    public static class MaskedAccessor {
        private final String status;
        private final String password;

        public String getPassword() {
            return "[hidden]";
        }
    }

    public static class Unmapped {
        public String status = "status";
        private String password = SENTINEL;
    }

    public static Stream<Arguments> types() {
        return Stream.of(
                arguments(new Session("status", SENTINEL),
                        "record Session(String status, @JsonIgnore String password) {}"),
                arguments(new Input("status", SENTINEL),
                        "record Input(String status, @JsonProperty(access=JsonProperty.Access.WRITE_ONLY) String password) {}"),
                arguments(new Overridden("status", SENTINEL),
                        "record Overridden(String status, String password) { public String toString() { return status; } }"),
                arguments(new LombokExcluded("status", SENTINEL),
                        "@Data class LombokExcluded { private final String status; @ToString.Exclude private final String password; }"),
                arguments(new MaskedAccessor("status", SENTINEL),
                        "@Data class MaskedAccessor { private final String status; private final String password;"
                                + " public String getPassword() { return \"[hidden]\"; } }"),
                arguments(new Unmapped(), "class Unmapped { public String status; private String password; }")
        );
    }

    @ParameterizedTest
    @MethodSource("types")
    public void actualOutputOfThreeRenderersDeterminesWhichCallsAreSensitive(Object value, String type) {
        String source = type + "\n" + """
                class Reporter {
                    public void show(%s input, org.slf4j.Logger logger, ObjectMapper jackson, Gson gson) {
                        logger.info("{}", input);
                        logger.info("{}", jackson.writeValueAsString(input));
                        logger.info("{}", gson.toJson(input));
                    }
                }
                """.formatted(value.getClass().getSimpleName());
        List<Integer> lines = RuleTests.lines(new SensitiveDataLoggingRule(), source);
        assertThat(lines.contains(4)).as("toString").isEqualTo(value.toString().contains(SENTINEL));
        assertThat(lines.contains(5)).as("Jackson")
                .isEqualTo(new ObjectMapper().writeValueAsString(value).contains(SENTINEL));
        assertThat(lines.contains(6)).as("Gson").isEqualTo(new Gson().toJson(value).contains(SENTINEL));
    }

    public static Stream<Arguments> projections() {
        return Stream.of(
                arguments("return password;", "return String.valueOf(password.length());"),
                arguments("return String.valueOf(password);", "return String.valueOf(password != null);"),
                arguments("String x = password; return x;", "String x = password; x = \"***\"; return x;"),
                arguments("return passthrough(password);", "return masked(password);"),
                arguments("return raw();", "String x = password; return login;"),
                arguments("return \"%s\".formatted(password);", "return \"ok\".formatted(password);"),
                arguments("return String.format(\"%s\", password, login);",
                        "return String.format(\"%s\", login, password);"),
                arguments("return getPassword();", "return getPassword().isEmpty() ? \"none\" : \"set\";")
        );
    }

    @ParameterizedTest
    @MethodSource("projections")
    public void followsOnlyFieldsInTheReturnedRepresentation(String exposed, String hidden) {
        String source = """
                class Form {
                    private String password;
                    private String login;
                    public String getPassword() { return password; }
                    public String raw() { return password; }
                    public String masked(String x) { return "[masked]"; }
                    public String passthrough(String x) { return x; }
                    public String toString() { %s }
                }
                """;
        assertThat(RuleTests.lines(new SecretInToStringRule(), source.formatted(exposed))).containsExactly(2);
        assertThat(RuleTests.lines(new SecretInToStringRule(), source.formatted(hidden))).isEmpty();
    }

    @Test
    public void recordArraysAndExplicitAccessorHaveDifferentOutput() {
        String source = """
                record Secret(char[] password) {}
                record Printed(char[] password) {
                    public String toString() { return new String(password); }
                }
                record Session(String password) {
                    public String toString() { return String.valueOf(password().length()); }
                }
                record Explicit(String password) {
                    public String toString() { return password(); }
                }
                record Channel(String accessToken, String email) {}
                """;
        assertThat(RuleTests.lines(new SecretInToStringRule(), source)).containsExactly(2, 8, 11);
    }

    @Test
    public void generatedMethodUsesConfiguredGetterPolicy() {
        String source = """
                @Data class Hidden {
                    private String password;
                    public String getPassword() { return "***"; }
                }
                @ToString(doNotUseGetters = true) class Direct {
                    private String password;
                    public String getPassword() { return "***"; }
                }
                @ToString(onlyExplicitlyIncluded = true) class Include {
                    private String password;
                    @ToString.Include private int verificationCode;
                }
                """;
        assertThat(RuleTests.lines(new SecretInToStringRule(), source)).containsExactly(6, 11);
    }

    @Test
    public void nestedDtoUsesItsOwnRenderingAndCyclesTerminate() {
        String source = """
                record Input(String email, String password) {}
                record Wrapper(Input request) {}
                @Data class Cycle { private Cycle next; private String email; }
                @Data class Hidden { @ToString.Exclude private Input request; }
                class LoggerTestCase {
                    public void show(Wrapper wrapper, Hidden hidden, Cycle cycle) {
                        log.info("{}", wrapper);
                        log.info("{}", hidden);
                        log.info("{}", cycle);
                        log.info("{}", java.util.List.of(wrapper));
                        log.info("{}", java.util.Map.of("user", wrapper));
                        log.info("{}", wrapper.request().email());
                    }
                }
                """;
        assertThat(RuleTests.lines(new SensitiveDataLoggingRule(), source)).containsExactly(7, 10, 11);
        assertThat(RuleTests.lines(new PersonalDataLoggingRule(), source)).containsExactly(7, 9, 10, 11, 12);
    }

    @Test
    public void doesNotConfuseAnOtpCounterWithTheCode() {
        String source = """
                @Data class Attempt { private Integer otpNumber; private int otpCountLeft; }
                @Data class Response { private Attempt otp; }
                @Data class Input { private String otp; }
                class Audit {
                    public void show(Response response, Input input) {
                        log.info("{}", response);
                        log.info("{}", input);
                    }
                }
                """;
        assertThat(RuleTests.lines(new SecretInToStringRule(), source)).containsExactly(3);
        assertThat(RuleTests.lines(new SensitiveDataLoggingRule(), source)).containsExactly(7);
    }

    @Test
    public void lombokSuperClassAndJacksonIgnorePropertiesObeyIndependentContracts() {
        String source = """
                @Data class Base { protected String password; }
                @ToString(callSuper = true) @JsonIgnoreProperties("password") class First extends Base {}
                @ToString class Second extends Base {}
                class Audit {
                    public void show(First first, Second second, ObjectMapper mapper) {
                        log.info("{}", first);
                        log.info("{}", second);
                        log.info("{}", mapper.writeValueAsString(first));
                        log.info("{}", mapper.writeValueAsString(second));
                    }
                }
                """;
        assertThat(RuleTests.lines(new SensitiveDataLoggingRule(), source)).containsExactly(6, 9);
    }

    @Test
    public void tracesAnObjectAcrossFilesWithoutCopyingValuesToSteps() {
        Map<String, String> files = Map.of(
                "Name.java", "record Name(String email) {}",
                "Request.java", "record Request(Name contact) {}",
                "Service.java", """
                        class Service {
                            public String describe(Request request) { return String.valueOf(request); }
                            public void show(Request request) {
                                String text = describe(request);
                                log.info(text);
                            }
                        }
                        """);
        PersonalDataLoggingRule rule = new PersonalDataLoggingRule();
        assertThat(RuleTests.checkProject(rule, files)).singleElement().satisfies(item -> assertThat(item.steps()).isEmpty());
        rule.setSettings(new RuleSettings(new MockEnvironment().withProperty("zond.report.explain-paths", "true")));
        Violation report = RuleTests.checkProject(rule, files).getFirst();
        assertThat(report.steps()).extracting(step -> step.file().getFileName() + ":" + step.line())
                .containsExactly("Name.java:1", "Request.java:1", "Service.java:4", "Service.java:4", "Service.java:5");
        assertThat(report.reportMessage()).contains("Name.email", "Request.contact", "describe");
    }
}
