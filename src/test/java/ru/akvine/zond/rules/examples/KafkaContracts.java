package ru.akvine.zond.rules.examples;

import static ru.akvine.zond.rules.examples.RuleExample.change;
import static ru.akvine.zond.rules.examples.RuleExample.file;

import java.util.List;
import java.util.Map;

public final class KafkaContracts {
    private KafkaContracts() {
    }

    public static List<RuleExample> cases() {
        return List.of(
                change(752, """
                        import java.util.Properties;
                        import org.apache.kafka.clients.producer.KafkaProducer;
                        import org.apache.kafka.clients.producer.ProducerConfig;
                        class Sender {
                            public KafkaProducer<String, String> client() {
                                Properties p = new Properties();
                                p.setProperty(ProducerConfig.ENABLE_IDEMPOTENCE_CONFIG, "true");
                                p.setProperty(ProducerConfig.ACKS_CONFIG, "1");
                                return new KafkaProducer<>(p);
                            }
                        }
                        """,
                        "ACKS_CONFIG, \"1\"", "ACKS_CONFIG, \"all\""),
                file(753,
                        "src/main/resources/application.properties",
                        """
                        spring.kafka.producer.properties.request.timeout.ms=2000
                        spring.kafka.producer.properties.linger.ms=40
                        spring.kafka.producer.properties.delivery.timeout.ms=2039
                        """,
                        """
                        spring.kafka.producer.properties.request.timeout.ms=2000
                        spring.kafka.producer.properties.linger.ms=40
                        spring.kafka.producer.properties.delivery.timeout.ms=2040
                        """),
                file(754,
                        "src/main/resources/application.yml",
                        """
                        spring:
                          kafka:
                            producer:
                              retries: 5
                              properties:
                                "[enable.idempotence]": false
                                "[max.in.flight.requests.per.connection]": 2
                        """,
                        """
                        spring:
                          kafka:
                            producer:
                              retries: 5
                              properties:
                                "[enable.idempotence]": false
                                "[max.in.flight.requests.per.connection]": 1
                        """),
                file(755,
                        "src/main/resources/application.properties",
                        """
                        spring.kafka.consumer.properties.session.timeout.ms=3000
                        spring.kafka.consumer.heartbeat-interval=3s
                        """,
                        """
                        spring.kafka.consumer.properties.session.timeout.ms=3000
                        spring.kafka.consumer.heartbeat-interval=2s
                        """),
                file(756,
                        "src/main/resources/application.properties",
                        """
                        spring.kafka.consumer.enable-auto-commit=true
                        spring.kafka.listener.ack-mode=manual-immediate
                        """,
                        """
                        spring.kafka.consumer.enable-auto-commit=false
                        spring.kafka.listener.ack-mode=manual-immediate
                        """),
                file(757,
                        "src/main/resources/application.properties",
                        """
                        spring.kafka.consumer.properties.group.protocol=consumer
                        spring.kafka.consumer.properties.heartbeat.interval.ms=2500
                        """,
                        """
                        spring.kafka.consumer.properties.group.protocol=classic
                        spring.kafka.consumer.properties.heartbeat.interval.ms=2500
                        """),
                change(758, """
                        import org.springframework.kafka.annotation.KafkaListener;
                        class Handler {
                            @KafkaListener(topics="stock", properties="group.id=warehouse")
                            public void read(String data) { consume(data); }
                        }
                        """,
                        "properties=\"group.id=warehouse\"", "groupId=\"warehouse\""),
                file(759,
                        "deploy/stock.yaml",
                        """
                        apiVersion: kafka.strimzi.io/v1beta2
                        kind: KafkaTopic
                        metadata:
                          name: stock
                        spec:
                          partitions: 6
                          replicas: 2
                          config:
                            min.insync.replicas: 3
                        """,
                        """
                        apiVersion: kafka.strimzi.io/v1beta2
                        kind: KafkaTopic
                        metadata:
                          name: stock
                        spec:
                          partitions: 6
                          replicas: 2
                          config:
                            min.insync.replicas: 2
                        """),
                change(760, """
                        import java.util.Map;
                        import org.apache.kafka.clients.consumer.*;
                        import org.apache.kafka.common.TopicPartition;
                        class Worker {
                            public void receive(Consumer<String,String> consumer, ConsumerRecord<String,String> event) {
                                process(event.value());
                                TopicPartition key = new TopicPartition(event.topic(), event.partition());
                                consumer.commitSync(Map.of(key, new OffsetAndMetadata(event.offset())));
                            }
                        }
                        """,
                        "Metadata(event.offset())", "Metadata(event.offset() + 1)"),
                change(761, """
                        import org.springframework.kafka.core.KafkaTemplate;
                        import org.springframework.kafka.annotation.KafkaListener;
                        class Warehouse {
                            KafkaTemplate<String, String> client;
                            public void publish(String id) {
                                client.executeInTransaction(ops -> ops.send("events", id));
                            }
                            @KafkaListener(topics="events", properties="isolation.level=read_uncommitted")
                            public void handle(String value) { store(value); }
                        }
                        """,
                        "read_uncommitted", "read_committed"),
                new RuleExample(762,
                        Map.of("src/main/resources/application.properties", "spring.kafka.producer.transaction-id-prefix=worker-", "deploy/worker.yml", """
                        apiVersion: apps/v1
                        kind: Deployment
                        metadata:
                          name: worker
                        spec:
                          replicas: 3
                          template:
                            spec:
                              containers:
                                - name: worker
                                  image: example/worker:1.0
                        """),
                        Map.of("src/main/resources/application.properties", "spring.kafka.producer.transaction-id-prefix=worker-${HOSTNAME}-", "deploy/worker.yml", """
                        apiVersion: apps/v1
                        kind: Deployment
                        metadata:
                          name: worker
                        spec:
                          replicas: 3
                          template:
                            spec:
                              containers:
                                - name: worker
                                  image: example/worker:1.0
                        """)));
    }
}
