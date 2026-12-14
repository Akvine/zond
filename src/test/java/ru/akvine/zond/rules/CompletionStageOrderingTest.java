package ru.akvine.zond.rules;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;
import ru.akvine.zond.rules.concurrency.SplitAtomicUpdateRule;
import ru.akvine.zond.rules.concurrency.UnorderedSharedAccessRule;

public class CompletionStageOrderingTest {
    private final Rule race = new UnorderedSharedAccessRule();
    private final Rule split = new SplitAtomicUpdateRule();

    @Test
    public void waitingForBothOrdersBothInputsButWaitingForEitherDoesNot() {
        String source = """
                class Work {
                    int left, right;
                    void run() {
                        CompletableFuture<Void> a = CompletableFuture.runAsync(() -> left = 1);
                        CompletableFuture<Void> b = CompletableFuture.runAsync(() -> right = 2);
                        a.runAfterBoth(b, () -> {
                            consume(left);
                            consume(right);
                        }).join();
                        consume(left);
                        consume(right);
                    }
                }
                """;
        assertThat(RuleTests.lines(race, source)).isEmpty();
        assertThat(RuleTests.lines(race, source.replace("runAfterBoth", "runAfterEither"))).containsExactlyInAnyOrder(7, 8);
        assertThat(RuleTests.lines(race, source.replace(".join()", ""))).containsExactlyInAnyOrder(10, 11);
    }

    @Test
    public void secondInlineStageAndActionAreSeparateOperations() {
        String source = """
                class Work {
                    int state, result;
                    void run(ExecutorService pool) {
                        CompletableFuture.supplyAsync(() -> 1)
                                .thenCombineAsync(CompletableFuture.supplyAsync(() -> { state = 2; return 2; }),
                                        (a, b) -> { result = state + a + b; return result; }, pool).join();
                        consume(result);
                    }
                }
                """;
        assertThat(RuleTests.lines(race, source)).isEmpty();
        assertThat(RuleTests.lines(race, source.replace(".join()", ""))).containsExactly(7);
    }

    @Test
    public void callbacksShareAnExecutorButNotNecessarilyAThread() {
        String source = """
                class Work {
                    int count;
                    void run() {
                        ExecutorService pool = Executors.newFixedThreadPool(2);
                        CompletableFuture<Void> a = CompletableFuture.runAsync(() -> {});
                        CompletableFuture<Void> b = CompletableFuture.runAsync(() -> {});
                        a.thenAcceptBothAsync(b, (x, y) -> count++, pool);
                        a.thenAcceptBothAsync(b, (x, y) -> count++, pool);
                    }
                }
                """;
        assertThat(RuleTests.lines(split, source)).containsExactly(8);
        assertThat(RuleTests.lines(split, source.replace("newFixedThreadPool(2)", "newSingleThreadExecutor()")))
                .isEmpty();
    }

    @Test
    public void completionHandlerHasItsOwnCompletion() {
        String source = """
                class Work {
                    int state;
                    void run() {
                        CompletableFuture<Void> input = CompletableFuture.runAsync(() -> {});
                        CompletableFuture<Void> done = input.whenCompleteAsync((value, error) -> state = 1);
                        done.join();
                        consume(state);
                    }
                }
                """;
        assertThat(RuleTests.lines(race, source)).isEmpty();
        assertThat(RuleTests.lines(race, source.replace("done.join()", "input.join()"))).containsExactly(7);
    }

    @Test
    public void anyOfOrdersOnlyTheSinglePossibleWinner() {
        String source = """
                class Work {
                    int state;
                    void run() {
                        CompletableFuture<Void> a = CompletableFuture.runAsync(() -> state = 1);
                        CompletableFuture<Void> b = CompletableFuture.runAsync(() -> {});
                        CompletableFuture.anyOf(a, b).join();
                        consume(state);
                    }
                }
                """;
        assertThat(RuleTests.lines(race, source)).containsExactly(7);
        assertThat(RuleTests.lines(race, source.replace("anyOf(a, b)", "anyOf(a)"))).isEmpty();
        assertThat(RuleTests.lines(race, source.replace("anyOf(a, b)", "anyOf(a, a)"))).isEmpty();
    }

    @Test
    public void composedBlockWaitsOnlyForTheReturnedStage() {
        String source = """
                class Work {
                    int state;
                    void run() {
                        CompletableFuture.supplyAsync(() -> 1).thenCompose(i -> {
                            CompletableFuture<Void> nested = CompletableFuture.runAsync(() -> state = i);
                            return nested;
                        }).join();
                        consume(state);
                    }
                }
                """;
        assertThat(RuleTests.lines(race, source)).isEmpty();
        assertThat(RuleTests.lines(race, source.replace("return nested;", "return CompletableFuture.completedFuture(null);")))
                .containsExactly(8);
    }
}
