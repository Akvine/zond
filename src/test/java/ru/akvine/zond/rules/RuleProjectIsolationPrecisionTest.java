package ru.akvine.zond.rules;

import com.github.javaparser.ast.expr.NameExpr;
import org.junit.jupiter.api.Test;
import ru.akvine.zond.enums.Confidence;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.exceptions.UnhandledRequestValueParseRule;
import ru.akvine.zond.rules.security.MassAssignmentRule;
import ru.akvine.zond.rules.support.Taint;

import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

public class RuleProjectIsolationPrecisionTest {
    private static final String CONTROLLER = """
            @RestController class Controller {
                @GetMapping("/orders")
                Status get(@RequestParam String status) {
                    return Status.valueOf(status);
                }
            }
            enum Status { READY }
            """;

    @Test
    public void singletonRulesDoNotStoreTheCurrentProject() {
        Stream<Class<?>> rules = Stream.of(AbstractTaintRule.class, UnhandledRequestValueParseRule.class,
                MassAssignmentRule.class);
        assertThat(rules.flatMap(type -> Arrays.stream(type.getDeclaredFields()))
                .filter(field -> !Modifier.isStatic(field.getModifiers()))
                .map(Field::getName).toList()).isEmpty();
    }

    @Test
    public void concurrentAdviceDoesNotAffectAnotherApplication() throws Exception {
        PausingRule rule = new PausingRule();
        List<SourceFile> first = RuleTests.project(Map.of("First.java", CONTROLLER));
        List<SourceFile> second = RuleTests.project(Map.of("Second.java", CONTROLLER, "Advice.java", """
                @RestControllerAdvice class Advice {
                    @ExceptionHandler(IllegalArgumentException.class)
                    ResponseEntity<?> invalid() { return ResponseEntity.badRequest().build(); }
                }
                """));
        try (ExecutorService executor = Executors.newSingleThreadExecutor()) {
            Future<List<Violation>> pending = executor.submit(() -> rule.checkProject(first));
            try {
                assertThat(rule.ready.await(10, TimeUnit.SECONDS)).isTrue();
                assertThat(rule.checkProject(second)).isEmpty();
            } finally {
                rule.resume.countDown();
            }
            assertThat(pending.get(10, TimeUnit.SECONDS)).extracting(Violation::confidence)
                    .containsExactly(Confidence.CONFIRMED);
        }
    }

    @Test
    public void failedAnalysisDiscardsUnconsumedConfidence() {
        List<SourceFile> sources = RuleTests.project(Map.of("Controller.java", CONTROLLER));
        Taint taint = Taint.of(sources);
        FailingRule rule = new FailingRule();
        assertThatThrownBy(() -> rule.checkProject(sources)).isInstanceOf(IllegalStateException.class)
                .hasMessage("stop");
        assertThat(taint.takeConfidence()).isEqualTo(Confidence.SUSPICION);
        assertThat(new UnhandledRequestValueParseRule().checkProject(sources)).extracting(Violation::confidence)
                .containsExactly(Confidence.CONFIRMED);
    }

    public final class PausingRule extends UnhandledRequestValueParseRule {
        private final CountDownLatch ready = new CountDownLatch(1);
        private final CountDownLatch resume = new CountDownLatch(1);

        @Override
        public List<Violation> check(SourceFile source, Taint taint) {
            if (source.path().endsWith("First.java")) {
                ready.countDown();
                try {
                    assertThat(resume.await(10, TimeUnit.SECONDS)).isTrue();
                } catch (InterruptedException exception) {
                    Thread.currentThread().interrupt();
                    throw new AssertionError(exception);
                }
            }
            return super.check(source, taint);
        }
    }

    public final class FailingRule extends UnhandledRequestValueParseRule {
        @Override
        public List<Violation> check(SourceFile source, Taint taint) {
            NameExpr value = source.unit().findFirst(NameExpr.class, name -> name.getNameAsString().equals("status"))
                    .orElseThrow();
            assertThat(taint.findSource(value)).isPresent();
            throw new IllegalStateException("stop");
        }
    }
}
