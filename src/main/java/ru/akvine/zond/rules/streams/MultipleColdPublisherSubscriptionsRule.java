package ru.akvine.zond.rules.streams;

import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.Confidence;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.rules.EnterpriseRule;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.support.ColdSubscriptions;
import ru.akvine.zond.rules.support.Review;

@Component
public class MultipleColdPublisherSubscriptionsRule extends EnterpriseRule {
    public MultipleColdPublisherSubscriptionsRule() {
        super(RuleCodes.MULTIPLE_COLD_PUBLISHER_SUBSCRIPTIONS_RULE_CODE,
                "Повторная подписка заново запускает холодную операцию",
                ErrorLevel.CRITICAL, ErrorType.STREAM, Confidence.PROBABLE);
    }

    @Override
    protected void inspect(Review scan) {
        new ColdSubscriptions(scan).inspect();
    }
}
