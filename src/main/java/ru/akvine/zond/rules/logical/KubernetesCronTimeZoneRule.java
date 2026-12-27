package ru.akvine.zond.rules.logical;

import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.Confidence;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.rules.EnterpriseRule;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.support.Review;
import ru.akvine.zond.rules.support.deployment.KubeWorkloads;

@Component
public class KubernetesCronTimeZoneRule extends EnterpriseRule {
    public KubernetesCronTimeZoneRule() {
        super(RuleCodes.KUBERNETES_CRON_TIME_ZONE_RULE_CODE,
                "Проверяет формат и доступность часового пояса CronJob",
                ErrorLevel.MAJOR, ErrorType.LOGICAL, Confidence.PROBABLE);
    }

    @Override
    public void inspect(Review scan) {
        KubeWorkloads.inspect(scan, KubeWorkloads.Kind.ZONE);
    }
}
