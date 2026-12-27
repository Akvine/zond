package ru.akvine.zond.rules;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.concurrency.DiscardOldestOnHandoffRule;
import ru.akvine.zond.rules.concurrency.DiscardedFutureRule;
import ru.akvine.zond.rules.concurrency.IgnoredSubmitResultRule;
import ru.akvine.zond.rules.concurrency.InvalidPoolLimitsRule;
import ru.akvine.zond.rules.concurrency.TaskAfterShutdownRule;
import ru.akvine.zond.rules.resources.ExecutorGracefulShutdownRule;
import ru.akvine.zond.rules.resources.ExecutorQueueSettingsRule;
import ru.akvine.zond.rules.resources.UnboundedExecutorRule;

import java.util.List;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Future;
import java.util.concurrent.RejectedExecutionHandler;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static ru.akvine.zond.rules.EnterpriseSamples.sample;

public class PoolContractPrecisionTest {
    private static final String METHOD = """
            import java.util.concurrent.*;
            class Dispatch {
                public void run(ExecutorService other, Runnable work, boolean stop) throws Exception {
                    %s
                }
            }
            """;
    private static final String POOL = """
            ThreadPoolExecutor pool = new ThreadPoolExecutor(1, 2, 0, TimeUnit.SECONDS,
                    new ArrayBlockingQueue<>(2), new ThreadPoolExecutor.DiscardPolicy());
            """;
    private static final String REPEATED = """
            ExecutorService alias = pool;
            for (int i = 0; i < 10; i++) {
                Future<?> result = alias.submit(work);
                collect(result);
            }
            """;

    @Test
    public void verifiesBothSilentPoliciesWithRealFuturesAndNoSleeps() throws Exception {
        checkSaturation(new ThreadPoolExecutor.DiscardPolicy(), false);
        checkSaturation(new ThreadPoolExecutor.DiscardOldestPolicy(), true);
    }

    private void checkSaturation(RejectedExecutionHandler policy, boolean firstDropped) throws Exception {
        ThreadPoolExecutor executor = new ThreadPoolExecutor(1, 1, 1, TimeUnit.MINUTES,
                new ArrayBlockingQueue<>(1), policy);
        CountDownLatch waiting = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        Future<Integer> first;
        Future<Integer> second;
        try {
            executor.execute(() -> {
                waiting.countDown();
                try {
                    if (!release.await(10, TimeUnit.SECONDS)) {
                        throw new AssertionError("Проверка не освободила рабочий поток");
                    }
                } catch (InterruptedException stopped) {
                    Thread.currentThread().interrupt();
                }
            });
            assertThat(waiting.await(5, TimeUnit.SECONDS)).isTrue();
            first = executor.submit(() -> 1);
            second = executor.submit(() -> 2);
        } finally {
            release.countDown();
            executor.shutdown();
            if (!executor.awaitTermination(5, TimeUnit.SECONDS)) {
                executor.shutdownNow();
            }
        }
        assertThat(executor.isTerminated()).isTrue();
        Future<Integer> dropped = firstDropped ? first : second;
        Future<Integer> accepted = firstDropped ? second : first;
        assertThat(dropped.isDone()).isFalse();
        assertThat(accepted.resultNow()).isEqualTo(firstDropped ? 2 : 1);
        assertThat(dropped.cancel(false)).isTrue();
    }

    @Test
    public void considersEffectiveHandlerAndWhichExecutorRunsTheStage() {
        DiscardedFutureRule rule = new DiscardedFutureRule();
        assertThat(scan(rule, POOL + REPEATED)).hasSize(1);
        assertThat(scan(rule, POOL + "Future<?> only = pool.submit(work);")).isEmpty();
        assertThat(scan(rule, POOL + REPEATED.replace("alias.submit(work)", "other.submit(work)"))).isEmpty();
        assertThat(scan(rule, POOL + REPEATED.replace("alias.submit(work)",
                "CompletableFuture.runAsync(work,alias)"))).hasSize(1);
        assertThat(scan(rule, POOL + REPEATED.replace("alias.submit(work)",
                "CompletableFuture.runAsync(work)"))).isEmpty();
        assertThat(scan(rule, POOL + "pool.setRejectedExecutionHandler(new ThreadPoolExecutor.AbortPolicy());"
                + REPEATED)).isEmpty();
        assertThat(scan(rule, POOL.replace("DiscardPolicy", "AbortPolicy")
                + "pool.setRejectedExecutionHandler(new ThreadPoolExecutor.DiscardPolicy());" + REPEATED)).hasSize(1);
        assertThat(scan(rule, POOL.replace("ArrayBlockingQueue<>(2)", "LinkedBlockingQueue<>()") + REPEATED)).isEmpty();
        assertThat(scan(rule, POOL + "for (int i=0;i<100;i++) { pool.execute(work); }")).isEmpty();
        assertThat(scan(rule, POOL + "for (int i=0;i<100;i++) { pool.submit(work); }")).isEmpty();
    }

    @Test
    public void detectsNoStorageForOldestTaskInJavaAndSpring() {
        DiscardOldestOnHandoffRule rule = new DiscardOldestOnHandoffRule();
        String jdk = POOL.replace("DiscardPolicy", "DiscardOldestPolicy")
                .replace("ArrayBlockingQueue<>(2)", "SynchronousQueue<>(true)");
        assertThat(scan(rule, jdk)).hasSize(1);
        assertThat(scan(rule, jdk.replace("DiscardOldestPolicy", "CallerRunsPolicy"))).isEmpty();
        assertThat(scan(rule, POOL.replace("DiscardPolicy", "DiscardOldestPolicy"))).isEmpty();
        String spring = """
                ThreadPoolTaskExecutor pool = new ThreadPoolTaskExecutor();
                pool.setQueueCapacity(0);
                pool.setRejectedExecutionHandler(new ThreadPoolExecutor.DiscardOldestPolicy());
                pool.initialize();
                """;
        assertThat(scan(rule, spring)).hasSize(1);
        assertThat(scan(rule, spring.replace("Capacity(0)", "Capacity(2)"))).isEmpty();
        assertThat(scan(rule, spring + "pool.setRejectedExecutionHandler(new ThreadPoolExecutor.AbortPolicy());"))
                .isEmpty();
        assertThat(scan(new DiscardedFutureRule(), jdk + REPEATED)).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(strings = {"pool.shutdown(); pool.execute(work);", "pool.close(); CompletableFuture.runAsync(work, pool);",
            "ExecutorService alias = pool; alias.shutdownNow(); pool.submit(work);",
            "if (stop) { pool.shutdown(); pool.submit(work); }"})
    public void shutdownDominatesSubmissionOnTheSamePath(String body) {
        assertThat(scan(new TaskAfterShutdownRule(), POOL + body)).hasSize(1);
    }

    @ParameterizedTest
    @ValueSource(strings = {"pool.execute(work); pool.shutdown();", "pool.shutdown(); other.submit(work);",
            "if (stop) { pool.shutdown(); } else { pool.submit(work); }",
            "pool.shutdown(); if (!pool.isShutdown()) { pool.submit(work); }",
            "pool.shutdown(); if (pool.isShutdown()) { return; } pool.submit(work);",
            "pool.shutdown(); pool = new ThreadPoolExecutor(1,2,1,TimeUnit.DAYS,new SynchronousQueue<>()); pool.submit(work);"})
    public void respectsLivenessTestsAndReassignment(String body) {
        assertThat(scan(new TaskAfterShutdownRule(), POOL + body)).isEmpty();
    }

    @Test
    public void constructorChecksOnlyKnownSizesAndTheCorrectArgument() {
        InvalidPoolLimitsRule rule = new InvalidPoolLimitsRule();
        assertThat(scan(rule, POOL.replace("1, 2", "3, 2"))).hasSize(1);
        assertThat(scan(rule, POOL.replace("1, 2", "0, 0"))).hasSize(1);
        assertThat(scan(rule, POOL.replace("1, 2", "0, 1"))).isEmpty();
        assertThat(scan(rule, POOL.replace("Queue<>(2)", "Queue<>(0)"))).hasSize(1);
        assertThat(scan(rule, POOL + "pool.allowCoreThreadTimeOut(true);")).hasSize(1);
        assertThat(scan(rule, POOL + "pool.setKeepAliveTime(3, TimeUnit.SECONDS); pool.allowCoreThreadTimeOut(true);"))
                .isEmpty();
        assertThat(scan(rule, POOL.replace("1, 2", "minimum(), maximum()"))).isEmpty();
        assertThat(scan(rule, "ThreadPoolTaskExecutor pool = new ThreadPoolTaskExecutor(); pool.setQueueCapacity(0);"))
                .isEmpty();
        String shadow = METHOD.formatted(POOL.replace("1, 2", "4, 2"))
                .replace("java.util.concurrent.*", "app.ThreadPoolExecutor");
        assertThat(rule.checkContext(sample(shadow))).isEmpty();
    }

    @Test
    public void queueCapacityIsNotInitialAllocationOrKeepAliveTime() {
        UnboundedExecutorRule rule = new UnboundedExecutorRule();
        String priority = POOL.replace("ArrayBlockingQueue<>(2)", "PriorityBlockingQueue<>(2)");
        assertThat(RuleTests.lines(rule, METHOD.formatted(priority))).hasSize(1);
        assertThat(RuleTests.lines(rule, METHOD.formatted(POOL.replace(", 0,", ", Integer.MAX_VALUE,")))).isEmpty();
        String aliased = "BlockingQueue<Runnable> jobs = new LinkedBlockingQueue<>();"
                + POOL.replace("new ArrayBlockingQueue<>(2)", "jobs");
        assertThat(RuleTests.lines(rule, METHOD.formatted(aliased))).hasSize(1);
        String explicit = "RejectedExecutionHandler handler = new ThreadPoolExecutor.AbortPolicy();"
                + POOL.replace("new ThreadPoolExecutor.DiscardPolicy()", "handler");
        assertThat(new ExecutorQueueSettingsRule().checkContext(sample(METHOD.formatted(explicit)))).isEmpty();
    }

    @Test
    public void noNeedToDrainALocalPoolWithOnlyConfigurationCalls() {
        String body = POOL.replace(", new ThreadPoolExecutor.DiscardPolicy()", "")
                + "try { pool.allowCoreThreadTimeOut(false); } finally { pool.shutdown(); }";
        String code = METHOD.formatted(body);
        ExecutorGracefulShutdownRule shutdown = new ExecutorGracefulShutdownRule();
        ExecutorQueueSettingsRule queue = new ExecutorQueueSettingsRule();
        assertThat(RuleTests.lines(shutdown, code)).isEmpty();
        assertThat(queue.checkContext(sample(code))).isEmpty();
        String active = code.replace("pool.allowCoreThreadTimeOut(false);", "pool.execute(work);");
        assertThat(RuleTests.lines(shutdown, active)).hasSize(1);
        assertThat(queue.checkContext(sample(active))).hasSize(1);
        assertThat(queue.checkContext(sample(code.replace("pool.allowCoreThreadTimeOut(false);", "publish(pool);"))))
                .hasSize(1);
    }

    @Test
    public void noLostResultOnAnImpossiblePath() {
        String body = "other.shutdown(); if (!other.isShutdown()) { other.submit(work); }";
        IgnoredSubmitResultRule rule = new IgnoredSubmitResultRule();
        assertThat(RuleTests.lines(rule, METHOD.formatted(body))).isEmpty();
        assertThat(RuleTests.lines(rule, METHOD.formatted(body.replace("other.shutdown();", "")))).hasSize(1);
    }

    private List<Violation> scan(EnterpriseRule rule, String body) {
        return rule.checkContext(sample(METHOD.formatted(body)));
    }
}
