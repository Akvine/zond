package ru.akvine.zond.rules.resources;

import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.Confidence;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.enums.TextFileType;
import ru.akvine.zond.parsers.YamlNode;
import ru.akvine.zond.rules.EnterpriseRule;
import ru.akvine.zond.rules.files.Kubernetes;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.support.CapacityFacts;
import ru.akvine.zond.rules.support.Evidence;
import ru.akvine.zond.rules.support.Review;

import static ru.akvine.zond.rules.support.Evidence.*;

@Component
public class ShutdownTimeoutMismatchRule extends EnterpriseRule {
    public ShutdownTimeoutMismatchRule() {
        super(RuleCodes.SHUTDOWN_TIMEOUT_MISMATCH_RULE_CODE,
                "Период остановки Kubernetes короче таймаута фазы завершения Spring",
                ErrorLevel.MAJOR, ErrorType.RESOURCE, Confidence.PROBABLE);
    }

    @Override
    protected void inspect(Review scan) {
        long timeout = scan.setting("spring.lifecycle.timeout-per-shutdown-phase").map(Evidence::millis).orElse(-1L);
        if (timeout <= 0
                || scan.setting("server.shutdown").filter("immediate"::equalsIgnoreCase).isPresent()
                || CapacityFacts.replicas(scan) < 1) {
            return;
        }
        scan.files(TextFileType.KUBERNETES)
                .forEach(
                        file ->
                                Kubernetes.workloads(file).stream()
                                        .filter(Kubernetes.Workload::isLongRunning)
                                        .forEach(
                                                w -> {
                                                    YamlNode grace =
                                                            w.podSpec()
                                                                    .get(
                                                                            "terminationGracePeriodSeconds");
                                                    long seconds =
                                                            grace.exists()
                                                                    ? positive(grace.text())
                                                                    : 30;
                                                    if (seconds < 0 && !grace.is("0")) {
                                                        return;
                                                    }
                                                    if (timeout / 1000.0 > Math.max(0, seconds)) {
                                                        scan.report(
                                                                file.path(),
                                                                grace.exists()
                                                                        ? grace.line()
                                                                        : w.podSpec().line(),
                                                                w.name()
                                                                        + " получает "
                                                                        + Math.max(0, seconds)
                                                                        + " с, фаза Spring допускает "
                                                                        + timeout
                                                                        + " мс");
                                                    }
                                                }));
    }
}
