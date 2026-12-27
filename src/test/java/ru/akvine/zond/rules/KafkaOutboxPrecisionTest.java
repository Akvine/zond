package ru.akvine.zond.rules;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.concurrency.AckBeforeAsyncCompletionRule;
import ru.akvine.zond.rules.logical.OutboxWithoutPublishConfirmationRule;

import java.util.List;
import java.util.concurrent.CompletableFuture;

import static org.assertj.core.api.Assertions.assertThat;
import static ru.akvine.zond.rules.EnterpriseSamples.sample;

public class KafkaOutboxPrecisionTest {
    private static final String PUBLISH = """
            import java.util.concurrent.*;
            import org.springframework.kafka.core.KafkaTemplate;
            class Relay {
                KafkaTemplate<String, String> kafka;
                OutboxRepository outbox;
                public void publish(boolean flag) throws Exception {
                    CompletableFuture<?> other = CompletableFuture.completedFuture("unrelated");
                    CompletableFuture<?> f = kafka.send("news", "item");
                    %s
                }
            }
            """;

    @ParameterizedTest
    @ValueSource(strings = {
            "CompletableFuture.allOf(other, f).join();", "CompletableFuture.anyOf(f).join();",
            "f.whenComplete((message, error) -> log(error)).get();",
            "other.thenCombine(f, (a, b) -> b).get();", "f.thenApply(Object::toString).join();",
            "CompletableFuture<?> alias = f; alias.join();",
            "try { f.join(); } catch (CompletionException fail) { return; }",
            "try { f.join(); } catch (CompletionException fail) { throw fail; }",
            "try { f.join(); } catch (NullPointerException fail) { log(fail); }",
            "f.exceptionally(err -> { throw new CompletionException(err); }).join();",
            "f.exceptionallyCompose(err -> CompletableFuture.failedFuture(err)).join();",
            "f.get(1, TimeUnit.SECONDS);", "f.orTimeout(10, TimeUnit.SECONDS).join();"
    })
    public void completionOfThisSendIsRequiredToContinue(String operation) {
        assertThat(outbox(operation + " outbox.markPublished(id);")).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "CompletableFuture.anyOf(other, f).join();", "other.join();", "f.getNow(null);",
            "f.exceptionally(error -> null).join();", "f.handle((value, error) -> null).get();",
            "try { f.get(); } catch (Exception fail) { log(fail); }",
            "try { f.join(); } catch (CompletionException fail) { if (flag) { return; } }",
            "try { f.get(); } catch (InterruptedException | ExecutionException fail) { log(fail); }",
            "if (flag) { f.join(); }", "f.completeOnTimeout(null, 10, TimeUnit.MILLISECONDS).join();",
            "try { try { f.join(); } catch (CompletionException e) { throw e; } } catch (Exception e) { log(e); }"
    })
    public void failureCanReachPublishedStatus(String operation) {
        assertThat(outbox(operation + " outbox.markPublished(id);")).hasSize(1);
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "f.thenAccept(result -> outbox.markSent(id));",
            "f.whenComplete((value, err) -> { if (err == null) { outbox.markSent(id); } });",
            "f.handle((value, err) -> { if (err != null) { return null; } outbox.markSent(id); return value; });",
            "f.whenComplete((value, err) -> { if (value != null) { outbox.markSent(id); } });",
            "if (f.isDone() && !f.isCompletedExceptionally()) { outbox.markSent(id); }",
            "if (flag) { f.join(); outbox.deleteById(id); }",
            "try { f.get(); outbox.markSent(id); } catch (Exception error) { log(error); }",
            "other.whenComplete((value, err) -> outbox.markSent(otherId));",
            "outbox.setSent(false);", "outbox.setStatus(State.PENDING);"
    })
    public void confirmationOrUnrelatedCallbackDoesNotTrigger(String statement) {
        assertThat(outbox(statement)).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "f.whenComplete((value, err) -> outbox.markSent(id));",
            "f.whenComplete((value, err) -> { if (err == null || flag) { outbox.markSent(id); } });",
            "f.handle((value, err) -> { outbox.setStatus(State.PUBLISHED); return value; });",
            "f.exceptionally(err -> { outbox.markSent(id); return null; });",
            "f.exceptionally(err -> null).thenRun(() -> outbox.deleteById(id));",
            "f.whenComplete((value, err) -> { if (err != null) { outbox.markSent(id); } });",
            "if (!f.isCompletedExceptionally() && f.isDone()) { outbox.markSent(id); }",
            "if (f.isDone()) { outbox.markSent(id); }",
            "try { f.get(); } finally { outbox.markAsPublished(id); }",
            "try { f.get(); } catch (Exception fail) { outbox.markSent(id); }"
    })
    public void callbacksAndBranchesIncludingFailureAreNotSuccess(String statement) {
        assertThat(outbox(statement)).hasSize(1);
    }

    @Test
    public void anotherExplicitEventIsIndependent() {
        String code = """
                class Relay {
                    KafkaTemplate kafka;
                    OutboxRepository outbox;
                    public void publish(Event a, Event b) {
                        kafka.send("topic", a.payload());
                        kafka.send("topic", b.payload()).join();
                        outbox.markSent(b.id());
                    }
                }
                """;
        OutboxWithoutPublishConfirmationRule rule = new OutboxWithoutPublishConfirmationRule();
        assertThat(rule.checkContext(sample(code))).isEmpty();
        assertThat(rule.checkContext(sample(code.replace("b.id()", "a.id()")))).hasSize(1);
    }

    @Test
    public void completionCanFailBetweenTwoObservations() {
        CompletableFuture<String> receipt = new CompletableFuture<>();
        assertThat(receipt.getNow(null)).isNull();
        assertThat(receipt.isCompletedExceptionally()).isFalse();
        receipt.completeExceptionally(new IllegalArgumentException("offline"));
        assertThat(receipt.isDone()).isTrue();
        assertThat(receipt.isCompletedExceptionally()).isTrue();
    }

    @Test
    public void listenerCannotAcknowledgeARecoveredFailure() {
        String code = """
                class Worker {
                    @KafkaListener(topics="in")
                    public void read(Event event, Acknowledgment ack) {
                        CompletableFuture<Void> task = CompletableFuture.runAsync(() -> persist(event));
                        task.exceptionally(error -> null).join();
                        ack.acknowledge();
                    }
                }
                """;
        AckBeforeAsyncCompletionRule rule = new AckBeforeAsyncCompletionRule();
        assertThat(rule.checkContext(sample(code))).hasSize(1);
        assertThat(rule.checkContext(sample(code.replace("task.exceptionally(error -> null)", "task")))).isEmpty();
    }

    private List<Violation> outbox(String body) {
        return new OutboxWithoutPublishConfirmationRule().checkContext(sample(PUBLISH.formatted(body)));
    }
}
