package ru.akvine.zond.rules.examples;

import static ru.akvine.zond.rules.examples.RuleExample.change;

import java.util.List;

public final class KafkaRecoveryExamples {
    private KafkaRecoveryExamples() {
    }

    public static List<RuleExample> cases() {
        return List.of(
                change(914, """
                        import org.springframework.kafka.listener.DefaultErrorHandler;
                        import org.springframework.util.backoff.FixedBackOff;
                        class Retry {
                            public DefaultErrorHandler configure() {
                                FixedBackOff schedule = new FixedBackOff(1000L, FixedBackOff.UNLIMITED_ATTEMPTS);
                                return new DefaultErrorHandler(schedule);
                            }
                        }
                        """,
                        "FixedBackOff.UNLIMITED_ATTEMPTS", "3L"),
                change(915, """
                        import org.apache.kafka.common.TopicPartition;
                        import org.springframework.kafka.core.KafkaOperations;
                        import org.springframework.kafka.listener.DeadLetterPublishingRecoverer;
                        class Channels {
                            public DeadLetterPublishingRecoverer route(KafkaOperations<Object, Object> output) {
                                return new DeadLetterPublishingRecoverer(output,
                                        (record, failure) -> new TopicPartition(record.topic(), record.partition()));
                            }
                        }
                        """,
                        "record.topic()", "record.topic() + \".DLT\""),
                change(916, """
                        import org.apache.kafka.common.TopicPartition;
                        import org.springframework.kafka.core.KafkaOperations;
                        import org.springframework.kafka.listener.DeadLetterPublishingRecoverer;
                        class Channels {
                            public DeadLetterPublishingRecoverer route(KafkaOperations<Object, Object> output) {
                                return new DeadLetterPublishingRecoverer(output,
                                        (record, failure) -> null);
                            }
                        }
                        """,
                        "null", "new TopicPartition(record.topic() + \".DLT\", record.partition())"));
    }
}
