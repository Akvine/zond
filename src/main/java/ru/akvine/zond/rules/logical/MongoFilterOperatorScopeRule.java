package ru.akvine.zond.rules.logical;

import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.Confidence;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.rules.EnterpriseRule;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.support.Review;
import ru.akvine.zond.rules.support.mongo.MongoChecks;

@Component
public class MongoFilterOperatorScopeRule extends EnterpriseRule {
    public MongoFilterOperatorScopeRule() {
        super(RuleCodes.MONGO_FILTER_OPERATOR_SCOPE_RULE_CODE,
                "Находит операторы верхнего уровня фильтра MongoDB, применённые к полю, и наоборот",
                ErrorLevel.MAJOR, ErrorType.LOGICAL, Confidence.PROBABLE);
    }

    @Override
    public void inspect(Review scan) {
        MongoChecks.inspect(scan, MongoChecks.Kind.FILTER_SCOPE);
    }
}
