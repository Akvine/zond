package ru.akvine.zond.rules.concurrency;

import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.Confidence;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.rules.EnterpriseRule;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.support.Annotations;
import ru.akvine.zond.rules.support.Review;
import ru.akvine.zond.rules.support.TransactionFacts;
import ru.akvine.zond.rules.support.TransactionScopes;

import static ru.akvine.zond.rules.support.Evidence.*;

@Component
public class ScheduledJobOverlapRule extends EnterpriseRule {
    public ScheduledJobOverlapRule() {
        super(RuleCodes.SCHEDULED_JOB_OVERLAP_RULE_CODE,
                "Период запуска меньше длительности работы асинхронной задачи",
                ErrorLevel.MAJOR, ErrorType.CONCURRENCY, Confidence.PROBABLE);
    }

    @Override
    protected void inspect(Review scan) {
        scan.methods()
                .filter(
                        m ->
                                Annotations.has(m, "Scheduled")
                                        && !Annotations.has(m, "SchedulerLock"))
                .filter(TransactionScopes::isAsync)
                .forEach(
                        m -> {
                            String unit = annotation(m, "Scheduled", "timeUnit");
                            if (!unit.isBlank() && !unit.endsWith("MILLISECONDS")) {
                                return;
                            }
                            long period = millis(annotation(m, "Scheduled", "fixedRate"));
                            if (period <= 0) {
                                period = millis(annotation(m, "Scheduled", "fixedRateString"));
                            }
                            long sleep = TransactionFacts.sleepTime(m);
                            if (period > 0 && sleep > period) {
                                scan.report(
                                        m,
                                        "Запуск каждые "
                                                + period
                                                + " мс, ожидание "
                                                + sleep
                                                + " мс. Проверьте параллельность исполнителя");
                            }
                        });
    }
}
