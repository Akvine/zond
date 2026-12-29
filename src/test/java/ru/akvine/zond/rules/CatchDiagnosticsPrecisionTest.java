package ru.akvine.zond.rules;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import ru.akvine.zond.rules.exceptions.LostStackTraceInLogRule;

import static org.assertj.core.api.Assertions.assertThat;

public class CatchDiagnosticsPrecisionTest {
    private static final String HANDLER = """
            class Client {
                org.slf4j.Logger log;
                String value;
                Throwable other;
                public void save(Throwable failure) { log.error("failed", failure); }
                public String brief(Throwable error) { return error.getMessage(); }
                public void call(boolean flag) {
                    try {
                        work();
                    } catch (RuntimeException ex) {
                        %s
                    }
                }
            }
            """;
    private final LostStackTraceInLogRule rule = new LostStackTraceInLogRule();

    @ParameterizedTest
    @ValueSource(strings = {
            "log.error(\"{} {}\", ex, ex.getMessage());", "log.error(\"{} {}\", ex, value);",
            "log.error(\"{}\", ex, other);", "String msg = ex.getMessage(); log.error(\"{}\", msg);",
            "String msg = ex.toString(); log.error(msg);", "Throwable t = ex; log.error(t.getMessage());",
            "Throwable t = ex; log.error(\"{}\", t.toString());",
            "log.error(\"{}\", ex.getMessage(), new RuntimeException());",
            "log.atError().log(\"{}\", ex.getMessage());",
            "log.atWarn().setMessage(ex.getMessage()).log();",
            "log.atWarn().addKeyValue(\"why\", ex.getMessage()).log(\"fail\");",
            "log.error(\"{}\", new Object[]{ex.getMessage()});",
            "log.error(\"{} {}\", value, ex.getMessage());", "log.error(\"{}\", ex.getMessage().trim());",
            "log.error(\"err:\" + ex.getLocalizedMessage());",
            "log.error(String.format(\"err: %s\", ex.getMessage()));",
            "log.error(String.format(\"%2$s\", value, ex.getMessage()));",
            "if (flag) { throw ex; } log.error(\"{}\", ex.getMessage());",
            "log.error(ex.getMessage()); if (flag) { throw ex; }",
            "Throwable t = other; log.error(ex.getMessage()); throw new RuntimeException(t);",
            "if (flag) { save(ex); return; } log.error(ex.getMessage());",
            "log.error(\"{}\", brief(ex));", "brief(ex); log.error(ex.getMessage());",
            "if (flag) { log.error(\"fail\", ex); } log.error(ex.getMessage());",
            "log.error(ex.getMessage()); try { throw ex; } finally { return; }",
            "String text = value; if (flag) { text = ex.getMessage(); } log.error(text);"})
    public void someReachablePathShowsOnlyTheText(String body) {
        assertThat(RuleTests.lines(rule, HANDLER.formatted(body))).containsExactly(11);
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "log.error(\"failed\", ex);", "log.error(\"{}\", ex.getMessage(), ex);",
            "log.error(\"{} {}\", ex.getMessage(), value, ex);",
            "String message = ex.getMessage(); log.error(\"{}\", message, ex);",
            "String msg = ex.getMessage(); msg = value; log.error(msg);",
            "Throwable t = ex; log.error(\"{}\", t.getMessage(), t);",
            "Throwable t = other; log.error(t.getMessage());",
            "log.error(\"{}\", ex.getMessage(), new RuntimeException(ex));",
            "log.atError().setCause(ex).log(\"{}\", ex.getMessage());",
            "log.atWarn().setCause(ex).setMessage(ex.getMessage()).log();",
            "log.atWarn().addKeyValue(\"why\", ex.getMessage()).setCause(ex).log(\"fail\");",
            "log.error(\"{}\", new Object[]{ex.getMessage(), ex});",
            "log.error(\"done\", ex.getMessage());", "log.error(\"{}\", value, ex.getMessage());",
            "log.error(\"{}\", ex.getMessage().length());", "log.error(\"{}\", ex.getMessage().isBlank());",
            "log.error(\"{}\", ex.getMessage() == null);", "log.error(String.format(\"%1$s\", value, ex.getMessage()));",
            "log.error(\"{}\", ex.getMessage()); throw ex;",
            "log.error(\"{}\", ex.getMessage()); throw new RuntimeException(ex);",
            "Throwable t = ex; log.error(ex.getMessage()); throw new RuntimeException(t);",
            "save(ex); log.error(ex.getMessage());", "log.error(\"{}\", brief(other));",
            "log.error(\"{}\", ex.getMessage()); save(ex);", "log.error(\"fail\", ex); log.error(ex.getMessage());",
            "log.error(\"{}\", value);", "log.error(ex.getMessage()); if (flag) { throw ex; } else { save(ex); }",
            "try { log.error(ex.getMessage()); } finally { log.error(\"detail\", ex); }",
            "Runnable unused = () -> log.error(ex.getMessage());", "log.atDebug().log(ex.getMessage());"})
    public void ignoresNonRenderedMessagesAndPathsPreservingTheStack(String body) {
        assertThat(RuleTests.lines(rule, HANDLER.formatted(body))).isEmpty();
    }

    @Test
    public void nestedCauseDoesNotRepresentTheOuterFailure() {
        String expression = "log.error(\"{} {}\", ex.getMessage(), ex.getCause());"
                + "throw new IllegalStateException(ex.getMessage(), ex.getCause());";
        assertThat(RuleTests.lines(rule, HANDLER.formatted(expression))).containsExactly(11);
        assertThat(RuleTests.lines(rule, HANDLER.formatted(expression.replace("ex.getCause()", "ex")))).isEmpty();
    }

    @Test
    public void recognizesBothBranchesOfAPatternMatchingTranslator() {
        String translator = """
                class Retry {
                    public void run(org.slf4j.Logger logger) {
                        try { runAction(); } catch (Exception failure) {
                            logger.warn("{}", failure.getMessage());
                            throw translate(failure);
                        }
                    }
                    public static RuntimeException translate(Exception input) {
                        return input instanceof RuntimeException text
                                ? text : new RuntimeException(input);
                    }
                }
                """;
        assertThat(RuleTests.lines(rule, translator)).isEmpty();
        String loses = translator.replace("new RuntimeException(input)", "new RuntimeException(input.getMessage())");
        assertThat(RuleTests.lines(rule, loses)).containsExactly(4);
    }

    @Test
    public void reportLocationsDoNotMergeSiblingBranches() {
        String body = """
                if (flag) {
                    log.error(ex.getMessage());
                    throw ex;
                }
                log.error(ex.toString());
                log.warn(ex.getLocalizedMessage());
                """;
        assertThat(RuleTests.lines(rule, HANDLER.formatted(body))).containsExactly(15, 16);
    }
}
