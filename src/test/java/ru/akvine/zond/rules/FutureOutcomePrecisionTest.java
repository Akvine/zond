package ru.akvine.zond.rules;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.concurrency.FutureOutcomeMismatchRule;
import ru.akvine.zond.rules.concurrency.PrematureSubtaskResultRule;
import ru.akvine.zond.rules.concurrency.UncheckedSubtaskFailureRule;
import ru.akvine.zond.rules.concurrency.WaitWithoutTimeoutRule;

import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static ru.akvine.zond.rules.EnterpriseSamples.sample;

public class FutureOutcomePrecisionTest {
    private static final String METHOD = """
            import java.util.concurrent.*;
            class Dispatch {
                public void run(ExecutorService pool, CompletableFuture<Integer> other) throws Exception {
                    CompletableFuture<Integer> job = CompletableFuture.supplyAsync(() -> 1, pool);
                    %s
                }
            }
            """;
    private static final String STRUCTURED = """
            import java.util.concurrent.*;
            class Dispatch {
                public String run(Callable<String> loader) throws Exception {
                    try (StructuredTaskScope.ShutdownOnFailure group = new StructuredTaskScope.ShutdownOnFailure()) {
                        StructuredTaskScope.Subtask<String> task = group.fork(loader);
                        %s
                        return task.get();
                    }
                }
            }
            """;

    @Test
    public void completionIsNotSuccessEvenForANonBlockingRead() throws Exception {
        CompletableFuture<Integer> task = new CompletableFuture<>();
        assertThatThrownBy(task::resultNow).isInstanceOf(IllegalStateException.class);
        IllegalArgumentException problem = new IllegalArgumentException();
        task.completeExceptionally(problem);
        assertThat(task.isDone()).isTrue();
        assertThat(task.state()).isEqualTo(Future.State.FAILED);
        assertThat(task.exceptionNow()).isSameAs(problem);
        assertThatThrownBy(task::resultNow).isInstanceOf(IllegalStateException.class);
        CompletableFuture<Integer> second = CompletableFuture.completedFuture(2);
        assertThat(second.get(1, TimeUnit.SECONDS)).isEqualTo(2);
        assertThatThrownBy(second::exceptionNow).isInstanceOf(IllegalStateException.class);
    }

    @ParameterizedTest
    @ValueSource(strings = {"job.resultNow();", "job.exceptionNow();", "if (job.isDone()) { job.resultNow(); }",
            "if (job.state() == Future.State.FAILED) { job.resultNow(); }",
            "if (other.state() == Future.State.SUCCESS) { job.resultNow(); }",
            "if (job.state() == Future.State.SUCCESS) { job.exceptionNow(); }",
            "CompletableFuture.anyOf(job,other).thenApply(done -> job.resultNow());",
            "CompletableFuture.allOf(other).thenApply(done -> job.resultNow());",
            "CompletableFuture.allOf(job,other).handle((done, error) -> job.resultNow());",
            "CompletableFuture.anyOf(job,other).join(); job.resultNow();",
            "try { job.get(); } catch (Exception failed) { log(failed); } job.resultNow();"})
    public void aCompletionProofMustMatchTaskOutcomeAndPath(String body) {
        assertThat(ordinary(body)).hasSize(1);
    }

    @ParameterizedTest
    @ValueSource(strings = {"if (job.state() == Future.State.SUCCESS) { job.resultNow(); }",
            "if (Future.State.SUCCESS != job.state()) { return; } job.resultNow();",
            "if (job.state().equals(Future.State.FAILED)) { job.exceptionNow(); }",
            "if (job.isDone() && !job.isCompletedExceptionally()) { job.resultNow(); }",
            "CompletableFuture<Integer> alias = job; if (alias.state() == Future.State.SUCCESS) { job.resultNow(); }",
            "CompletableFuture.allOf(job,other).thenApply(done -> job.resultNow());",
            "CompletableFuture<Void> group = CompletableFuture.allOf(job,other); group.join(); job.resultNow();",
            "CompletableFuture.allOf(job,other).get(1, TimeUnit.SECONDS); job.resultNow();",
            "job.thenApply(done -> job.resultNow());", "job.join(); job.resultNow();",
            "try { job.resultNow(); } catch (IllegalStateException pending) { later(); }"})
    public void acceptsExplicitChecksAndSuccessfulContinuations(String body) {
        assertThat(ordinary(body)).isEmpty();
    }

    @Test
    public void guardedReadsOfFinishedTasksDoNotWaitAgain() {
        WaitWithoutTimeoutRule rule = new WaitWithoutTimeoutRule();
        String batch = "CompletableFuture.allOf(job, other).thenApply(ignored -> job.join());";
        assertThat(RuleTests.lines(rule, METHOD.formatted(batch))).isEmpty();
        assertThat(RuleTests.lines(rule, METHOD.formatted(batch.replace("allOf", "anyOf")))).hasSize(1);
        assertThat(RuleTests.lines(rule, METHOD.formatted("if(job.state() == Future.State.FAILED){ job.get(); }")))
                .isEmpty();
        assertThat(RuleTests.lines(rule, METHOD.formatted("if(job.state() == Future.State.RUNNING){ job.get(); }")))
                .hasSize(1);
    }

    @Test
    public void respectsUnrelatedFutureApis() {
        String body = "if (job.isDone()) { job.resultNow(); }";
        String code = METHOD.formatted(body).replace("import java.util.concurrent.*;", "import app.CompletableFuture;");
        assertThat(new FutureOutcomeMismatchRule().checkContext(sample(code))).isEmpty();
    }

    @Test
    public void joinAndFailurePropagationHaveSeparateContracts() {
        PrematureSubtaskResultRule premature = new PrematureSubtaskResultRule();
        UncheckedSubtaskFailureRule failed = new UncheckedSubtaskFailureRule();
        String notJoined = STRUCTURED.formatted("");
        assertThat(premature.checkContext(sample(notJoined))).hasSize(1);
        assertThat(failed.checkContext(sample(notJoined))).isEmpty();
        String joined = STRUCTURED.formatted("group.join();");
        assertThat(premature.checkContext(sample(joined))).isEmpty();
        assertThat(failed.checkContext(sample(joined))).hasSize(1);
        assertThat(premature.checkContext(sample(notJoined.replace("return task.get();",
                "if(task.state()==StructuredTaskScope.Subtask.State.SUCCESS){ return task.get(); } return null;"))))
                .hasSize(1);
        assertThat(premature.checkContext(sample(notJoined.replace("return task.get();",
                "return task.exception().getMessage();")))).hasSize(1);
        assertThat(failed.checkContext(sample(joined.replace("StructuredTaskScope.ShutdownOnFailure",
                "StructuredTaskScope").replace("new StructuredTaskScope()", "StructuredTaskScope.open()")))).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(strings = {"group.join().throwIfFailed();", "group.join(); group.throwIfFailed();",
            "group.join(); if (group.exception().isPresent()) { return null; }",
            "group.join(); if (task.state() != StructuredTaskScope.Subtask.State.SUCCESS) { return null; }"})
    public void structuredFailureCanBeHandledExplicitly(String guard) {
        assertThat(new UncheckedSubtaskFailureRule().checkContext(sample(STRUCTURED.formatted(guard)))).isEmpty();
    }

    private List<Violation> ordinary(String body) {
        return new FutureOutcomeMismatchRule().checkContext(sample(METHOD.formatted(body)));
    }
}
