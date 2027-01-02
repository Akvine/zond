package ru.akvine.zond.rules;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import ru.akvine.zond.loaders.FileSystemSourceLoader;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import ru.akvine.zond.rules.logical.PossibleNullDereferenceRule;
import ru.akvine.zond.rules.logical.UsuallyCheckedResultIgnoredRule;
import ru.akvine.zond.rules.security.SensitiveDataLoggingRule;
import ru.akvine.zond.rules.security.SensitiveExceptionMessageRule;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.Objects;

import static org.assertj.core.api.Assertions.assertThat;

public class FrameworkCallPrecisionTest {
    private static final String READ = """
            import org.springframework.util.Assert;
            import static org.springframework.test.util.AssertionErrors.assertNotNull;
            import org.assertj.core.api.Assertions;
            public class Access {
                public int read(@Nullable String value) {
                    %s
                    return value.length();
                }
            }
            """;

    @ParameterizedTest
    @ValueSource(strings = {
            "Assert.notNull(value, \"input\");",
            "assertNotNull(\"message\", value);",
            "org.junit.Assert.assertNotNull(\"message\", value);",
            "org.junit.jupiter.api.Assertions.assertNotNull(value, \"message\");",
            "Assertions.assertThat(value).as(\"input\").isNotNull();",
            "Assertions.assertThat(value).isNotNull();",
            "Assertions.assertThat(value).isNotEmpty();"
    })
    public void hardAssertionsProtectTheCorrectArgument(String assertion) {
        PossibleNullDereferenceRule rule = new PossibleNullDereferenceRule();
        assertThat(RuleTests.lines(rule, READ.formatted(assertion))).isEmpty();
        assertThat(RuleTests.lines(rule, READ.formatted(assertion.replace("value", "\"other\"")))).hasSize(1);
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "softly.assertThat(value).isNotNull();",
            "org.springframework.util.StringUtils.hasText(value);",
            "org.springframework.util.StringUtils.hasLength(value);",
            "org.junit.Assert.assertNotNull(value, \"message\");",
            "org.junit.jupiter.api.Assertions.assertNotNull(\"message\", value);",
            "java.util.Objects.requireNonNullElse(value, \"fallback\");",
            "java.util.Objects.requireNonNullElseGet(value, () -> \"fallback\");",
            "Assertions.assertThat(value).as(\"changed\" + (value = load())).isNotNull();"
    })
    public void predicatesFallbacksAndMessagesDoNotRefineArguments(String expression) {
        String source = READ.formatted(expression).replace("public int read", """
                @Nullable public String load() { return lookup(); }
                public int read""");
        assertThat(RuleTests.lines(new PossibleNullDereferenceRule(), source)).hasSize(1);
    }

    @Test
    public void checkingAFallbackDoesNotChangeTheOriginalReference() {
        String supplied = null;
        assertThat(Objects.requireNonNullElse(supplied, "replacement")).isNotNull();
        assertThat(supplied).isNull();
        String code = READ.formatted("").replace("value.length()",
                "java.util.Objects.requireNonNullElseGet(value, () -> \"replacement\").length()");
        assertThat(RuleTests.lines(new PossibleNullDereferenceRule(), code)).isEmpty();
    }

    @Test
    public void locatingTheSpringSourceCannotDisableTheContract() {
        String guard = """
                package org.springframework.util;
                public abstract class Assert {
                    public static void notNull(@Nullable Object object, String message) {
                        if (object == null) { throw new IllegalArgumentException(message); }
                    }
                }
                """;
        String check = READ.formatted("Assert.notNull(value, \"required\");");
        PossibleNullDereferenceRule rule = new PossibleNullDereferenceRule();
        assertThat(RuleTests.checkProject(rule, Map.of("Access.java", check, "Assert.java", guard))).isEmpty();
        String shadow = guard.replace("org.springframework.util", "local")
                .replace("throw new IllegalArgumentException(message);", "return;");
        assertThat(RuleTests.checkProject(rule, Map.of("Access.java", check.replace("org.springframework.util", "local"),
                "Assert.java", shadow))).hasSize(1);
        String framework = """
                package org.springframework.test.util;
                public abstract class AssertionErrors {
                    public static void assertNotNull(String message, Object actual) {
                        if (actual == null) { throw new AssertionError(message); }
                    }
                }
                """;
        String access = READ.formatted("assertNotNull(\"required\", value);");
        assertThat(RuleTests.checkProject(rule, Map.of("Access.java", access, "AssertionErrors.java", framework)))
                .isEmpty();
    }

    @Test
    public void completedVoidPublishersHaveNoPayloadToCheck() {
        String program = """
                import reactor.core.publisher.Mono;
                class Jobs {
                    public void run(Mono<String> messages, Mono<Void> completed) {
                        save(messages.block());
                        save(messages.block());
                        save(messages.block());
                        save(messages.block());
                        save(messages.block());
                        completed.block();
                    }
                }
                """;
        UsuallyCheckedResultIgnoredRule rule = new UsuallyCheckedResultIgnoredRule();
        assertThat(RuleTests.lines(rule, program)).isEmpty();
        assertThat(RuleTests.lines(rule, program.replace("Mono<Void>", "Mono<String>"))).hasSize(1);
        assertThat(RuleTests.lines(rule, program.replace("reactor.core.publisher", "custom")
                .replace("Mono<Void>", "Mono<custom.Void>"))).hasSize(1);
    }

    @ParameterizedTest
    @ValueSource(strings = {"input.split(\",\")", "org.springframework.util.StringUtils.commaDelimitedListToStringArray(input)",
            "java.util.regex.Pattern.compile(\",\").split(input)"})
    public void lexemesAreNotCredentialsButSplittingASecretDoesNotHideIt(String split) {
        String parsing = """
                import org.slf4j.Logger;
                public class Parser {
                    public void parse(String input, Logger log) {
                        String[] tokens = %s;
                        log.info("parts {}", tokens[0]);
                        throw new IllegalArgumentException("Invalid entry " + tokens[0]);
                    }
                }
                """.formatted(split);
        SensitiveDataLoggingRule logs = new SensitiveDataLoggingRule();
        SensitiveExceptionMessageRule exceptions = new SensitiveExceptionMessageRule();
        assertThat(RuleTests.lines(logs, parsing)).isEmpty();
        assertThat(RuleTests.lines(exceptions, parsing)).isEmpty();
        String actual = parsing.replace("input", "accessToken").replace("tokens", "parts");
        assertThat(RuleTests.lines(logs, actual)).hasSize(1);
        assertThat(RuleTests.lines(exceptions, actual)).hasSize(1);
        assertThat(RuleTests.lines(logs, parsing.replace(split, "provider.load()"))).hasSize(1);
        assertThat(RuleTests.lines(logs, parsing.replace("tokens", "refreshTokens"))).hasSize(1);
    }

    @Test
    public void inheritedVoidResultOnImplicitReceiverNeedsNoValueCheck(@TempDir Path directory) throws IOException {
        String source = """
                import reactor.core.publisher.Mono;
                interface Source { public Mono<Void> pending(String name); }
                abstract class Jobs implements Source {
                    public void run(Mono<String> messages) {
                        save(messages.block());
                        save(messages.block());
                        save(messages.block());
                        save(messages.block());
                        save(messages.block());
                        pending("run").block();
                    }
                }
                """;
        UsuallyCheckedResultIgnoredRule rule = new UsuallyCheckedResultIgnoredRule();
        FileSystemSourceLoader loader = new FileSystemSourceLoader();
        Path file = Files.writeString(directory.resolve("Jobs.java"), source);
        assertThat(rule.checkProject(loader.load(directory).sources())).isEmpty();
        Files.writeString(file, source.replace("Mono<Void>", "Mono<String>"));
        assertThat(rule.checkProject(loader.load(directory).sources())).hasSize(1);
    }

    @ParameterizedTest
    @ValueSource(strings = {"org.springframework.lang", "org.jetbrains.annotations"})
    public void sourceContractChecksAnArgumentOnlyOnNormalExit(String namespace) {
        String code = """
                import %s.Contract;
                class Controller {
                    @Contract("_, null -> fail")
                    public static void verify(String message, @Nullable Object actual) { framework.check(actual); }
                    public int read(@Nullable String value) {
                        verify("input", value);
                        return value.length();
                    }
                }
                """.formatted(namespace);
        PossibleNullDereferenceRule rule = new PossibleNullDereferenceRule();
        assertThat(RuleTests.lines(rule, code)).isEmpty();
        assertThat(RuleTests.lines(rule, code.replace("_, null", "null, null"))).hasSize(1);
        assertThat(RuleTests.lines(rule, code.replace(namespace, "custom"))).hasSize(1);
        assertThat(RuleTests.lines(rule, code.replace("_, null", "null, _"))).hasSize(1);
        assertThat(RuleTests.lines(rule, code.replace("verify(\"input\", value);", """
                try { verify("input", value); } catch (Exception ignored) {}"""))).hasSize(1);
    }

    @Test
    public void checkingVarargsArrayDoesNotProveItsElementsNonNull() {
        String source = """
                import org.jetbrains.annotations.Contract;
                class Example {
                    @Contract("null -> fail")
                    public static void verify(String... values) { framework.check(values); }
                    public int read(@Nullable String value) {
                        verify();
                        verify(value);
                        return value.length();
                    }
                }
                """;
        assertThat(RuleTests.lines(new PossibleNullDereferenceRule(), source)).hasSize(1);
    }
}
