package ru.akvine.zond.rules;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import ru.akvine.zond.rules.logical.KafkaRecoveryToSourceRule;
import ru.akvine.zond.rules.logical.MissingKafkaRecoveryDestinationRule;
import ru.akvine.zond.rules.logical.UnboundedKafkaErrorHandlerRule;

import static org.assertj.core.api.Assertions.assertThat;

public class KafkaRecoveryPrecisionTest {
    private static final String CONFIG = """
            import org.springframework.kafka.listener.*;
            import org.springframework.util.backoff.*;
            import org.apache.kafka.common.TopicPartition;
            import org.apache.kafka.clients.consumer.ConsumerRecord;
            import org.springframework.kafka.core.KafkaOperations;
            import java.util.function.BiFunction;

            class Policies {
                private final KafkaOperations<Object, Object> output;
                public Policies(KafkaOperations<Object, Object> output) {
                    this.output = output;
                }

                %s
            }
            """;
    private final Rule unbounded = new UnboundedKafkaErrorHandlerRule();
    private final Rule source = new KafkaRecoveryToSourceRule();
    private final Rule missing = new MissingKafkaRecoveryDestinationRule();

    private void check(Rule rule, String members, boolean expected) {
        assertThat(RuleTests.lines(rule, CONFIG.formatted(members))).as("%s in %s", rule.code(), members)
                .hasSize(expected ? 1 : 0);
    }

    @ParameterizedTest
    @ValueSource(strings = {"DefaultErrorHandler", "SeekToCurrentErrorHandler", "DefaultAfterRollbackProcessor"})
    public void recognizesUnlimitedAttemptsAndAvoidsUnrelatedPolicies(String handler) {
        String config = """
                public %s error() {
                    FixedBackOff selected = new FixedBackOff(300L, FixedBackOff.UNLIMITED_ATTEMPTS);
                    FixedBackOff other = new FixedBackOff(200L, 3L);
                    FixedBackOff active = selected;
                    return new %s((record, error) -> log(error), active);
                }
                """.formatted(handler, handler);
        check(unbounded, config, true);
        check(unbounded, config.replace("active = selected", "active = other"), false);
        check(unbounded, config.replace("return new", "active.setMaxAttempts(2L); return new"), false);
        check(unbounded, config.replace("return new", "other.setMaxAttempts(2L); return new"), true);
        check(unbounded, config.replace("return new", "active.setMaxAttempts(2L); selected.setMaxAttempts(Long.MAX_VALUE); return new"), true);
        check(unbounded, config.replace("FixedBackOff.UNLIMITED_ATTEMPTS", "0L"), false);
        check(unbounded, config.replace("FixedBackOff.UNLIMITED_ATTEMPTS", "getMaxRetries()"), false);
        check(unbounded, config.replace("return new", "if (enabled()) { active.setMaxAttempts(2L); } return new"), false);
    }

    @Test
    public void respectsExponentialTimeAndAttemptLimitsAndCustomSelection() {
        String config = """
                public DefaultErrorHandler error() {
                    ExponentialBackOff schedule = new ExponentialBackOff(500L, 2.0);
                    DefaultErrorHandler handler = new DefaultErrorHandler(schedule);
                    return handler;
                }
                """;
        check(unbounded, config, true);
        check(unbounded, config.replace("DefaultErrorHandler handler", "schedule.setMaxElapsedTime(5000L); DefaultErrorHandler handler"), false);
        check(unbounded, config.replace("DefaultErrorHandler handler", "schedule.setMaxAttempts(5); DefaultErrorHandler handler"), false);
        check(unbounded, config.replace("return handler;", "schedule.setMaxElapsedTime(1000L); return handler;"), false);
        check(unbounded, config.replace("return handler;", "handler.setBackOffFunction((r, e) -> limit(r)); return handler;"), false);
        check(unbounded, config.replace("ExponentialBackOff(500L, 2.0)", "ExponentialBackOffWithMaxRetries(3)"), false);
    }

    @Test
    public void handlesFactoriesAndExcludesLookalikes() {
        String config = """
                private static final long FOREVER = Long.MAX_VALUE;
                private BackOff delay() { return new FixedBackOff(1000L, FOREVER); }
                public DefaultErrorHandler handler() { return new DefaultErrorHandler(delay()); }
                """;
        check(unbounded, config, true);
        check(unbounded, config.replace("Long.MAX_VALUE", "5L"), false);
        check(unbounded, config.replace("new FixedBackOff", "new sample.FixedBackOff"), false);
        check(unbounded, config.replace("new DefaultErrorHandler", "new sample.DefaultErrorHandler"), false);
        check(unbounded, config.replace("return new FixedBackOff(1000L, FOREVER)", "return delay()"), false);
    }

    @Test
    public void changingOnlyPartitionDoesNotChangeTheInputTopic() {
        String config = """
                public DeadLetterPublishingRecoverer route() {
                    BiFunction<ConsumerRecord<?,?>, Exception, TopicPartition> move = (r, error) -> {
                        ConsumerRecord<?,?> original = r;
                        String topic = original.topic();
                        return new TopicPartition(topic, -1);
                    };
                    return new DeadLetterPublishingRecoverer(output, move);
                }
                """;
        check(source, config, true);
        check(source, config.replace("topic, -1", "topic, r.partition()"), true);
        check(source, config.replace("topic, -1", "topic + \".DLT\", -1"), false);
        check(source, config.replace("original.topic()", "lastFailure().topic()"), false);
        check(source, config.replace("return new TopicPartition", "if (discard(r)) { return null; } return new TopicPartition"), false);
        check(source, config.replace("new TopicPartition", "new sample.TopicPartition"), false);
        check(source, config.replace("new DeadLetterPublishingRecoverer", "new demo.DeadLetterPublishingRecoverer"), false);
    }

    @Test
    public void identifiesReturnValuesOfReferencedMethods() {
        String config = """
                private static TopicPartition lookup(ConsumerRecord<?,?> record, Exception failure) {
                    return new TopicPartition(record.topic(), 0);
                }
                public DeadLetterPublishingRecoverer route() {
                    return new DeadLetterPublishingRecoverer(output, Policies::lookup);
                }
                """;
        check(source, config, true);
        check(source, config.replace("Policies::lookup", "Unrelated::lookup"), false);
        check(source, config.replace("record.topic()", "record.topic().concat(\"-error\")"), false);
        check(missing, config.replace("new TopicPartition(record.topic(), 0)", "null"), true);
    }

    @Test
    public void onlyRejectsAlwaysMissingDestinations() {
        String config = """
                public DeadLetterPublishingRecoverer route() {
                    return new DeadLetterPublishingRecoverer(output, (r, e) -> null);
                }
                """;
        check(missing, config, true);
        check(missing, config.replace("-> null", "-> discard(e) ? null : new TopicPartition(\"errors\", 0)"), false);
        check(missing, config.replace("-> null", "-> discard(e) ? null : null"), true);
        check(missing, config.replace("-> null", "-> target(r)"), false);
        check(missing, config.replace(", (r, e) -> null", ""), false);
        check(source, config, false);
    }
}
