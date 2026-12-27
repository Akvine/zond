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
public class StaticListenerRetentionRule extends EnterpriseRule {
    public StaticListenerRetentionRule() {
        super(RuleCodes.STATIC_LISTENER_RETENTION_RULE_CODE,
                "Статический источник событий сохраняет подписку на экземпляр без отписки",
                ErrorLevel.MAJOR, ErrorType.RESOURCE, Confidence.SUSPICION);
    }

    @Override
    public void inspect(Review scan) {
        ListenerLifecycle.retained(scan);
    }
}
