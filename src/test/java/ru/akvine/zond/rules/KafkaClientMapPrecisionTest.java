package ru.akvine.zond.rules;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.logical.IncompatibleProducerIdempotenceRule;
import ru.akvine.zond.rules.logical.KafkaHeartbeatTimeoutRule;

import static org.assertj.core.api.Assertions.assertThat;
import static ru.akvine.zond.rules.EnterpriseSamples.sample;

public class KafkaClientMapPrecisionTest {
    private final IncompatibleProducerIdempotenceRule rule = new IncompatibleProducerIdempotenceRule();

    private static final String SETUP = """
            import java.util.*;
            import org.apache.kafka.clients.producer.KafkaProducer;
            import org.apache.kafka.clients.producer.ProducerConfig;
            class Client {
                public void open(boolean enabled, String acks) {
                    Map<String, Object> first = new HashMap<>();
                    Map<String, Object> second = new HashMap<>();
                    Map<String, Object> alias = first;
                    first.put(ProducerConfig.ENABLE_IDEMPOTENCE_CONFIG, true);
                    alias.put(ProducerConfig.ACKS_CONFIG, "1");
                    %s
                    new KafkaProducer<>(first);
                    first.put("acks", "all");
                }
            }
            """;

    @Test
    public void readsProducerAtTimeOfConstructionAndKeepsFactoriesSeparate() {
        assertThat(rule.checkContext(sample(SETUP.formatted("second.put(\"acks\", \"all\");"))))
                .extracting(Violation::line).containsExactly(10);
        assertThat(rule.checkContext(sample(SETUP.formatted("").replace("alias.put", "second.put")))).isEmpty();
        assertThat(rule.checkContext(sample(SETUP.formatted("").replace("<>(first)", "<>(second)")))).isEmpty();
        assertThat(rule.checkContext(sample(SETUP.formatted("").replace("org.apache.kafka.clients.producer.KafkaProducer",
                "com.custom.KafkaProducer")))).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(strings = {"first.put(\"acks\", \"all\");", "first.put(\"acks\", acks);", "alias.clear();",
            "if (enabled) { first.put(\"acks\", \"all\"); }", "first.remove(\"enable.idempotence\");",
            "configure(alias);", "alias.putAll(Map.of(\"acks\", \"-1\"));", "first = new HashMap<>();"})
    public void dropsObsoleteOrIndeterminateSettings(String operation) {
        assertThat(rule.checkContext(sample(SETUP.formatted(operation)))).isEmpty();
    }

    @Test
    public void followsExplicitKafkaConfigConstantsInAMapFactory() {
        String code = """
                import java.util.Map;
                import org.springframework.kafka.core.DefaultKafkaProducerFactory;
                import static org.apache.kafka.clients.producer.ProducerConfig.*;
                class Factory {
                    public Object create() {
                        return new DefaultKafkaProducerFactory<>(Map.ofEntries(
                                Map.entry(ENABLE_IDEMPOTENCE_CONFIG, true), Map.entry(RETRIES_CONFIG, 0)));
                    }
                }
                """;
        assertThat(rule.checkContext(sample(code))).hasSize(1);
        assertThat(rule.checkContext(sample(code.replace("CONFIG, 0", "CONFIG, 1")))).isEmpty();
    }

    @Test
    public void followsOneUnambiguousFactoryMethodAndIgnoresUnrelatedMaps() {
        String code = """
                import java.util.*;
                import org.apache.kafka.clients.producer.KafkaProducer;
                class Factory {
                    private Map<String, Object> settings() {
                        Map<String, Object> result = new LinkedHashMap<>();
                        result.put("transactional.id", "invoice");
                        result.put("max.in.flight.requests.per.connection", 6);
                        return result;
                    }
                    public Object create() { return new KafkaProducer<>(settings()); }
                }
                """;
        assertThat(rule.checkContext(sample(code))).hasSize(1);
        assertThat(rule.checkContext(sample(code.replace("new KafkaProducer<>(settings())", "settings()")))).isEmpty();
    }

    @Test
    public void privateFactoryWithSameNameOnAnotherClassIsUnrelated() {
        String code = """
                import java.util.Map;
                import org.apache.kafka.clients.producer.KafkaProducer;
                class Other {
                    private Map<String, Object> settings() {
                        return Map.of("enable.idempotence", true, "acks", "1");
                    }
                }
                class Factory {
                    private Map<String, Object> settings() { return Map.of("acks", "all"); }
                    public Object create() { return new KafkaProducer<>(settings()); }
                }
                """;
        assertThat(rule.checkContext(sample(code))).isEmpty();
    }

    @Test
    public void consumerSettingsOnlyApplyToConsumerFactories() {
        String code = """
                import java.util.Map;
                import org.apache.kafka.clients.consumer.KafkaConsumer;
                class Factory {
                    public Object create() {
                        return new KafkaConsumer<>(Map.of("heartbeat.interval.ms", 3000, "session.timeout.ms", 3000));
                    }
                }
                """;
        KafkaHeartbeatTimeoutRule timeout = new KafkaHeartbeatTimeoutRule();
        assertThat(timeout.checkContext(sample(code))).hasSize(1);
        assertThat(timeout.checkContext(sample(code.replace("KafkaConsumer", "KafkaProducer")))).isEmpty();
    }
}
