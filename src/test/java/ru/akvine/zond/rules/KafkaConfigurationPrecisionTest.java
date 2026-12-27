package ru.akvine.zond.rules;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.logical.IncompatibleProducerIdempotenceRule;
import ru.akvine.zond.rules.logical.KafkaAckModeConflictRule;
import ru.akvine.zond.rules.logical.KafkaConsumerProtocolConflictRule;
import ru.akvine.zond.rules.logical.KafkaDeliveryTimeoutRule;
import ru.akvine.zond.rules.logical.KafkaHeartbeatTimeoutRule;
import ru.akvine.zond.rules.logical.KafkaRetryReorderingRule;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static ru.akvine.zond.rules.EnterpriseSamples.sample;

public class KafkaConfigurationPrecisionTest {
    private static final String CONFIG = "@@application.properties\n";
    private static final String PREFIX = "spring.kafka.producer.";
    private static final String CONSUMER = "spring.kafka.consumer.properties.";
    private final IncompatibleProducerIdempotenceRule conflicts = new IncompatibleProducerIdempotenceRule();

    @ParameterizedTest
    @CsvSource({"acks,0,all", "acks,1,-1", "retries,0,1", "properties.max.in.flight.requests.per.connection,6,5"})
    public void enforcesContractsForExplicitIdempotenceAndTransactions(String parameter, String unsafe, String safe) {
        for (String request : List.of("properties.enable.idempotence=true", "transaction-id-prefix=warehouse-",
                "properties[transactional.id]=w1")) {
            assertThat(producer(conflicts, request + "\n" + parameter + "=" + unsafe))
                    .extracting(Violation::line).containsExactly(2);
            assertThat(producer(conflicts, request + "\n" + parameter + "=" + safe)).isEmpty();
        }
        assertThat(producer(conflicts, parameter + "=" + unsafe)).isEmpty();
        assertThat(producer(conflicts, "properties.enable.idempotence=false\n" + parameter + "=" + unsafe)).isEmpty();
    }

    @Test
    public void transactionalClientCannotDisableIdempotence() {
        String prefix = "properties.[transactional.id]=warehouse\nproperties.enable.idempotence=";
        assertThat(producer(conflicts, prefix + "false")).extracting(Violation::line).containsExactly(2);
        assertThat(producer(conflicts, prefix + "true")).isEmpty();
        assertThat(producer(conflicts, prefix + "${ENABLE_IDEMPOTENCE}")).isEmpty();
    }

    @Test
    public void producerMapOverridesTypedAndSharedSettingsEvenIfDeclaredEarlier() {
        String props = "spring.kafka.properties.acks=0\n" + PREFIX + "properties.[acks]=all\n"
                + PREFIX + "acks=1\nspring.kafka.properties.enable.idempotence=true";
        assertThat(conflicts.checkContext(sample(CONFIG + props))).isEmpty();
        assertThat(conflicts.checkContext(sample(CONFIG + props.replace("[acks]=all", "[acks]=1"))))
                .extracting(Violation::line).containsExactly(2);
        assertThat(conflicts.checkContext(sample(CONFIG + props.replace("[acks]=all", "[acks]=${ACKS}")))).isEmpty();
    }

    @Test
    public void valuesFromDifferentProfilesOrDirectoriesDoNotCreateSyntheticClients() {
        String common = "spring.kafka.properties.enable.idempotence=true";
        String alternate = "@@application-test2.properties\n" + PREFIX + "acks=1";
        assertThat(conflicts.checkContext(sample("@@application-dev.properties\n" + common + "\n" + alternate))).isEmpty();
        assertThat(conflicts.checkContext(sample("@@other/application.properties\n" + common + "\n" + alternate))).isEmpty();
        assertThat(conflicts.checkContext(sample(CONFIG + common + "\n" + alternate))).hasSize(1);
        assertThat(conflicts.checkContext(sample(CONFIG + PREFIX + "acks=1\n@@application-blue.properties\n"
                + common))).singleElement().satisfies(v -> assertThat(v.message()).contains("enable.idempotence"));
    }

    @ParameterizedTest
    @CsvSource({"100,3,102,103", "100,0,99,100", "30000,5,30000,30005", "80,20,10,101"})
    public void deliveryBudgetIncludesRequestAndLinger(long request, long linger, long bad, long good) {
        String props = "properties.[request.timeout.ms]=" + request + "\nproperties.linger.ms=" + linger
                + "\nproperties.delivery.timeout.ms=";
        KafkaDeliveryTimeoutRule rule = new KafkaDeliveryTimeoutRule();
        assertThat(producer(rule, props + bad)).extracting(Violation::line).containsExactly(3);
        assertThat(producer(rule, props + good)).isEmpty();
    }

    @Test
    public void unknownLingerDoesNotImplyTheDefaultFromAnySpecificKafkaRelease() {
        KafkaDeliveryTimeoutRule rule = new KafkaDeliveryTimeoutRule();
        String props = "properties.request.timeout.ms=30000\nproperties.delivery.timeout.ms=";
        assertThat(producer(rule, props + "29999")).hasSize(1);
        assertThat(producer(rule, props + "30000")).isEmpty();
        assertThat(producer(rule, props + "${DELIVERY}")).isEmpty();
        assertThat(producer(rule, props + "30000\nproperties.linger.ms=9223372036854775807")).hasSize(1);
    }

    @Test
    public void reorderingRequiresRetryAndPipeliningWithoutIdempotence() {
        KafkaRetryReorderingRule rule = new KafkaRetryReorderingRule();
        String props = "retries=2\nproperties.max.in.flight.requests.per.connection=3";
        String disabled = props + "\nproperties.enable.idempotence=false";
        assertThat(producer(rule, props)).isEmpty();
        assertThat(producer(rule, disabled)).hasSize(1);
        assertThat(producer(rule, props + "\nacks=1")).hasSize(1);
        assertThat(producer(rule, disabled.replace("false", "true"))).isEmpty();
        assertThat(producer(rule, disabled.replace("=3", "=1"))).isEmpty();
        assertThat(producer(rule, disabled.replace("=2", "=0"))).isEmpty();
        assertThat(producer(rule, disabled + "\ntransaction-id-prefix=stock-")).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(strings = {"manual", "manual-immediate", "MANUAL_IMMEDIATE"})
    public void rejectsAutoCommitOnlyWhenListenerExpectsManualAck(String mode) {
        String config = CONFIG + "spring.kafka.listener.ack-mode=" + mode + "\n"
                + "spring.kafka.consumer.enable-auto-commit=true";
        KafkaAckModeConflictRule rule = new KafkaAckModeConflictRule();
        assertThat(rule.checkContext(sample(config))).hasSize(1);
        assertThat(rule.checkContext(sample(config.replace("true", "false")))).isEmpty();
        assertThat(rule.checkContext(sample(config.replace(mode, "batch")))).isEmpty();
        assertThat(rule.checkContext(sample(config + "\n" + CONSUMER + "enable.auto.commit=false"))).isEmpty();
    }

    @Test
    public void rejectsRecordAckForBatchListener() {
        String config = CONFIG + "spring.kafka.listener.type=batch\nspring.kafka.listener.ack-mode=record";
        KafkaAckModeConflictRule rule = new KafkaAckModeConflictRule();
        assertThat(rule.checkContext(sample(config))).hasSize(1);
        assertThat(rule.checkContext(sample(config.replace("=batch", "=single")))).isEmpty();
    }

    @Test
    public void distinguishesConsumerProtocolFromClassicRebalancing() {
        KafkaHeartbeatTimeoutRule classic = new KafkaHeartbeatTimeoutRule();
        KafkaConsumerProtocolConflictRule modern = new KafkaConsumerProtocolConflictRule();
        String props = CONFIG + CONSUMER + "session.timeout.ms=3000\nspring.kafka.consumer.heartbeat-interval=3s\n"
                + CONSUMER + "group.protocol=";
        assertThat(classic.checkContext(sample(props + "classic"))).extracting(Violation::line).containsExactly(2);
        assertThat(classic.checkContext(sample(props.replace("3s", "2999ms") + "classic"))).isEmpty();
        assertThat(classic.checkContext(sample(props + "${PROTOCOL}"))).isEmpty();
        assertThat(classic.checkContext(sample(props + "consumer"))).isEmpty();
        assertThat(modern.checkContext(sample(props + "consumer"))).hasSize(2);
        assertThat(modern.checkContext(sample(props + "classic"))).isEmpty();
    }

    private List<Violation> producer(EnterpriseRule rule, String settings) {
        return rule.checkContext(sample(CONFIG + PREFIX + settings.replace("\n", "\n" + PREFIX)));
    }
}
