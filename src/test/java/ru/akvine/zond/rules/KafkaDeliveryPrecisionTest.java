package ru.akvine.zond.rules;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.concurrency.KafkaReplicaIdentityRule;
import ru.akvine.zond.rules.exceptions.KafkaSendResultIgnoredRule;
import ru.akvine.zond.rules.logical.KafkaCurrentRecordCommitRule;
import ru.akvine.zond.rules.logical.KafkaPartitionKeyMismatchRule;
import ru.akvine.zond.rules.logical.KafkaUncommittedListenerRule;

import static org.assertj.core.api.Assertions.assertThat;
import static ru.akvine.zond.rules.EnterpriseSamples.sample;

public class KafkaDeliveryPrecisionTest {
    private static final String COMMIT = """
            import org.apache.kafka.clients.consumer.*;
            import org.apache.kafka.clients.producer.KafkaProducer;
            import org.apache.kafka.common.TopicPartition;
            import java.util.*;
            class Process {
                public void receive(KafkaConsumer<String, String> consumer, KafkaProducer<String, String> producer,
                                    ConsumerRecord<String, String> event, ConsumerRecord<String, String> next) {
                    process(event.value());
                    TopicPartition key = new TopicPartition(event.topic(), event.partition());
                    long position = event.offset();
                    OffsetAndMetadata offset = new OffsetAndMetadata(position);
                    %s
                }
            }
            """;

    @ParameterizedTest
    @ValueSource(strings = {"consumer.commitSync(Map.of(key, offset));",
            "consumer.commitAsync(Collections.singletonMap(key, offset), null);",
            "producer.sendOffsetsToTransaction(Map.of(key, offset), consumer.groupMetadata());",
            "Map<TopicPartition, OffsetAndMetadata> m = new HashMap<>(); m.put(key, offset); consumer.commitSync(m);"})
    public void nextPositionMustBelongToTheProcessedRecord(String operation) {
        KafkaCurrentRecordCommitRule rule = new KafkaCurrentRecordCommitRule();
        String code = COMMIT.formatted(operation);
        assertThat(rule.checkContext(sample(code))).extracting(Violation::line).containsExactly(10);
        assertThat(rule.checkContext(sample(code.replace("event.offset()", "event.offset() + 1")))).isEmpty();
        assertThat(rule.checkContext(sample(code.replace("event.offset()", "next.offset()")))).isEmpty();
        assertThat(rule.checkContext(sample(code.replace("event.partition()", "next.partition()")))).isEmpty();
        assertThat(rule.checkContext(sample(code.replace("process(event.value());", "")))).isEmpty();
        assertThat(rule.checkContext(sample(code.replace("process(event.value());", "process(next.value());")))).isEmpty();
    }

    @Test
    public void avoidsReportingRetriesAndReplacedOffsets() {
        KafkaCurrentRecordCommitRule rule = new KafkaCurrentRecordCommitRule();
        String retry = COMMIT.formatted("try { write(); } catch (RuntimeException e) { "
                + "consumer.commitSync(Map.of(key, offset)); }");
        assertThat(rule.checkContext(sample(retry))).isEmpty();
        String update = COMMIT.formatted("Map<TopicPartition, OffsetAndMetadata> m = new HashMap<>(); "
                + "m.put(key, offset); m.put(key, new OffsetAndMetadata(position + 1)); consumer.commitSync(m);");
        assertThat(rule.checkContext(sample(update))).isEmpty();
        String foreign = COMMIT.formatted("consumer.commitSync(Map.of(key, offset));")
                .replace("import org.apache.kafka.clients.consumer.*;", "import other.KafkaConsumer;");
        assertThat(rule.checkContext(sample(foreign))).isEmpty();
    }

    @Test
    public void respectsProducerCallbacksAndConcreteListenersOnDifferentInstances() {
        String sender = """
                import org.springframework.kafka.core.KafkaTemplate;
                import org.apache.kafka.clients.producer.*;
                class Sender {
                    KafkaTemplate<String, String> left;
                    KafkaTemplate<String, String> right;
                    KafkaProducer<String, String> raw;
                    public void publish(ProducerRecord<String, String> item) {
                        left.setProducerListener(observer);
                        left.send("topic", item.value());
                        right.send("topic", item.value());
                        raw.send(item, (metadata, error) -> log(error));
                        raw.send(item);
                        raw.send(item, null);
                    }
                }
                """;
        KafkaSendResultIgnoredRule rule = new KafkaSendResultIgnoredRule();
        assertThat(RuleTests.lines(rule, sender)).containsExactly(10, 12, 13);
        assertThat(RuleTests.lines(rule, sender.replace("left.setProducerListener(observer);", "")))
                .containsExactly(9, 10, 12, 13);
        assertThat(RuleTests.lines(rule, sender.replace("left.setProducerListener(observer);",
                "if (enabled) { left.setProducerListener(observer); }"))).containsExactly(9, 10, 12, 13);
    }

    @Test
    public void plainProducerIsRecognizedOnlyInTheKafkaNamespace() {
        String code = """
                import org.apache.kafka.clients.producer.Producer;
                class Sender {
                    Producer<String, String> client;
                    public void publish(ProducerRecord item) { client.send(item); }
                }
                """;
        KafkaSendResultIgnoredRule rule = new KafkaSendResultIgnoredRule();
        assertThat(RuleTests.lines(rule, code)).hasSize(1);
        assertThat(RuleTests.lines(rule, code.replace("org.apache.kafka.clients.producer", "internal.bus"))).isEmpty();
        assertThat(RuleTests.lines(rule, code.replace("client.send(item);",
                "client.beginTransaction(); client.send(item); client.commitTransaction();"))).isEmpty();
    }

    @Test
    public void transactionOnOneTemplateDoesNotCoverAnotherSend() {
        String code = """
                class Sender {
                    KafkaTemplate left;
                    KafkaTemplate right;
                    public void publish(String id) {
                        left.executeInTransaction(ops -> {
                            right.send("stock", id);
                            return true;
                        });
                    }
                }
                """;
        assertThat(RuleTests.lines(new KafkaSendResultIgnoredRule(), code)).containsExactly(6);
    }

    @Test
    public void matchesProducerAndListenerOnTheSameTopicOnly() {
        String code = """
                import org.springframework.kafka.core.KafkaTemplate;
                import org.springframework.kafka.annotation.KafkaListener;
                class Inventory {
                    KafkaTemplate<String, String> template;
                    public void publish(String event) {
                        template.executeInTransaction(ops -> ops.send("events", event));
                    }
                    @KafkaListener(topics={"events", "archive"}, groupId="reader")
                    public void read(String data) { process(data); }
                }
                @@application.properties
                spring.kafka.consumer.isolation-level=read-uncommitted
                """;
        KafkaUncommittedListenerRule rule = new KafkaUncommittedListenerRule();
        assertThat(rule.checkContext(sample(code))).hasSize(1);
        assertThat(rule.checkContext(sample(code.replace("read-uncommitted", "read-committed")))).isEmpty();
        assertThat(rule.checkContext(sample(code.replace("ops.send(\"events\"", "ops.send(\"other\"")))).isEmpty();
        assertThat(rule.checkContext(sample(code.replace("groupId=", "properties=\"isolation.level=read_committed\", groupId="))))
                .isEmpty();
        assertThat(rule.checkContext(sample(code.replace("template.executeInTransaction(ops -> ops.send(\"events\", event))",
                "template.send(\"events\", event)")))).isEmpty();
    }

    @Test
    public void duplicateIdentityNeedsMultipleInstancesAndNoDeploymentOverride() {
        String code = """
                @@application.properties
                spring.kafka.producer.transaction-id-prefix=warehouse-
                spring.kafka.consumer.group-id=stock
                spring.kafka.consumer.properties.[group.instance.id]=fixed
                @@deploy/app.yml
                apiVersion: apps/v1
                kind: Deployment
                metadata:
                  name: warehouse
                spec:
                  replicas: 3
                  template:
                    spec:
                      containers:
                        - name: main
                          image: example/warehouse:1
                """;
        KafkaReplicaIdentityRule rule = new KafkaReplicaIdentityRule();
        assertThat(rule.checkContext(sample(code))).extracting(Violation::line).containsExactlyInAnyOrder(1, 3);
        assertThat(rule.checkContext(sample(code.replace("replicas: 3", "replicas: 1")))).isEmpty();
        assertThat(rule.checkContext(sample(code.replace("=warehouse-", "=warehouse-${POD}-")
                .replace("=fixed", "=${HOSTNAME}")))).isEmpty();
        assertThat(rule.checkContext(sample(code + "          envFrom: []"))).isEmpty();
        assertThat(rule.checkContext(sample(code + "          env:\n"
                + "            - name: SPRING_KAFKA_PRODUCER_TRANSACTION_ID_PREFIX\n"
                + "              value: \"$(HOSTNAME)-\""))).extracting(Violation::line).containsExactly(3);
    }

    @Test
    public void comparesStableEventsAndActualPartitionKeys() {
        String code = """
                class Sender {
                    static final String TOPIC = "orders";
                    KafkaTemplate kafka;
                    public void publish(Order o, Order other) {
                        String id = o.id();
                        Order event = o;
                        kafka.send(TOPIC, id, event);
                        kafka.send("orders", o.customer(), o);
                    }
                }
                """;
        KafkaPartitionKeyMismatchRule rule = new KafkaPartitionKeyMismatchRule();
        assertThat(rule.checkContext(sample(code))).hasSize(1);
        assertThat(rule.checkContext(sample(code.replace("o.customer()", "o.id()")))).isEmpty();
        assertThat(rule.checkContext(sample(code.replace("Order event = o", "Order event = other")))).isEmpty();
        assertThat(rule.checkContext(sample(code.replace("kafka.send(\"orders\"", "o = other; kafka.send(\"orders\""))))
                .isEmpty();
        assertThat(rule.checkContext(sample(code.replace("kafka.send(TOPIC", "if (ok) { kafka.send(TOPIC")
                .replace("event);", "event); } else {").replace("o.customer(), o);", "o.customer(), o); }")))).isEmpty();
    }

    @Test
    public void understandsProducerRecordsAndDoesNotCompareExplicitPartitions() {
        String code = """
                class Sender {
                    KafkaProducer producer;
                    public void publish(Order o) {
                        producer.send(new ProducerRecord<>("orders", "first", o));
                        producer.send(new ProducerRecord<>("orders", "second", o));
                    }
                }
                """;
        KafkaPartitionKeyMismatchRule rule = new KafkaPartitionKeyMismatchRule();
        assertThat(rule.checkContext(sample(code))).hasSize(1);
        assertThat(rule.checkContext(sample(code.replace("\"orders\",", "\"orders\", 0,")))).isEmpty();
        assertThat(rule.checkContext(sample(code.replace("\"second\"", "\"first\"")))).isEmpty();
    }
}
