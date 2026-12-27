package ru.akvine.zond.rules.resources;

import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.Confidence;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.rules.EnterpriseRule;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.support.Review;
import ru.akvine.zond.rules.support.deployment.KubeResources;

@Component
public class MaskedRamPercentageRule extends EnterpriseRule {
    public MaskedRamPercentageRule() {
        super(RuleCodes.MASKED_RAM_PERCENTAGE_RULE_CODE,
                "Явный размер кучи отменяет расчёт процента памяти JVM",
                ErrorLevel.MINOR, ErrorType.RESOURCE, Confidence.SUSPICION);
    }

    @Override
    public void inspect(Review scan) {
        KubeResources.inspect(scan, KubeResources.Kind.PERCENT);
    }
}
