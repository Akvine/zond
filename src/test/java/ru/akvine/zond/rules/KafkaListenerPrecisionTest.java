package ru.akvine.zond.rules;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.logical.IgnoredKafkaListenerIdentityRule;
import ru.akvine.zond.rules.logical.KafkaAckModeConflictRule;
import ru.akvine.zond.rules.logical.KafkaHeartbeatTimeoutRule;
import ru.akvine.zond.rules.logical.KafkaMinimumReplicaConflictRule;
import ru.akvine.zond.rules.performance.ConsumerProcessingTimeoutRule;
import ru.akvine.zond.rules.performance.KafkaConcurrencyExceedsPartitionsRule;

import static org.assertj.core.api.Assertions.assertThat;
import static ru.akvine.zond.rules.EnterpriseSamples.sample;

public class KafkaListenerPrecisionTest {
    private static final String HANDLER = """
            import org.springframework.kafka.annotation.KafkaListener;
            import org.apache.kafka.clients.consumer.ConsumerConfig;
            class Events {
                @KafkaListener(topics="in", %s)
                public void receive(String payload) throws Exception { Thread.sleep(1000L); }
            }
            """;
    private static final String SETTINGS = """
            @@application.properties
            spring.kafka.consumer.max-poll-records=50
            spring.kafka.consumer.properties.[max.poll.interval.ms]=30000
            """;

    @ParameterizedTest
    @ValueSource(strings = {"group.id: warehouse", "group.id=warehouse", "client.id web"})
    public void identifiesIgnoredIdentifierAttributes(String option) {
        IgnoredKafkaListenerIdentityRule rule = new IgnoredKafkaListenerIdentityRule();
        String bad = HANDLER.formatted("properties=\"" + option + "\"");
        assertThat(rule.checkContext(sample(bad))).extracting(Violation::line).containsExactly(4);
        assertThat(rule.checkContext(sample(HANDLER.formatted("groupId=\"warehouse\", clientIdPrefix=\"web\""))))
                .isEmpty();
        assertThat(rule.checkContext(sample(bad.replace("org.springframework.kafka.annotation", "company.bus"))))
                .isEmpty();
    }

    @Test
    public void usesConstantsAndRejectsNeitherGroupInstanceIdNorUnknownPlaceholders() {
        IgnoredKafkaListenerIdentityRule rule = new IgnoredKafkaListenerIdentityRule();
        String args = "properties={ConsumerConfig.GROUP_ID_CONFIG + \"=warehouse\", \"group.instance.id=server\"}";
        assertThat(rule.checkContext(sample(HANDLER.formatted(args)))).hasSize(1);
        assertThat(rule.checkContext(sample(HANDLER.formatted("properties=\"${kafka.options}\"")))).isEmpty();
    }

    @Test
    public void annotationCanRaiseOrLowerTimeoutOrChangeNumberOfRecords() {
        ConsumerProcessingTimeoutRule rule = new ConsumerProcessingTimeoutRule();
        String annotation = "properties={\"max.poll.interval.ms:30000\", ConsumerConfig.MAX_POLL_RECORDS_CONFIG + \"=31\"}";
        assertThat(rule.checkContext(sample(HANDLER.formatted(annotation)))).hasSize(1);
        assertThat(rule.checkContext(sample(HANDLER.formatted(annotation.replace("=31", "=30"))))).isEmpty();
        assertThat(rule.checkContext(sample(HANDLER.formatted("properties=\"max.poll.records=4\"") + SETTINGS)))
                .isEmpty();
        assertThat(rule.checkContext(sample(HANDLER.formatted("properties=\"max.poll.interval.ms 51000\"") + SETTINGS)))
                .isEmpty();
        assertThat(rule.checkContext(sample(HANDLER.formatted("properties=\"max.poll.interval.ms=10000\"") + SETTINGS)))
                .hasSize(1);
    }

    @Test
    public void annotationOverridesBatchAndDoesNotAssumeAnUnknownFactoryUsesBootDefaults() {
        ConsumerProcessingTimeoutRule rule = new ConsumerProcessingTimeoutRule();
        assertThat(rule.checkContext(sample(HANDLER.formatted("batch=\"true\"") + SETTINGS))).isEmpty();
        assertThat(rule.checkContext(sample(HANDLER.formatted("batch=\"false\"") + SETTINGS
                + "spring.kafka.listener.type=batch"))).hasSize(1);
        assertThat(rule.checkContext(sample(HANDLER.formatted("containerFactory=\"auditFactory\"") + SETTINGS)))
                .isEmpty();
        assertThat(rule.checkContext(sample(HANDLER.formatted("properties=\"${listener.options}\"") + SETTINGS)))
                .isEmpty();
        assertThat(rule.checkContext(sample(HANDLER.formatted("batch=\"true\"") + SETTINGS.replace("30000", "900"))))
                .hasSize(1);
    }

    @Test
    public void annotationCanBreakAnOtherwiseValidConfiguration() {
        String code = HANDLER.formatted("properties={\"heartbeat.interval.ms=9000\", \"enable.auto.commit=true\"}")
                + SETTINGS + "spring.kafka.consumer.properties.session.timeout.ms=9000\n"
                + "spring.kafka.listener.ack-mode=manual";
        assertThat(new KafkaHeartbeatTimeoutRule().checkContext(sample(code)))
                .extracting(Violation::line).containsExactly(4);
        assertThat(new KafkaAckModeConflictRule().checkContext(sample(code)))
                .extracting(Violation::line).containsExactly(4);
    }

    @Test
    public void profileLimitsAreComparedWithinOneApplicationAndProfile() {
        ConsumerProcessingTimeoutRule rule = new ConsumerProcessingTimeoutRule();
        String code = HANDLER.formatted("groupId=\"reports\"") + """
                @@application-east.properties
                spring.kafka.consumer.max-poll-records=100
                spring.kafka.consumer.properties.max.poll.interval.ms=100000
                @@application-west.properties
                spring.kafka.consumer.max-poll-records=10
                spring.kafka.consumer.properties.max.poll.interval.ms=10000
                """;
        assertThat(rule.checkContext(sample(code))).isEmpty();
        assertThat(rule.checkContext(sample(code.replace("ms=10000\n", "ms=9999\n")))).hasSize(1);
    }

    @Test
    public void checksReplicaThresholdOnOneTopicAndHonorsLastAssignment() {
        KafkaMinimumReplicaConflictRule rule = new KafkaMinimumReplicaConflictRule();
        String code = """
                import org.springframework.kafka.config.TopicBuilder;
                import org.apache.kafka.common.config.TopicConfig;
                class Topics {
                    public Object create() {
                        return TopicBuilder.name("in").partitions(9).replicas(2)
                                .config(TopicConfig.MIN_IN_SYNC_REPLICAS_CONFIG, "3").build();
                    }
                }
                """;
        assertThat(rule.checkContext(sample(code))).extracting(Violation::line).containsExactly(6);
        assertThat(rule.checkContext(sample(code.replace(".build()", ".replicas(3).build()")))).isEmpty();
        assertThat(rule.checkContext(sample(code.replace(".build()", ".config(\"min.insync.replicas\", \"2\").build()"))))
                .isEmpty();
        assertThat(rule.checkContext(sample(code.replace(".replicas(2)", "")))).isEmpty();
        assertThat(rule.checkContext(sample(code.replace("org.springframework.kafka.config", "com.acme")))).isEmpty();
    }

    @Test
    public void recognizesKafkaAdminNewTopicWithExplicitPartitionAndReplicaCounts() {
        String code = """
                import org.apache.kafka.clients.admin.NewTopic;
                import java.util.Map;
                class Topics {
                    public NewTopic create() {
                        return new NewTopic("in", 3, (short) 1).configs(Map.of("min.insync.replicas", "2"));
                    }
                }
                """;
        KafkaMinimumReplicaConflictRule rule = new KafkaMinimumReplicaConflictRule();
        assertThat(rule.checkContext(sample(code))).hasSize(1);
        assertThat(rule.checkContext(sample(code.replace("(short) 1", "(short) 2")))).isEmpty();
        KafkaConcurrencyExceedsPartitionsRule parallel = new KafkaConcurrencyExceedsPartitionsRule();
        String listener = HANDLER.formatted("concurrency=\"4\"") + "@@Topics.java\n" + code;
        assertThat(parallel.checkContext(sample(listener))).hasSize(1);
        assertThat(parallel.checkContext(sample(listener.replace("concurrency=\"4\"", "concurrency=\"3\"")))).isEmpty();
    }

    @Test
    public void linksStrimziTopicNameToOneListenerAndRequiresKafkaApiGroup() {
        String code = HANDLER.formatted("concurrency=\"4\"") + """
                @@deploy/topics.yml
                apiVersion: kafka.strimzi.io/v1beta2
                kind: KafkaTopic
                metadata:
                  name: alias
                spec:
                  topicName: in
                  replicas: 1
                  partitions: 3
                  config:
                    min.insync.replicas: 2
                """;
        KafkaConcurrencyExceedsPartitionsRule parallel = new KafkaConcurrencyExceedsPartitionsRule();
        assertThat(parallel.checkContext(sample(code))).hasSize(1);
        assertThat(parallel.checkContext(sample(code.replace("topicName: in", "topicName: out")))).isEmpty();
        assertThat(parallel.checkContext(sample(code.replace("topics=\"in\"", "topics={\"in\", \"out\"}")))).isEmpty();
        KafkaMinimumReplicaConflictRule rule = new KafkaMinimumReplicaConflictRule();
        assertThat(rule.checkContext(sample(code))).extracting(Violation::line).containsExactly(10);
        assertThat(rule.checkContext(sample(code.replace("kafka.strimzi.io", "example.io")))).isEmpty();
    }
}
