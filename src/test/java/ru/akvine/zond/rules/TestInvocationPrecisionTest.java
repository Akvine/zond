package ru.akvine.zond.rules;

import com.github.javaparser.ast.expr.MethodCallExpr;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInfo;
import org.junit.jupiter.api.extension.ConditionEvaluationResult;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.Mockito;
import ru.akvine.zond.loaders.FileSystemSourceLoader;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.rules.concurrency.IgnoredSubmitResultRule;
import ru.akvine.zond.rules.logical.IgnoredResultRule;
import ru.akvine.zond.rules.logical.OptionalMisuseRule;
import ru.akvine.zond.rules.resources.ExecutorGracefulShutdownRule;
import ru.akvine.zond.rules.support.TestDoubles;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

public class TestInvocationPrecisionTest {
    private static final String JUPITER = """
            import org.junit.jupiter.api.*;
            import org.junit.jupiter.params.ParameterizedTest;
            import java.lang.reflect.Method;
            import java.util.Optional;
            class Suite {
                %s
            }
            """;

    @BeforeAll
    public static void containerHasNoTestMethod(TestInfo info) {
        assertThat(info.getTestMethod()).isEmpty();
    }

    @BeforeEach
    public void preparingATestHasAMethod(TestInfo info) {
        assertThat(info.getTestMethod()).isPresent();
    }

    @AfterEach
    public void finishingATestHasAMethod(TestInfo info) {
        assertThat(info.getTestMethod()).isPresent();
    }

    public SourceFile load(Path root, String text, Class<?> library) throws Exception {
        Files.writeString(root.resolve("Suite.java"), text);
        Path jar = Path.of(library.getProtectionDomain().getCodeSource().getLocation().toURI());
        return new FileSystemSourceLoader().load(root, path -> true, List.of(jar)).sources().getFirst();
    }

    @ParameterizedTest
    @ValueSource(strings = {"Test", "ParameterizedTest", "BeforeEach", "AfterEach", "RepeatedTest"})
    public void methodCallbacksAndTheirPrivateHelpersReceiveTheCurrentMethod(String callback, TestInfo info) {
        assertThat(info.getTestMethod()).isPresent();
        String code = JUPITER.formatted("""
                @%s public void exercise(TestInfo info) { read(info); }
                private void read(TestInfo parameter) {
                    TestInfo alias = parameter;
                    Optional<Method> method = alias.getTestMethod();
                    method.get();
                }
                """.formatted(callback));
        assertThat(RuleTests.lines(new OptionalMisuseRule(), code)).isEmpty();
        assertThat(RuleTests.lines(new OptionalMisuseRule(), code.replace("@" + callback, "@BeforeAll"))).hasSize(1);
    }

    @Test
    public void realJupiterApiKeepsClassScopeAndDirectManualCallsVisible(@TempDir Path root) throws Exception {
        String code = JUPITER.formatted("""
                @BeforeAll public static void setup(TestInfo info) {
                    info.getTestMethod().get();
                    read(info);
                }
                private static void read(TestInfo info) { info.getTestMethod().get(); }
                @Test public void test(TestInfo info) {
                    info.getTestMethod().get();
                    read(info);
                }
                """);
        assertThat(new OptionalMisuseRule().check(load(root, code, TestInfo.class)))
                .extracting(finding -> finding.line()).containsExactly(7, 10);
    }

    @Test
    public void unrelatedTypesAndReassignedParametersAreNotTrusted() {
        String code = JUPITER.formatted("""
                @Test public void test(TestInfo info) {
                    Optional<Method> method = info.getTestMethod();
                    method.get();
                }
                """);
        OptionalMisuseRule rule = new OptionalMisuseRule();
        assertThat(RuleTests.lines(rule, code.replace("TestInfo info", "vendor.TestInfo info"))).hasSize(1);
        assertThat(RuleTests.lines(rule, code.replace("Optional<Method>", "info = other(); Optional<Method>"))).hasSize(1);
        assertThat(RuleTests.lines(rule, code.replace("@Test ", "@vendor.Test "))).hasSize(1);
        assertThat(RuleTests.lines(rule, code.replace("@Test ", ""))).hasSize(1);
    }

    @ParameterizedTest
    @ValueSource(strings = {"verify(%s)", "org.mockito.Mockito.verify(%s, times(1))", "then(%s).should()",
            "then(%s).should(times(1))", "order.verify(%s)"})
    public void mockVerificationsDoNotExecuteTheOperation(String check, @TempDir Path root) throws Exception {
        String code = """
                import static org.mockito.Mockito.verify;
                import static org.mockito.Mockito.times;
                import static org.mockito.BDDMockito.then;
                import org.mockito.InOrder;
                import java.util.concurrent.ExecutorService;
                class Suite {
                    public void exercise(InOrder order, ExecutorService executor, CharSequence text, Runnable task) {
                        %s.submit(task);
                        %s.shutdown();
                        %s.length();
                        executor.submit(task);
                        executor.shutdown();
                        text.length();
                    }
                }
                """.formatted(check.formatted("executor"), check.formatted("executor"), check.formatted("text"));
        SourceFile file = load(root, code, Mockito.class);
        assertThat(new IgnoredSubmitResultRule().check(file)).extracting(f -> f.line()).containsExactly(11);
        assertThat(new ExecutorGracefulShutdownRule().check(file)).extracting(f -> f.line()).containsExactly(12);
        assertThat(new IgnoredResultRule().check(file)).extracting(f -> f.line()).containsExactly(13);
    }

    @Test
    public void realArgumentEffectsAndShadowedVerifiersArePreserved() {
        String program = """
                import static org.mockito.Mockito.verify;
                class Suite {
                    public void run() { verify(client).read(repo.load()); }
                }
                """;
        List<MethodCallExpr> calls = RuleTests.parse(Path.of("Sample.java"), program).nodesOf(MethodCallExpr.class);
        assertThat(calls.stream().filter(TestDoubles::intercepted).map(MethodCallExpr::getNameAsString))
                .containsExactly("read");
        String shadow = program.replace("class Suite {", "class Suite { public Client verify(Client c) { return c; }");
        assertThat(RuleTests.parse(Path.of("Sample.java"), shadow).nodesOf(MethodCallExpr.class))
                .noneMatch(TestDoubles::intercepted);
        String other = program.replace("verify(client)", "other.Mockito.verify(client)");
        assertThat(RuleTests.parse(Path.of("Sample.java"), other).nodesOf(MethodCallExpr.class))
                .noneMatch(TestDoubles::intercepted);
    }

    @Test
    public void protectedTestFixtureRequiresMethodContextAtAllCallSites(@TempDir Path root) throws Exception {
        Path tests = Files.createDirectories(root.resolve("src/test/java"));
        Files.writeString(tests.resolve("Fixture.java"), """
                import org.junit.jupiter.api.TestInfo;
                public abstract class Fixture {
                    protected void capture(TestInfo info) { capture("test", info); }
                    protected void capture(String prefix, TestInfo info) { info.getTestMethod().get(); }
                }
                """);
        String suite = """
                import org.junit.jupiter.api.*;
                public class Suite extends Fixture {
                    @Test public void start(TestInfo info) { capture(info); }
                    @AfterEach public void clean(TestInfo info) { capture("after", info); }
                }
                """;
        Path consumer = tests.resolve("Suite.java");
        Files.writeString(consumer, suite);
        assertThat(projectFindings(root)).isZero();
        Files.writeString(consumer, suite.replace("@Test ", "@BeforeAll "));
        assertThat(projectFindings(root)).isOne();
        Files.writeString(consumer, suite.replace("@Test ", ""));
        assertThat(projectFindings(root)).isOne();
        Files.writeString(consumer, suite.replace("capture(info);", "java.util.function.Consumer<TestInfo> cb = this::capture;"));
        assertThat(projectFindings(root)).isOne();
        Files.writeString(consumer, suite.replace("capture(info);", "capture(\"before\", info);")
                .replace("@Test ", "@BeforeAll "));
        assertThat(projectFindings(root)).isOne();
    }

    private int projectFindings(Path root) throws Exception {
        Path jar = Path.of(TestInfo.class.getProtectionDomain().getCodeSource().getLocation().toURI());
        List<SourceFile> sources = new FileSystemSourceLoader().load(root, path -> true, List.of(jar)).sources();
        assertThat(sources).hasSize(2);
        return new OptionalMisuseRule().checkProject(sources).size();
    }

    @Test
    public void junitReasonsNeedNonBlankTextOnEveryReturningPath(@TempDir Path root) throws Exception {
        assertThat(ConditionEvaluationResult.disabled("kept").getReason()).contains("kept");
        assertThat(ConditionEvaluationResult.enabled("  ").getReason()).isEmpty();
        assertThat(ConditionEvaluationResult.disabled(null).getReason()).isEmpty();
        String program = """
                import org.junit.jupiter.api.extension.ConditionEvaluationResult;
                import java.util.Optional;
                class Check {
                    private final Condition condition = new Condition();
                    public void verify(String input) {
                        ConditionEvaluationResult result = condition.evaluate(input);
                        result.getReason().get();
                    }
                }
                class Condition extends Base {
                    public ConditionEvaluationResult evaluate(String supplied) { return calculate(supplied); }
                }
                class Base {
                    protected ConditionEvaluationResult calculate(String value) {
                        if (value == null) {
                            return ConditionEvaluationResult.enabled("missing");
                        }
                        ConditionEvaluationResult result;
                        if (value.length() > 5) {
                            String reason = Optional.of(value).filter(org.springframework.util.StringUtils::hasText)
                                    .orElseGet(() -> String.format("%s does not match", value));
                            result = ConditionEvaluationResult.disabled(reason);
                        } else {
                            String reason = String.format("evaluated %s", value);
                            result = value.isEmpty() ? ConditionEvaluationResult.disabled(reason)
                                    : ConditionEvaluationResult.enabled(reason);
                        }
                        return result;
                    }
                }
                """;
        OptionalMisuseRule rule = new OptionalMisuseRule();
        assertThat(rule.check(load(root, program, TestInfo.class))).isEmpty();
        for (String unsafe : List.of(program.replace("\"missing\"", "null"), program.replace("\"missing\"", "\"   \""),
                program.replace("evaluated %s", "%s"), program.replace("org.springframework.util.StringUtils::hasText",
                        "v -> true"), program.replace("%s does not match", "%s"))) {
            assertThat(rule.check(load(root, unsafe, TestInfo.class))).as(unsafe).hasSize(1);
        }
    }

    @Test
    public void mutableReceiversAndOverridingMethodsKeepTheMissingReasonVisible(@TempDir Path root) throws Exception {
        String code = """
                import org.junit.jupiter.api.extension.ConditionEvaluationResult;
                class TestCase {
                    private final Base source = new Subclass();
                    public void run() { source.read().getReason().get(); }
                }
                class Base {
                    public ConditionEvaluationResult read() { return makeResult(); }
                    protected ConditionEvaluationResult makeResult() { return ConditionEvaluationResult.enabled("real"); }
                }
                class Subclass extends Base {
                    @Override protected ConditionEvaluationResult makeResult() { return ConditionEvaluationResult.disabled(null); }
                }
                """;
        OptionalMisuseRule rule = new OptionalMisuseRule();
        assertThat(rule.check(load(root, code, TestInfo.class))).hasSize(1);
        String exact = code.replace("new Subclass()", "new Base()");
        assertThat(rule.check(load(root, exact, TestInfo.class))).isEmpty();
        assertThat(rule.check(load(root, exact.replace("final Base", "Base"), TestInfo.class))).hasSize(1);
    }
}
