package ru.akvine.zond.rules;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import ru.akvine.zond.rules.concurrency.FutureGetInLoopRule;
import ru.akvine.zond.rules.performance.HttpCallInLoopRule;

import java.net.URLClassLoader;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

public class AwaitedResultsPrecisionTest {
    private static final String PROGRAM = """
            package probes;
            import java.util.*;
            import java.util.concurrent.*;
            public class %s {
                public @interface FeignClient {}
                @FeignClient public interface Remote { public CompletableFuture<Integer> fetch(int key); }
                public static final RuntimeException marker = new IllegalArgumentException();
                public static Remote remote = key -> CompletableFuture.failedFuture(marker);

                public static boolean run() throws Exception {
                    try {
                        execute(List.of(1,2), true);
                        execute(List.of(1,2), false);
                        return false;
                    } catch (CompletionException | ExecutionException error) {
                        return error.getCause() == marker;
                    }
                }
                public static CompletableFuture<Integer> choose(CompletableFuture<Integer> left,
                                                                  CompletableFuture<Integer> right, boolean first) {
                    if (first) {
                        return left.thenApply(value -> value);
                    }
                    return right;
                }
                public static CompletableFuture<Integer> relay(CompletableFuture<Integer> input, boolean enabled) {
                    return choose(input.copy(), CompletableFuture.completedFuture(0), enabled);
                }
                public static void execute(List<Integer> items, boolean enabled) throws Exception {
                    for (int id : items) {
                        CompletableFuture<Integer> job = START;
                        CompletableFuture<Integer> ready = CompletableFuture.completedFuture(1);
                        %s
                    }
                }
            }
            """;

    public static void cases(Map<String, String> samples, boolean network, String action) {
        String start = network ? "remote.fetch(id)" : "CompletableFuture.supplyAsync(() -> { throw marker; })";
        for (String wait : List.of("join()", "get()", "get(10, TimeUnit.SECONDS)")) {
            String name = "Wait" + samples.size();
            samples.put("probes/" + name + ".java", PROGRAM.formatted(name, action.replace("WAIT", wait))
                    .replace("START", start));
        }
    }

    @Test
    public void actualDependencyControlsBothNetworkAndExecutorFindings(@TempDir Path temp) throws Exception {
        for (boolean network : List.of(false, true)) {
            Map<String, String> samples = new LinkedHashMap<>();
            for (String value : List.of("job", "ready")) {
                for (String action : List.of(
                        "VALUE.WAIT;",
                        "CompletionStage<Integer> derived = VALUE.thenApply(v -> v); derived.toCompletableFuture().WAIT;",
                        "CompletableFuture<Integer> chained = VALUE.thenCompose(CompletableFuture::completedFuture); chained.WAIT;",
                        "CompletableFuture.allOf(ready, VALUE).WAIT;",
                        "CompletableFuture<?>[] tasks = {ready}; tasks[0] = VALUE; CompletableFuture.allOf(tasks).WAIT;",
                        "List<CompletableFuture<Integer>> tasks = new ArrayList<>(); tasks.add(VALUE); "
                                + "CompletableFuture.allOf(tasks.toArray(CompletableFuture[]::new)).WAIT;",
                        "ready.thenCombine(VALUE, Integer::sum).WAIT;",
                        "CompletableFuture<Void> group = CompletableFuture.allOf(VALUE); job = ready; group.WAIT;",
                        "CompletableFuture.anyOf(new CompletableFuture<>(), VALUE).WAIT;",
                        "choose(ready, VALUE, false).WAIT;",
                        "relay(VALUE, true).WAIT;")) {
                    cases(samples, network, action.replace("VALUE", value));
                }
            }
            cases(samples, network, "CompletableFuture.anyOf(ready, job).WAIT;");
            cases(samples, network, "Callable<Integer> readLater = () -> job.WAIT; ready.WAIT;");
            cases(samples, network, "job = ready; job.WAIT;");
            cases(samples, network, "job.WAIT; job = ready;");
            for (String test : List.of("enabled", "!enabled")) {
                for (String action : List.of(
                        "CompletableFuture<Integer> selected = enabled ? job : ready; if (TEST) { selected.WAIT; }",
                        "CompletableFuture<Integer> selected; if (enabled) { selected = job; } else { selected = ready; }"
                                + " if (TEST) { selected.WAIT; }",
                        "if (!enabled) { job = ready; } if (TEST) { job.WAIT; }",
                        "relay(enabled ? job : ready, TEST).WAIT;",
                        "if (TEST) { choose(job, ready, enabled).WAIT; }")) {
                    cases(samples, network, action.replace("TEST", test));
                }
            }
            compare(temp.resolve(network ? "remote" : "executor"), samples,
                    network ? new HttpCallInLoopRule() : new FutureGetInLoopRule());
        }
    }

    public static void compare(Path root, Map<String, String> samples, Rule rule) throws Exception {
        List<String> differences = new ArrayList<>();
        try (URLClassLoader compiled = RuntimeSamples.compile(root, samples)) {
            for (Map.Entry<String, String> sample : samples.entrySet()) {
                String type = sample.getKey().replace(".java", "").replace('/', '.');
                boolean observed = (boolean) compiled.loadClass(type).getMethod("run").invoke(null);
                if (RuleTests.check(rule, sample.getValue()).size() != (observed ? 1 : 0)) {
                    differences.add(type + " observed=" + observed + " " + sample.getValue().lines()
                            .filter(line -> line.contains(".join()") || line.contains(".get(")).toList());
                }
            }
        }
        assertThat(differences).as(rule.code()).isEmpty();
    }

    @Test
    public void completedRacePollingAndDeferredTasksAreNotBlockingWaits() {
        String source = """
                import java.util.concurrent.*;
                public class Worker {
                    public void execute(ExecutorService pool, int[] ids) throws Exception {
                        for (int id : ids) {
                            Future<Integer> task = pool.submit(() -> id);
                            task.get(0, TimeUnit.SECONDS);
                            CompletableFuture<Integer> pending = CompletableFuture.supplyAsync(() -> id);
                            pending.getNow(0);
                            CompletableFuture.anyOf(CompletableFuture.completedFuture(0), pending).join();
                            Runnable later = () -> pending.join();
                            pending.thenApply(value -> value + id).join();
                        }
                    }
                }
                """;
        assertThat(RuleTests.lines(new FutureGetInLoopRule(), source)).containsExactly(11);
    }

    @Test
    public void twoMethodsCanStartAndObserveDifferentFuturesAcrossFiles() {
        Map<String, String> sources = Map.of("app/Requests.java", """
                package app;
                import java.util.concurrent.*;
                public class Requests {
                    @FeignClient public interface Remote { public CompletableFuture<Integer> fetch(int key); }
                    public static CompletableFuture<Integer> network(Remote remote, int key, boolean enabled) {
                        if (!enabled) {
                            return CompletableFuture.completedFuture(0);
                        }
                        return remote.fetch(key).thenApply(value -> value);
                    }
                    public static CompletableFuture<Integer> start(int key) {
                        return CompletableFuture.supplyAsync(() -> key);
                    }
                }
                """, "app/Waiter.java", """
                package app;
                import java.util.concurrent.*;
                public class Waiter {
                    public static void consume(CompletableFuture<Integer> job, boolean wait) {
                        if (wait) {
                            job.join();
                        }
                    }
                    public static void relay(CompletableFuture<Integer> job, boolean wait) {
                        consume(job.copy(), wait);
                    }
                }
                """, "app/Worker.java", """
                package app;
                import java.util.concurrent.*;
                public class Worker {
                    public void execute(Requests.Remote remote, int[] ids, boolean enabled) {
                        for (int id : ids) {
                            CompletableFuture<Integer> a = Requests.network(remote, id, true);
                            CompletableFuture<Integer> b = Requests.network(remote, id, true);
                            CompletableFuture<Integer> c = Requests.network(remote, id, enabled);
                            Waiter.relay(a, false);
                            Waiter.relay(b, true);
                            Waiter.relay(c, !enabled);
                            Waiter.relay(Requests.start(id), false);
                            Waiter.relay(Requests.start(id), true);
                        }
                    }
                }
                """);
        assertThat(RuleTests.checkProject(new HttpCallInLoopRule(), sources))
                .extracting(issue -> issue.line()).containsExactly(7);
        assertThat(RuleTests.checkProject(new FutureGetInLoopRule(), sources))
                .extracting(issue -> issue.line()).containsExactly(13);
    }

    @Test
    public void aNameEndingInAsyncCannotOverrideTheReturnTypeOfAnEndpoint() {
        String source = """
                import java.util.concurrent.*;
                @FeignClient public interface Prices {
                    public String fetchAsync(int key);
                    public CompletionStage<String> lookup(int key);
                }
                public class Service {
                    public void load(Prices prices, int[] ids) {
                        for (int id : ids) {
                            prices.fetchAsync(id);
                            prices.lookup(id);
                            prices.lookup(id).toCompletableFuture().join();
                        }
                    }
                }
                """;
        assertThat(RuleTests.lines(new HttpCallInLoopRule(), source)).containsExactly(9, 11);
    }
}
