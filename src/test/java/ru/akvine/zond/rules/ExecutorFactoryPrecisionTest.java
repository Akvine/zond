package ru.akvine.zond.rules;

import org.junit.jupiter.api.Test;
import ru.akvine.zond.enums.Confidence;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.concurrency.VolatileNonAtomicRule;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

public class ExecutorFactoryPrecisionTest {
    private static final String WORKER = """
            package submission;
            import java.util.concurrent.*;
            import static dispatch.Schedulers.newSingleThreadScheduledExecutor;
            public class Batch {
                private final ScheduledExecutorService queue = newSingleThreadScheduledExecutor();
                private volatile int count;
                public void start() {
                    queue.scheduleWithFixedDelay(this::process, 0, 1, TimeUnit.SECONDS);
                }
                private void process() {
                    count = 0;
                    visit(10);
                }
                private void visit(int depth) {
                    if (depth > 0) { visit(depth - 1); }
                    count++;
                }
            }
            """;
    private static final String FACTORY = """
            package dispatch;
            import java.util.concurrent.*;
            public class Schedulers {
                public static ScheduledExecutorService newSingleThreadScheduledExecutor() {
                    return new Traced(new ScheduledThreadPoolExecutor(1));
                }
                private static Runnable decorate(Runnable job) {
                    return () -> {
                        try { job.run(); } catch (RuntimeException error) { log(error); }
                    };
                }
                public static class Traced extends DelegatingExecutor implements ScheduledExecutorService {
                    private final ScheduledExecutorService executor;
                    public Traced(ScheduledExecutorService executor) {
                        super(executor);
                        this.executor = executor;
                    }
                    public ScheduledFuture<?> scheduleWithFixedDelay(Runnable job, long delay, long period, TimeUnit unit) {
                        return executor.scheduleWithFixedDelay(decorate(job), delay, period, unit);
                    }
                }
            }
            """;

    @Test
    public void verifiesDelegateConstructorAndWhereWorkRuns() {
        assertThat(check(WORKER, FACTORY)).isEmpty();
        assertThat(check(WORKER, FACTORY.replace("Executor(1)", "Executor(4)"))).hasSize(1);
        assertThat(check(WORKER, FACTORY.replace("job.run();", "CompletableFuture.runAsync(job);"))).hasSize(1);
        assertThat(check(WORKER, FACTORY.replace("this.executor = executor;", "this.executor = otherPool();"))).hasSize(1);
        assertThat(check(WORKER, FACTORY.replace("return executor.", "return different."))).hasSize(1);
        assertThat(check(WORKER, FACTORY.replace("private final Scheduled", "private Scheduled"))).hasSize(1);
        assertThat(check(WORKER, FACTORY.replace("dispatch;", "different;")))
                .extracting(Violation::confidence).containsExactly(Confidence.SUSPICION);
    }

    @Test
    public void validatesStaticFactoryBodyRatherThanItsName() {
        String jdk = FACTORY.replace("new Traced(new ScheduledThreadPoolExecutor(1))",
                "Executors.newSingleThreadScheduledExecutor()");
        String worker = WORKER.replace("newSingleThreadScheduledExecutor", "scheduler");
        assertThat(check(worker, jdk.replace("newSingleThreadScheduledExecutor", "scheduler")
                .replace("Executors.scheduler", "Executors.newSingleThreadScheduledExecutor"))).isEmpty();
        String other = jdk.replace("Executors.newSingleThreadScheduledExecutor()", "Executors.newScheduledThreadPool(3)");
        assertThat(check(WORKER, other)).hasSize(1);
        assertThat(check(WORKER.replace("private void process", "public void process"), FACTORY)).hasSize(1);
        assertThat(check(WORKER.replace("private void process", "public void reset() {count=0;} private void process"),
                FACTORY)).hasSize(1);
    }

    private List<Violation> check(String source, String provider) {
        return new VolatileNonAtomicRule().checkProject(RuleTests.project(Map.of(
                "submission/Batch.java", source, "dispatch/Schedulers.java", provider)));
    }
}
