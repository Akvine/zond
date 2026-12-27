package ru.akvine.zond.rules.concurrency;

import java.util.List;
import java.util.Locale;
import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.Confidence;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.enums.TextFileType;
import ru.akvine.zond.rules.EnterpriseRule;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.support.CapacityFacts;
import ru.akvine.zond.rules.support.Modules;
import ru.akvine.zond.rules.support.Review;
import ru.akvine.zond.rules.support.messaging.KafkaSettings;

@Component
public class KafkaReplicaIdentityRule extends EnterpriseRule {
    public KafkaReplicaIdentityRule() {
        super(RuleCodes.KAFKA_REPLICA_IDENTITY_RULE_CODE,
                "У нескольких реплик приложения может совпасть идентификатор клиента Kafka",
                ErrorLevel.MAJOR, ErrorType.CONCURRENCY, Confidence.SUSPICION);
    }

    @Override
    public void inspect(Review scan) {
        if (Modules.of(scan.context().sources()).hasSeveralApplications() || CapacityFacts.replicas(scan) < 2) {
            return;
        }
        List<String> environment = scan.files(TextFileType.KUBERNETES)
                .flatMap(file -> file.lines().stream()).map(line -> line.toUpperCase(Locale.ROOT)).toList();
        if (environment.stream().anyMatch(line -> line.contains("ENVFROM:") || line.contains("SPRING_APPLICATION_JSON"))) {
            return;
        }
        if (!overridden(environment, "TRANSACTIONIDPREFIX", "TRANSACTIONALID")) {
            KafkaSettings.producers(scan).forEach(client -> {
                String name = client.fixed("transaction-id-prefix") ? "transaction-id-prefix" : "transactional.id";
                if (client.fixed(name)) {
                    client.report(scan, "Проверьте уникальность " + name + " для каждой реплики. "
                            + "При совпадении брокер может заблокировать предыдущего отправителя", name);
                }
            });
        }
        if (!overridden(environment, "GROUPINSTANCEID", "GROUPID")) {
            KafkaSettings.consumers(scan).filter(client -> client.fixed("group.instance.id") && client.fixed("group.id"))
                    .forEach(client -> client.report(scan, "Для статического участника группы group.instance.id должен "
                            + "быть уникален среди реплик", "group.instance.id", "group.id"));
        }
    }

    private boolean overridden(List<String> lines, String first, String second) {
        return lines.stream().filter(line -> line.contains("KAFKA"))
                .map(line -> line.replace("_", "").replace("-", "").replace(".", ""))
                .anyMatch(line -> line.contains(first) || line.contains(second));
    }
}
