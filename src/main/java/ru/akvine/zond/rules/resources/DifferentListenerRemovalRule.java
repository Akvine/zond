package ru.akvine.zond.rules.resources;

import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.Confidence;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.rules.EnterpriseRule;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.support.Review;
import ru.akvine.zond.rules.support.memory.ListenerLifecycle;

@Component
public class DifferentListenerRemovalRule extends EnterpriseRule {
    public DifferentListenerRemovalRule() {
        super(RuleCodes.DIFFERENT_LISTENER_REMOVAL_RULE_CODE,
                "Для снятия подписки заново создан обработчик события",
                ErrorLevel.MAJOR, ErrorType.RESOURCE, Confidence.PROBABLE);
    }

    @Override
    public void inspect(Review scan) {
        ListenerLifecycle.removals(scan);
    }
}
