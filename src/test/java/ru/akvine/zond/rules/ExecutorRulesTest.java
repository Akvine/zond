package ru.akvine.zond.rules;

import org.junit.jupiter.api.Test;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.codesmell.ExecutorWithoutMdcRule;
import ru.akvine.zond.rules.concurrency.FutureGetInLoopRule;
import ru.akvine.zond.rules.resources.ExecutorNotShutdownRule;
import ru.akvine.zond.rules.resources.ThreadLocalNotRemovedRule;
import ru.akvine.zond.rules.resources.UnboundedExecutorRule;

import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Правила jr:76 - jr:79 и jr:88: ThreadLocal, пулы потоков, Future
 */
class ExecutorRulesTest {

    @Test
    public void threadLocalNotRemoved() {
        assertThat(RuleTests.lines(new ThreadLocalNotRemovedRule(), """
                class Sample {
                    private static final ThreadLocal<String> LEAKED = new ThreadLocal<>();
                    private static final ThreadLocal<String> CLEANED = new ThreadLocal<>();
                    private static final ThreadLocal<String> READ_ONLY = ThreadLocal.withInitial(() -> "x");
                    void run() {
                        LEAKED.set("a");
                        CLEANED.set("a");
                        try {
                            work(READ_ONLY.get());
                        } finally {
                            CLEANED.remove();
                        }
                    }
                }
                """)).containsExactly(2);
    }

    @Test
    public void unboundedExecutor() {
        assertThat(RuleTests.lines(new UnboundedExecutorRule(), """
                class Sample {
                    ExecutorService a = Executors.newCachedThreadPool();
                    ExecutorService b = Executors.newFixedThreadPool(4);
                    ExecutorService c = new ThreadPoolExecutor(2, 4, 1, TimeUnit.MINUTES, new LinkedBlockingQueue<>());
                    ExecutorService d = new ThreadPoolExecutor(2, Integer.MAX_VALUE, 1, TimeUnit.MINUTES, new SynchronousQueue<>());
                    ExecutorService ok1 = new ThreadPoolExecutor(2, 4, 1, TimeUnit.MINUTES, new LinkedBlockingQueue<>(100));
                    ExecutorService ok2 = new ThreadPoolExecutor(2, 4, 1, TimeUnit.MINUTES, new ArrayBlockingQueue<>(100));
                }
                """)).containsExactly(2, 3, 4, 5);
    }

    @Test
    public void executorNotShutdown() {
        assertThat(RuleTests.lines(new ExecutorNotShutdownRule(), """
                class Sample {
                    private final ExecutorService leaked = Executors.newFixedThreadPool(2);
                    private final ExecutorService managed = Executors.newFixedThreadPool(2);
                    void run() {
                        ExecutorService local = Executors.newSingleThreadExecutor();
                        local.submit(() -> work());
                        ExecutorService closed = Executors.newSingleThreadExecutor();
                        closed.submit(() -> work());
                        closed.shutdown();
                        try (ExecutorService scoped = Executors.newSingleThreadExecutor()) {
                            scoped.submit(() -> work());
                        }
                    }
                    ExecutorService create() {
                        ExecutorService created = new ThreadPoolExecutor(1, 1, 0, TimeUnit.SECONDS, new ArrayBlockingQueue<>(1));
                        return created;
                    }
                    @PreDestroy
                    void stop() {
                        managed.shutdownNow();
                    }
                }
                """)).containsExactly(2, 5);
    }

    @Test
    public void futureGetInLoop() {
        assertThat(RuleTests.lines(new FutureGetInLoopRule(), """
                class Sample {
                    void run(ExecutorService executor, List<Callable<String>> tasks, List<Future<String>> futures) throws Exception {
                        for (Callable<String> task : tasks) {
                            Future<String> future = executor.submit(task);
                            use(future.get());
                            use(executor.submit(task).get());
                        }
                        for (Future<String> future : futures) {
                            use(future.get());
                        }
                        tasks.forEach(task -> CompletableFuture.supplyAsync(() -> "x").join());
                    }
                }
                """)).containsExactly(5, 6, 11);
    }

    @Test
    public void executorWithoutMdc() {
        String pools = """
                class Sample {
                    ExecutorService a = Executors.newFixedThreadPool(2);
                    ExecutorService b = new ThreadPoolExecutor(1, 1, 0, TimeUnit.SECONDS, new ArrayBlockingQueue<>(1));
                }
                """;
        String filter = """
                class TraceFilter {
                    void doFilter(HttpServletRequest request) {
                        MDC.put("traceId", request.getHeader("X-Trace-Id"));
                    }
                }
                """;
        assertThat(RuleTests.checkProject(new ExecutorWithoutMdcRule(),
                Map.of("Sample.java", pools, "TraceFilter.java", filter)))
                .extracting(Violation::line)
                .containsExactly(2, 3);
        // Проект сам ничего не кладет в MDC - передавать в потоки нечего
        assertThat(RuleTests.checkProject(new ExecutorWithoutMdcRule(), Map.of("Sample.java", pools))).isEmpty();

        assertThat(RuleTests.lines(new ExecutorWithoutMdcRule(), """
                class Sample {
                    ExecutorService a = Executors.newFixedThreadPool(2);
                    void submit(Runnable task) {
                        Map<String, String> context = MDC.getCopyOfContextMap();
                        a.submit(() -> {
                            MDC.setContextMap(context);
                            task.run();
                        });
                    }
                }
                """)).isEmpty();
    }
}
