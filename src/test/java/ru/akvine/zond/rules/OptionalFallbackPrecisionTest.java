package ru.akvine.zond.rules;

import com.github.javaparser.ast.expr.MethodCallExpr;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.security.HardcodedCredentialsRule;
import ru.akvine.zond.rules.security.SensitiveDataLoggingRule;
import ru.akvine.zond.rules.support.privacy.CredentialText;

import java.nio.file.Path;

import static org.assertj.core.api.Assertions.assertThat;

public class OptionalFallbackPrecisionTest {
    private static final String JAVA = """
            import java.util.*;
            class Auth {
                public void bind(String received, String password, org.slf4j.Logger log) {
                    Optional<String> value = Optional.of(received);
                    %s;
                }
            }
            """;

    @ParameterizedTest
    @ValueSource(strings = {"Optional.of(received).orElse(MARK)", "Optional.of(received).orElseGet(() -> MARK)",
            "value.orElse(MARK)", "Optional.ofNullable(java.util.Objects.requireNonNull(received)).orElse(MARK)",
            "Optional.of(received).filter(x -> true).orElse(MARK)",
            "Objects.requireNonNullElse(java.util.Objects.requireNonNull(received), MARK)",
            "Objects.requireNonNullElseGet(java.util.Objects.requireNonNull(received), () -> MARK)"})
    public void doesNotReportFallbackThatCannotBeSelected(String expression) {
        String actual = expression.replace("MARK", "\"unitX!47j\"");
        String text = expression.replace("MARK", "password");
        String source = JAVA.formatted("ds.setPassword(" + actual + "); log.info(" + text + ")");
        assertThat(RuleTests.check(new HardcodedCredentialsRule(), source)).isEmpty();
        assertThat(RuleTests.check(new SensitiveDataLoggingRule(), source)).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(strings = {"Optional.ofNullable(\"ok\").orElse(MARK)", "Objects.requireNonNullElse(\"ok\", MARK)",
            "Objects.requireNonNullElseGet(\"ok\", () -> MARK)"})
    public void explicitPrimaryPasswordIsStillALiteral(String expression) {
        String actual = expression.replace("MARK", "\"unitX!47j\"");
        String source = JAVA.formatted("ds.setPassword(" + actual + "); log.info(" + expression.replace("MARK", "password") + ")");
        assertThat(RuleTests.check(new HardcodedCredentialsRule(), source)).singleElement().satisfies(item ->
                assertThat(item.message()).doesNotContain("запасном"));
        assertThat(RuleTests.check(new SensitiveDataLoggingRule(), source)).isEmpty();
        MethodCallExpr call = RuleTests.parse(Path.of("Auth.java"), source).nodesOf(MethodCallExpr.class).stream()
                .filter(method -> method.getNameAsString().equals("setPassword")).findFirst().orElseThrow();
        assertThat(CredentialText.ofExpression(call.getArgument(0))).contains(new CredentialText.Constant("ok"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"Optional.of(MARK).orElse(received)", "Optional.ofNullable(received).orElse(MARK)",
            "Optional.ofNullable(received).orElseGet(() -> MARK)", "Optional.<String>empty().orElseGet(() -> MARK)",
            "Optional.ofNullable(MARK).orElse(received)", "Objects.requireNonNullElse(received, MARK)",
            "Objects.requireNonNullElseGet(received, () -> MARK)"})
    public void findsValueFromEitherReachableAlternative(String expression) {
        String actual = expression.replace("MARK", "\"unitX!47j\"");
        String text = expression.replace("MARK", "password");
        String source = JAVA.formatted("ds.setPassword(" + actual + "); log.info(" + text + ")");
        assertThat(RuleTests.check(new HardcodedCredentialsRule(), source)).extracting(Violation::line).containsExactly(5);
        assertThat(RuleTests.check(new SensitiveDataLoggingRule(), source)).extracting(Violation::line).containsExactly(5);
    }
}
