package ru.akvine.zond.rules;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import ru.akvine.zond.rules.concurrency.CompletableCancelInterruptionRule;
import ru.akvine.zond.rules.concurrency.FutureTimeoutDoesNotStopWorkRule;
import ru.akvine.zond.rules.concurrency.TimeoutWithoutCancelRule;
import ru.akvine.zond.rules.concurrency.WaitWithoutTimeoutRule;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

public class HedgedRequestPrecisionTest {
    private static final String HEADER = """
            import java.util.*;
            import java.util.concurrent.*;
            import static java.util.concurrent.CompletableFuture.*;
            class Dispatcher {
                public void run(ExecutorService pool, OrderRepository repo, String order,
                                CompletableFuture<Integer> pending) throws Exception {
            """;
    private final Rule waiting = new WaitWithoutTimeoutRule();
    private final Rule abandoned = new TimeoutWithoutCancelRule();
    private final Rule cancellation = new CompletableCancelInterruptionRule();
    private final Rule repeated = new FutureTimeoutDoesNotStopWorkRule();

    private String source(String body) {
        return HEADER + body + "\n    }\n}";
    }

    private void check(Rule rule, String body, boolean expected) {
        assertThat(RuleTests.lines(rule, source(body))).as("%s in %s", rule.code(), body)
                .hasSize(expected ? 1 : 0);
    }

    @Test
    public void actualJdkRaceNeedsOneCompletionEvenIfExceptional() {
        CompletableFuture<Integer> pending = new CompletableFuture<>();
        CompletableFuture<Integer> failed = CompletableFuture.failedFuture(new IllegalStateException());
        CompletableFuture<Object> none = CompletableFuture.anyOf();
        try {
            assertThat(none.isDone()).isFalse();
            assertThat(CompletableFuture.allOf().isDone()).isTrue();
            assertThat(CompletableFuture.allOf(failed, pending).isDone()).isFalse();
            CompletableFuture<Object> first = CompletableFuture.anyOf(pending, failed);
            assertThat(first.isCompletedExceptionally()).isTrue();
            assertThatThrownBy(first::join).isInstanceOf(CompletionException.class)
                    .hasCauseInstanceOf(IllegalStateException.class);
        } finally {
            pending.cancel(false);
            none.cancel(false);
        }
    }

    @Test
    public void cancellationDoesNotInterruptRunningSupplier() throws Exception {
        CountDownLatch started = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        AtomicBoolean interrupted = new AtomicBoolean();
        try (ExecutorService pool = Executors.newSingleThreadExecutor()) {
            CompletableFuture<Void> task = CompletableFuture.runAsync(() -> {
                started.countDown();
                try {
                    release.await();
                } catch (InterruptedException stopped) {
                    interrupted.set(true);
                    Thread.currentThread().interrupt();
                }
            }, pool);
            try {
                assertThat(started.await(5, TimeUnit.SECONDS)).isTrue();
                assertThat(task.cancel(true)).isTrue();
                assertThat(task.isCancelled()).isTrue();
            } finally {
                release.countDown();
            }
        }
        assertThat(interrupted.get()).isFalse();
    }

    @ParameterizedTest
    @ValueSource(strings = {".join();", ".get();"})
    public void emptyRaceAndCompletedGroupsHaveDifferentOutcomes(String terminal) {
        check(waiting, "CompletableFuture.allOf()" + terminal, false);
        check(waiting, "CompletableFuture.anyOf()" + terminal, true);
        check(waiting, "anyOf(new CompletableFuture<?>[0])" + terminal, true);
        check(waiting, "anyOf(pending, completedFuture(1))" + terminal, false);
        check(waiting, "allOf(pending, completedFuture(1))" + terminal, true);
        check(waiting, "anyOf(failedFuture(new IllegalStateException()), pending)" + terminal, false);
        check(waiting, "allOf(failedFuture(new IllegalStateException()), completedFuture(1))" + terminal, false);
        check(waiting, "CompletableFuture<?> job = CompletableFuture.anyOf(); job.orTimeout(3, TimeUnit.SECONDS); job" + terminal, false);
        String warning = RuleTests.check(waiting, source("anyOf()" + terminal)).getFirst().message();
        assertThat(warning).contains("нет участников");
    }

    @Test
    public void zeroLengthTemplateIsNotTheCollectionSize() {
        String list = "List<CompletableFuture<Integer>> items = new ArrayList<>();\n";
        String filled = list + "items.add(completedFuture(1));\n";
        String wait = "anyOf(items.toArray(new CompletableFuture[0])).join();";
        check(waiting, list + wait, true);
        check(waiting, filled + wait, false);
        check(waiting, filled + "items.clear();\n" + wait, true);
        check(waiting, filled + "if (order != null) { items.clear(); }\n" + wait, true);
        check(waiting, filled + "List<CompletableFuture<Integer>> view = items; view.clear();\n" + wait, true);
        check(waiting, "CompletableFuture<Integer> alias = pending; alias.complete(1); anyOf(pending).join();", false);
        check(waiting, "if (order != null) { pending.complete(1); } anyOf(pending).join();", true);
        String array = "CompletableFuture<?>[] tasks = {completedFuture(1)};";
        check(waiting, array + "anyOf(tasks).join();", false);
        check(waiting, array + "tasks[0] = pending; anyOf(tasks).join();", true);
    }

    private String launch(String handler) {
        return """
                CompletableFuture<String> first = CompletableFuture.supplyAsync(() -> repo.save(order), pool);
                Future<String> reply = first;
                try {
                    reply.get(1, TimeUnit.SECONDS);
                } catch (TimeoutException expired) {
                    %s
                }
                """.formatted(handler);
    }

    @Test
    public void cancellationBelongsToTheWaitedTaskAndCannotUndoItsSideEffects() {
        check(abandoned, launch("pending.cancel(true);"), true);
        check(abandoned, launch("System.identityHashCode(reply);"), true);
        check(abandoned, launch("if (false) { first.cancel(true); }"), true);
        check(abandoned, launch("first.cancel(true);"), false);
        check(abandoned, launch("pool.shutdownNow();"), false);
        check(abandoned, launch("onTimeout(first);"), false);
        check(cancellation, launch("first.cancel(true);"), true);
        check(cancellation, launch("reply.cancel(false);"), false);
        check(cancellation, launch("pending.cancel(true);"), false);
        check(cancellation, launch("reply.cancel(true);").replace("CompletableFuture.supplyAsync(() -> repo.save(order), pool)",
                "externalFuture()"), false);
        check(repeated, launch("first.cancel(true); repo.save(order);"), true);
        check(repeated, launch("String value = order; repo.save(value);"), true);
        check(repeated, launch("String value = \"other\"; repo.save(value);"), false);
        check(repeated, launch("if (false) { repo.save(order); }"), false);
        check(repeated, launch("repo.save(order);").replace("repo.save(order)", "repo.findById(order)"), false);
    }

    @Test
    public void correlatesOnlyMembersOfTheRace() {
        String race = """
                CompletableFuture<String> first = CompletableFuture.supplyAsync(() -> repo.load(order), pool);
                CompletableFuture<String> other = CompletableFuture.supplyAsync(() -> repo.load(order), pool);
                CompletableFuture<Object> winner = CompletableFuture.anyOf(first, pending);
                winner.join();
                first.cancel(true);
                """;
        check(cancellation, race, true);
        check(cancellation, race.replace("first.cancel", "other.cancel"), false);
        check(cancellation, race.replace("winner.join();", ""), false);
    }

    @Test
    public void oneProtectedCallerCannotSuppressTheUnprotectedPath() {
        String source = """
                import java.util.concurrent.*;
                class Reports {
                    private void await(Future<Integer> work) throws Exception {
                        try { work.get(1, TimeUnit.SECONDS); }
                        catch (TimeoutException timeout) { throw timeout; }
                    }
                    public void protectedPath(Future<Integer> task) throws Exception {
                        try { await(task); } catch (Exception ex) { task.cancel(true); throw ex; }
                    }
                    public void second(Future<Integer> task, Future<Integer> other) throws Exception {
                        try { await(task); } catch (Exception ex) { other.cancel(true); throw ex; }
                    }
                }
                """;
        assertThat(RuleTests.lines(abandoned, source)).hasSize(1);
        assertThat(RuleTests.lines(abandoned, source.replace("other.cancel", "task.cancel"))).isEmpty();
    }


    @Test
    public void loserMayStillSucceedAfterNullWinner() {
        CompletableFuture<String> first = CompletableFuture.failedFuture(new IllegalStateException());
        CompletableFuture<String> backup = new CompletableFuture<>();
        CompletableFuture<Object> winner = CompletableFuture.anyOf(first.exceptionally(error -> null), backup);
        assertThat(winner.join()).isNull();
        assertThat(backup.complete("ok")).isTrue();
        assertThat(backup.join()).isEqualTo("ok");
        assertThat(winner.join()).isNull();
    }

    @ParameterizedTest
    @ValueSource(strings = {"jobs.forEach(task -> task.cancel(true));",
            "for (CompletableFuture<String> task : jobs) { task.cancel(true); }"})
    public void raceAcrossReplicaListRequiresSuccessCheck(String cancel) {
        Rule winner = new ru.akvine.zond.rules.concurrency.AnyOfNullWinnerRule();
        String body = """
                List<CompletableFuture<String>> jobs = List.of("west", "east").stream()
                    .map(host -> CompletableFuture.supplyAsync(() -> {
                        try { return repo.find(host); }
                        catch (RuntimeException error) { return null; }
                    }, pool)).toList();
                CompletableFuture<Object> first = CompletableFuture.anyOf(jobs.toArray(new CompletableFuture[0]));
                String value = (String) first.get();
                """ + cancel;
        check(winner, body, true);
        check(cancellation, body, true);
        check(winner, body.replace(cancel, "if (value == null) { return; }\n" + cancel), false);
        check(winner, body.replace("return null;", "throw error;"), false);
        check(winner, body.replace(cancel, "pending.cancel(true);"), false);
        check(winner, body.replace("\"west\", \"east\"", "\"west\""), false);
        check(winner, body.replace("anyOf", "allOf"), false);
    }

    @Test
    public void cancellationInHelperOnlyAppliesToTheArgumentThatTimedOut() {
        String code = source(launch("abandon(first);"));
        code = code.substring(0, code.length() - 1) + "private void abandon(Future<?> job) { job.cancel(true); } }";
        assertThat(RuleTests.lines(cancellation, code)).hasSize(1);
        assertThat(RuleTests.lines(cancellation, code.replace("abandon(first);", "abandon(pending);"))).isEmpty();
    }
}
