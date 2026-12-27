package ru.akvine.zond.rules.logical;

import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.Confidence;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.rules.EnterpriseRule;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.support.Review;
import ru.akvine.zond.rules.support.events.SpringEventChecks;

@Component
public class DisabledSpringEventListenerRule extends EnterpriseRule {
    public DisabledSpringEventListenerRule() {
        super(RuleCodes.DISABLED_SPRING_EVENT_LISTENER_RULE_CODE,
                "Ищет прямой @EventListener с отключённым выполнением по умолчанию",
                ErrorLevel.MAJOR, ErrorType.LOGICAL, Confidence.SUSPICION);
    }

    @Override
    public void inspect(Review scan) {
        SpringEventChecks.inspect(scan, SpringEventChecks.Kind.DISABLED);
    }
}
