package ru.akvine.zond.rules;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import ru.akvine.zond.rules.concurrency.AsyncSelfInvocationRule;
import ru.akvine.zond.rules.logical.CacheableSelfInvocationRule;
import ru.akvine.zond.rules.logical.RetryableSelfInvocationRule;
import ru.akvine.zond.rules.logical.TransactionalSelfInvocationRule;

import static org.assertj.core.api.Assertions.assertThat;

public class ProxyReferencePrecisionTest {
    private static final String ACTION = """
            class Entry {
                @Transactional public void save() {}
                @Transactional public int save(int id) { return id; }
                public Entry proxy;
                public void run() {
                    ACTION
                }
            }
            """;
    private static final TransactionalSelfInvocationRule RULE = new TransactionalSelfInvocationRule();

    @ParameterizedTest
    @ValueSource(strings = {
            "Runnable task = this::save; task.run();",
            "Entry me = this; Runnable task = me::save; Runnable job = task; job.run();",
            "List.of(1).forEach(this::save);",
            "Stream.of(1).map(this::save).toList();",
            "Optional.of(1).ifPresent(this::save);",
            "CompletableFuture.runAsync(this::save);",
            "Thread worker = new Thread(this::save); worker.start();"
    })
    public void reportsActualInvocationOfTheBoundMethod(String action) {
        assertThat(RuleTests.lines(RULE, ACTION.replace("ACTION", action))).containsExactly(6);
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "Runnable task = this::save;",
            "Runnable task = proxy::save; task.run();",
            "Stream.of(1).map(this::save);",
            "Optional.empty().ifPresent(this::save);",
            "List.of(1).forEach(proxy::save);",
            "if (false) { List.of(1).forEach(this::save); }",
            "Thread worker = new Thread(this::save);",
            "Runnable task = this::save; task = proxy::save; task.run();"
    })
    public void declarationOrInactiveCallbackIsNotAnInvocation(String action) {
        assertThat(RuleTests.lines(RULE, ACTION.replace("ACTION", action))).isEmpty();
    }

    @Test
    public void propagationBelongsToTheCallSite() {
        String body = """
                class Entry {
                    @Transactional public void save() {}
                    @Transactional public void run() {
                        Runnable task = this::save;
                        task.run();
                        CompletableFuture.runAsync(task);
                        new Thread(this::save).start();
                        CompletableFuture.runAsync(this::helper);
                    }
                    private void helper() { save(); }
                }
                """;
        assertThat(RuleTests.lines(RULE, body)).containsExactly(6, 7, 10);
    }

    @Test
    public void transactionTemplateUsesTheModeAtExecution() {
        String body = """
                class Entry {
                    @Transactional public void save(TransactionStatus status) {}
                    public void run(TransactionTemplate tx) {
                        tx.executeWithoutResult(this::save);
                        tx.setPropagationBehavior(4);
                        tx.executeWithoutResult(this::save);
                    }
                }
                """;
        assertThat(RuleTests.lines(RULE, body)).containsExactly(6);
    }

    @Test
    public void adviceIsSharedByProxyRules() {
        String body = ACTION.replace("ACTION", "List.of(1).forEach(this::save);");
        assertThat(RuleTests.lines(new AsyncSelfInvocationRule(), body.replace("Transactional", "Async")))
                .containsExactly(6);
        assertThat(RuleTests.lines(new CacheableSelfInvocationRule(), body.replace("Transactional", "Cacheable")))
                .containsExactly(6);
        assertThat(RuleTests.lines(new RetryableSelfInvocationRule(), body.replace("Transactional", "Retryable")))
                .containsExactly(6);
    }
}
