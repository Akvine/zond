package ru.akvine.zond.rules;

import org.junit.jupiter.api.Test;
import ru.akvine.zond.rules.concurrency.AckBeforeAsyncCompletionRule;
import ru.akvine.zond.rules.concurrency.DistributedLockLeaseTooShortRule;
import ru.akvine.zond.rules.concurrency.KafkaOrderingViolationRule;
import ru.akvine.zond.rules.logical.KafkaPartitionKeyMismatchRule;
import ru.akvine.zond.rules.logical.MessageSchemaBreakingChangeRule;
import ru.akvine.zond.rules.logical.OutboxWithoutPublishConfirmationRule;
import ru.akvine.zond.rules.logical.RetryNonIdempotentOperationRule;
import ru.akvine.zond.rules.performance.ConsumerProcessingTimeoutRule;
import ru.akvine.zond.rules.performance.RetryMultiplicationRule;

import static ru.akvine.zond.rules.EnterpriseSamples.verify;

class EnterpriseMessagingRulesTest {
    @Test
    public void ackBeforeAsyncCompletion() {
        verify(new AckBeforeAsyncCompletionRule(), """
                class S { ExecutorService pool; @KafkaListener(topics="in") public void on(Payment p, Acknowledgment ack){ var f=pool.submit(() -> pay(p)); ack.acknowledge(); } }
                """, """
                class S { ExecutorService pool; @KafkaListener(topics="in") public void on(Payment p, Acknowledgment ack){ var f=pool.submit(() -> pay(p)); f.get(); ack.acknowledge(); } }
                """);
    }

    @Test
    public void retryNonIdempotentOperation() {
        verify(new RetryNonIdempotentOperationRule(), """
                class S { RestTemplate rest; @Retryable(maxAttempts=3) public void send(Order o){ rest.postForEntity(url,o,Order.class); } }
                """, """
                class S { RestTemplate rest; @Retryable(maxAttempts=1) public void send(Order o){ rest.postForEntity(url,o,Order.class); } }
                """);
    }

    @Test
    public void retryMultiplication() {
        verify(new RetryMultiplicationRule(), """
                class S { Client client; @Retryable(maxAttempts=3) public void run(){client.pay();} }
                class Client { @Retryable(maxAttempts=4) public void pay(){} }
                """, """
                class S { Client client; @Retryable(maxAttempts=3) public void run(){client.pay();} }
                class Client { @Retryable(maxAttempts=1) public void pay(){} }
                """);
    }

    @Test
    public void consumerProcessingTimeout() {
        verify(new ConsumerProcessingTimeoutRule(), """
                class S { @KafkaListener(topics="in") public void on(Payment p){ Thread.sleep(1000); } }
                @@application.properties
                spring.kafka.consumer.max-poll-records=50
                spring.kafka.consumer.properties.max.poll.interval.ms=30000
                """, """
                class S { @KafkaListener(topics="in") public void on(Payment p){ Thread.sleep(1000); } }
                @@application.properties
                spring.kafka.consumer.max-poll-records=10
                spring.kafka.consumer.properties.max.poll.interval.ms=30000
                """);
    }

    @Test
    public void kafkaOrderingViolation() {
        verify(new KafkaOrderingViolationRule(), """
                class S { ExecutorService pool; @KafkaListener(topics="in") public void on(Payment p, Acknowledgment ack){ pool.submit(() -> pay(p)); } }
                """, """
                class S { ExecutorService pool=Executors.newSingleThreadExecutor(); @KafkaListener(topics="in") public void on(Payment p, Acknowledgment ack){ pool.submit(() -> pay(p)); } }
                """);
    }

    @Test
    public void kafkaPartitionKeyMismatch() {
        verify(new KafkaPartitionKeyMismatchRule(), """
                class S { KafkaTemplate<String,Order> kafka; void publish(Order o){ kafka.send("orders", o.getId(), o); kafka.send("orders", o.getOtherId(), o); } }
                """, """
                class S { KafkaTemplate<String,Order> kafka; void publish(Order o){ kafka.send("orders", o.getId(), o); kafka.send("orders", o.getId(), o); } }
                """);
    }

    @Test
    public void outboxWithoutPublishConfirmation() {
        verify(new OutboxWithoutPublishConfirmationRule(), """
                class S { KafkaTemplate kafka; OutboxRepository outbox; void send(){ var f=kafka.send("orders",order); outbox.markSent(id); } }
                """, """
                class S { KafkaTemplate kafka; OutboxRepository outbox; void send(){ var f=kafka.send("orders",order); f.join(); outbox.markSent(id); } }
                """);
    }

    @Test
    public void distributedLockLeaseTooShort() {
        verify(new DistributedLockLeaseTooShortRule(), """
                class S { @SchedulerLock(name="a", lockAtMostFor="PT2S") void work(){ Thread.sleep(5000); } }
                """, """
                class S { @SchedulerLock(name="a", lockAtMostFor="PT6S") void work(){ Thread.sleep(5000); } }
                """);
    }

    @Test
    public void messageSchemaBreakingChange() {
        verify(new MessageSchemaBreakingChangeRule(), """
                record PaymentEventV1(String id, long amount) {}
                record PaymentEventV2(String id, String amount) {}
                """, """
                record PaymentEventV1(String id, long amount) {}
                record PaymentEventV2(String id, long amount) {}
                """);
    }
}
