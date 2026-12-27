package ru.akvine.zond.rules.performance;

import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.Confidence;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.rules.EnterpriseRule;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.support.Review;
import ru.akvine.zond.rules.support.mongo.MongoChecks;

@Component
public class MongoUnboundedLimitRule extends EnterpriseRule {
    public MongoUnboundedLimitRule() {
        super(RuleCodes.MONGO_UNBOUNDED_LIMIT_RULE_CODE,
                "Выявляет материализацию всей выборки при явном limit(0) курсора MongoDB",
                ErrorLevel.MINOR, ErrorType.PERFORMANCE, Confidence.SUSPICION);
    }

    @Override
    public void inspect(Review scan) {
        MongoChecks.inspect(scan, MongoChecks.Kind.UNBOUNDED);
    }
}
