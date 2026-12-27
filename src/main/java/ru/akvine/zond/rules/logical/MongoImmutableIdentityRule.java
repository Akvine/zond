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
public class MongoImmutableIdentityRule extends EnterpriseRule {
    public MongoImmutableIdentityRule() {
        super(RuleCodes.MONGO_IMMUTABLE_IDENTITY_RULE_CODE,
                "Обнаруживает изменение неизменяемого ключа _id существующего документа MongoDB",
                ErrorLevel.CRITICAL, ErrorType.LOGICAL, Confidence.PROBABLE);
    }

    @Override
    public void inspect(Review scan) {
        MongoChecks.inspect(scan, MongoChecks.Kind.IDENTITY);
    }
}
