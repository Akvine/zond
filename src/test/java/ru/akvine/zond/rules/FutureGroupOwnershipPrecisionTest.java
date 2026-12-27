package ru.akvine.zond.rules;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import ru.akvine.zond.rules.concurrency.TimeoutWithoutCancelRule;

import static org.assertj.core.api.Assertions.assertThat;

public class FutureGroupOwnershipPrecisionTest {
    private static final String WORK = """
            import java.util.*;
            import java.util.concurrent.*;
            class Dispatch {
                private final ExecutorService executor = Executors.newCachedThreadPool();
                public void send() {
                    Batch batch = new Batch();
                    Batch unrelated = new Batch();
                    try {
                        plan(batch);
                    } catch (RuntimeException failure) {
                        batch.stop();
                        throw failure;
                    }
                }
                private void plan(Batch owner) {
                    Map<Integer, Future<String>> tasks = new HashMap<>();
                    for (int i = 0; i < 2; i++) {
                        tasks.put(i, start(owner));
                    }
                    gather(tasks);
                }
                private Future<String> start(Batch group) {
                    try {
                        Future<String> task = executor.submit(() -> "ok");
                        group.handles.add(task);
                        return task;
                    } catch (RejectedExecutionException error) {
                        return CompletableFuture.failedFuture(error);
                    }
                }
                private void gather(Map<Integer, Future<String>> jobs) {
                    jobs.forEach((key, result) -> read(result));
                }
                private void read(Future<String> request) {
                    try { request.get(1, TimeUnit.SECONDS); }
                    catch (TimeoutException fault) { throw new IllegalStateException(fault); }
                    catch (Exception failure) { throw new RuntimeException(failure); }
                }
                public static final class Batch {
                    private final List<Future<String>> handles = new ArrayList<>();
                    private final List<Future<String>> others = new ArrayList<>();
                    public void stop() {
                        for (Future<String> handle : handles) {
                            handle.cancel(false);
                        }
                    }
                }
            }
            """;
    private final Rule deadline = new TimeoutWithoutCancelRule();

    @Test
    public void followsEveryTaskThroughTheRegistrationAndCollection() {
        assertThat(RuleTests.lines(deadline, WORK)).isEmpty();
        assertThat(RuleTests.lines(deadline, WORK.replace("handle : handles", "handle : others"))).hasSize(1);
        assertThat(RuleTests.lines(deadline, WORK.replace("group.handles.add(task);", ""))).hasSize(1);
        assertThat(RuleTests.lines(deadline, WORK.replace("batch.stop()", "unrelated.stop()"))).hasSize(1);
        assertThat(RuleTests.lines(deadline, WORK.replace("gather(tasks);",
                "tasks.put(3, executor.submit(() -> \"late\")); gather(tasks);"))).hasSize(1);
        assertThat(RuleTests.lines(deadline, WORK.replace("handle.cancel(false);", "handle.isDone();"))).hasSize(1);
    }

    @ParameterizedTest
    @ValueSource(strings = {"jobs.forEach(handle -> handle.cancel(true));",
            "for (Future<String> handle : jobs) { handle.cancel(false); }"})
    public void groupMayAlsoBeCancelledWithoutARegistry(String cleanup) {
        String source = """
                import java.util.*;
                import java.util.concurrent.*;
                class Reports {
                    public void run(List<Future<String>> jobs, List<Future<String>> unrelated) throws Exception {
                        try {
                            for (Future<String> job : jobs) { read(job); }
                        } catch (Exception problem) {
                            %s
                            throw problem;
                        }
                    }
                    private void read(Future<String> task) throws Exception {
                        try { task.get(1, TimeUnit.SECONDS); }
                        catch (TimeoutException fault) { throw fault; }
                    }
                }
                """.formatted(cleanup);
        assertThat(RuleTests.lines(deadline, source)).isEmpty();
        assertThat(RuleTests.lines(deadline, source.replace(cleanup, cleanup.replace("jobs", "unrelated")))).hasSize(1);
    }
}
