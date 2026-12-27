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
public class MongoHintSortOrderRule extends EnterpriseRule {
    public MongoHintSortOrderRule() {
        super(RuleCodes.MONGO_HINT_SORT_ORDER_RULE_CODE,
                "Проверяет соответствие порядка сортировки явно выбранному индексу MongoDB",
                ErrorLevel.MINOR, ErrorType.PERFORMANCE, Confidence.SUSPICION);
    }

    @Override
    public void inspect(Review scan) {
        MongoChecks.inspect(scan, MongoChecks.Kind.BLOCKING_SORT);
    }
}
