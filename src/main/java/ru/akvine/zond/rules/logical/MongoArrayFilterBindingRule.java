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
public class MongoArrayFilterBindingRule extends EnterpriseRule {
    public MongoArrayFilterBindingRule() {
        super(RuleCodes.MONGO_ARRAY_FILTER_BINDING_RULE_CODE,
                "Проверяет согласованность arrayFilters и идентификаторов в $[identifier]",
                ErrorLevel.MAJOR, ErrorType.LOGICAL, Confidence.PROBABLE);
    }

    @Override
    public void inspect(Review scan) {
        MongoChecks.inspect(scan, MongoChecks.Kind.ARRAY_FILTER);
    }
}
