package ru.akvine.zond.rules.logical;

import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.Confidence;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.rules.EnterpriseRule;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.support.Review;
import ru.akvine.zond.rules.support.messaging.RetryInterceptors;

@Component
public class IncompatibleRabbitRetryBuilderRule extends EnterpriseRule {
    public IncompatibleRabbitRetryBuilderRule() {
        super(RuleCodes.INCOMPATIBLE_RABBIT_RETRY_BUILDER_RULE_CODE,
                "Конфликт настроек построителя повторов RabbitMQ",
                ErrorLevel.CRITICAL, ErrorType.LOGICAL, Confidence.PROBABLE);
    }

    @Override
    public void inspect(Review scan) {
        RetryInterceptors.inspect(scan, RetryInterceptors.Kind.CONFLICT);
    }
}
