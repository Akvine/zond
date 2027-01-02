package ru.akvine.zond.rules;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import ru.akvine.zond.rules.exceptions.LostExceptionCauseRule;

import static org.assertj.core.api.Assertions.assertThat;

public class MissingCausePrecisionTest {
    private static final String CODE = """
            import java.io.*;
            class Batch {
                public void run(IOException exception) {
                    try {
                        throw exception;
                    } catch (IOException failure) {
                        %s
                    }
                }
            }
            """;

    @ParameterizedTest
    @ValueSource(strings = {"throw new RuntimeException(\"write\", failure.getCause());",
            "Throwable t = failure; Throwable reason = t.getCause(); throw new RuntimeException(reason);",
            "Throwable t = new IOException(failure.getCause()); throw new RuntimeException(t);",
            "Throwable t = failure.getCause(); throw new IllegalStateException(\"error\", t);",
            "Throwable t = failure; if (t.getCause() == null) { throw new RuntimeException(t.getCause()); } throw failure;"})
    public void missingNestedCauseCanLoseTheOriginalException(String body) {
        assertThat(RuleTests.lines(new LostExceptionCauseRule(), CODE.formatted(body))).hasSize(1);
    }

    @ParameterizedTest
    @ValueSource(strings = {"throw new RuntimeException(\"write\", failure);",
            "if (failure.getCause() != null) { throw new RuntimeException(failure.getCause()); } throw failure;",
            "Throwable t = failure; if (t.getCause() == null) { throw failure; } throw new RuntimeException(failure.getCause());",
            "throw new RuntimeException(failure.getCause() == null ? failure : failure.getCause());",
            "Throwable nested = new RuntimeException(failure); throw new RuntimeException(nested.getCause());",
            "Throwable reason = failure.getCause(); if (reason == null) { throw failure; } throw new RuntimeException(reason);"})
    public void explicitFallbackOrKnownWrapperCanSupplyARealCause(String body) {
        assertThat(RuleTests.lines(new LostExceptionCauseRule(), CODE.formatted(body))).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(strings = {"java.util.concurrent.ExecutionException", "java.util.concurrent.CompletionException",
            "java.lang.reflect.InvocationTargetException", "java.lang.reflect.UndeclaredThrowableException"})
    public void deliberateUnwrappingIsPreserved(String wrapper) {
        String source = CODE.formatted("throw new RuntimeException(failure.getCause());").replace("IOException", wrapper);
        assertThat(RuleTests.lines(new LostExceptionCauseRule(), source)).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "Throwable t = failure.getCause(); if (t instanceof IOException) { throw new RuntimeException(t); } throw failure;",
            "Throwable t = failure.getCause(); if (t instanceof IOException io) { throw new RuntimeException(io); } throw failure;",
            "if (failure.getCause() instanceof IOException io) { throw new RuntimeException(io); } throw failure;",
            "Throwable t = failure.getCause(); if (!(t instanceof IOException)) { throw failure; } throw new RuntimeException(t);",
            "Throwable t = failure.getCause(); if (java.util.Objects.isNull(t)) { throw failure; } throw new RuntimeException(t);",
            "Throwable t = failure.getCause(); if (java.util.Objects.nonNull(t)) { throw new RuntimeException(t); } throw failure;",
            "Throwable t = failure.getCause(); org.springframework.util.Assert.state(t != null, \"nested\"); throw new RuntimeException(t);",
            "Throwable t = failure.getCause(); org.springframework.util.Assert.notNull(t, \"nested\"); throw new RuntimeException(t);",
            "Throwable t = failure.getCause(); java.util.Objects.requireNonNull(t); throw new RuntimeException(t);",
            "Throwable t = failure.getCause(); if (t != null && ready()) { throw new RuntimeException(t); } throw failure;",
            "Throwable t = failure.getCause(); if (t == null || !ready()) { throw failure; } throw new RuntimeException(t);"
    })
    public void successfulGuardsCanExcludeAnEmptyCause(String body) {
        assertThat(RuleTests.lines(new LostExceptionCauseRule(), CODE.formatted(body))).isEmpty();
    }

    private static final String CONDITIONAL = """
            Throwable saved = (failure instanceof java.io.EOFException specific ? specific.getCause() : failure);
            %s
            throw new IllegalStateException("wrapper", saved);
            """;

    @ParameterizedTest
    @ValueSource(strings = {
            "org.springframework.util.Assert.state(saved != null, \"cause\");",
            "org.springframework.util.Assert.isTrue(null != saved, \"cause\");",
            "java.util.Objects.requireNonNull(saved);",
            "if (saved == null) { throw failure; }",
            "if (!(saved instanceof Throwable)) { throw failure; }",
            "Throwable alias = saved; if (alias == null) { throw failure; }"
    })
    public void aCheckedChoiceBetweenTheOriginalAndAnInnerCauseRetainsTheCause(String check) {
        String code = CODE.formatted(CONDITIONAL.formatted(check));
        assertThat(RuleTests.lines(new LostExceptionCauseRule(), code)).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "",
            "app.Assert.state(saved != null, \"not a framework check\");",
            "org.springframework.util.Assert.state(failure != null, \"different value\");",
            "org.springframework.util.Assert.state(saved != null || ready(), \"not a sufficient condition\");",
            "if (saved instanceof IOException) { throw failure; }",
            "if (saved == null && ready()) { throw failure; }",
            "if (saved == null) { log.info(\"missing\"); }",
            "java.util.Objects.requireNonNull(saved); saved = failure.getCause();",
            "if (saved == null) { throw failure; } saved = failure.getCause();"
    })
    public void anUnrelatedCheckOrAReassignmentDoesNotProtectTheCause(String check) {
        String code = CODE.formatted(CONDITIONAL.formatted(check));
        assertThat(RuleTests.lines(new LostExceptionCauseRule(), code)).hasSize(1);
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "if (!(t instanceof IOException)) { throw new RuntimeException(t); } throw failure;",
            "if (t instanceof IOException || ready()) { throw new RuntimeException(t); } throw failure;",
            "if (java.util.Objects.isNull(t)) { throw new RuntimeException(t); } throw failure;",
            "if (t instanceof IOException) { throw failure; } throw new RuntimeException(t);",
            "if (t != null && ready()) { throw failure; } throw new RuntimeException(t);"
    })
    public void negativeTypeTestsAndShortCircuitsCanStillLoseTheCause(String body) {
        String code = CODE.formatted("Throwable t = failure.getCause(); " + body);
        assertThat(RuleTests.lines(new LostExceptionCauseRule(), code)).hasSize(1);
    }

    @ParameterizedTest
    @ValueSource(strings = {"saved == null ? failure : saved", "saved != null ? saved : failure",
            "saved instanceof IOException ? saved : failure", "java.util.Objects.isNull(saved) ? failure : saved"})
    public void aTernaryGuardProtectsOnlyTheBranchOnWhichItHolds(String fallback) {
        String body = CONDITIONAL.formatted("").replace("wrapper\", saved", "wrapper\", " + fallback);
        assertThat(RuleTests.lines(new LostExceptionCauseRule(), CODE.formatted(body))).isEmpty();
        String wrong = body.replace(fallback, "saved == null ? saved : failure");
        assertThat(RuleTests.lines(new LostExceptionCauseRule(), CODE.formatted(wrong))).hasSize(1);
    }
}
