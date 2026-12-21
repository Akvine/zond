package ru.akvine.zond.rules;

import org.junit.jupiter.api.Test;
import ru.akvine.zond.enums.Confidence;
import ru.akvine.zond.rules.concurrency.SwallowedInterruptRule;
import ru.akvine.zond.rules.concurrency.VolatileNonAtomicRule;

import static org.assertj.core.api.Assertions.assertThat;

public class SerialExecutionPrecisionTest {
    private static final String WORKER = """
            import java.util.concurrent.*;
            class Indexer {
                private volatile int count;
                private final ScheduledExecutorService executor = Executors.newSingleThreadScheduledExecutor();
                public void start() {
                    executor.scheduleWithFixedDelay(this::scan, 0, 10, TimeUnit.SECONDS);
                }
                private void scan() {
                    count = 0;
                    visit(3);
                }
                private void visit(int depth) {
                    if (depth > 0) {
                        visit(depth - 1);
                    }
                    count++;
                }
            }
            """;

    @Test
    public void allWritesMustBeConfinedToTheSameSerialExecutor() {
        VolatileNonAtomicRule rule = new VolatileNonAtomicRule();
        assertThat(RuleTests.lines(rule, WORKER)).isEmpty();
        assertThat(RuleTests.lines(rule, WORKER.replace("private void scan", "public void scan"))).containsExactly(16);
        assertThat(RuleTests.lines(rule, WORKER.replace("public void start()", "public void reset() { count = 0; } public void start()")))
                .containsExactly(16);
        assertThat(RuleTests.lines(rule, WORKER.replace("newSingleThreadScheduledExecutor()", "newScheduledThreadPool(2)")))
                .containsExactly(16);
        assertThat(RuleTests.lines(rule, WORKER.replace("visit(3);", "parallel.submit(() -> visit(3));"))).containsExactly(16);
        assertThat(RuleTests.lines(rule, WORKER.replace("private volatile", "private static volatile"))).containsExactly(16);
        assertThat(RuleTests.lines(rule, WORKER.replace("public void start() {", "public void start() { parallel.submit(this::scan);")))
                .containsExactly(16);
    }

    @Test
    public void customFactoryNameIsOnlyAClue() {
        assertThat(RuleTests.check(new VolatileNonAtomicRule(), WORKER.replace("Executors.", "Custom.")))
                .singleElement().satisfies(report -> {
                    assertThat(report.confidence()).isEqualTo(Confidence.SUSPICION);
                    assertThat(report.message()).contains("контракт");
                });
    }

    @Test
    public void verifyingTheCurrentThreadStatusIsNotIgnoringAnInterrupt() {
        String code = """
                class RetryTest {
                    @Test public void verification() {
                        try { run(); }
                        catch (InterruptedException expected) { assertTrue(Thread.currentThread().isInterrupted()); }
                        finally { Thread.interrupted(); }
                        try { run(); }
                        catch (InterruptedException expected) { assertTrue(worker.isInterrupted()); }
                        try { run(); }
                        catch (InterruptedException failure) { other.interrupt(); }
                        try { run(); }
                        catch (InterruptedException failure) { Thread.currentThread().interrupt(); }
                    }
                }
                """;
        assertThat(RuleTests.lines(new SwallowedInterruptRule(), code)).containsExactly(7, 9);
    }
}
