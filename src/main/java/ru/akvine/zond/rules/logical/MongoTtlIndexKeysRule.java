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
public class MongoTtlIndexKeysRule extends EnterpriseRule {
    public MongoTtlIndexKeysRule() {
        super(RuleCodes.MONGO_TTL_INDEX_KEYS_RULE_CODE,
                "Проверяет, что TTL-индекс MongoDB строится по одному полю, отличному от _id",
                ErrorLevel.MAJOR, ErrorType.LOGICAL, Confidence.PROBABLE);
    }

    @Override
    public void inspect(Review scan) {
        MongoChecks.inspect(scan, MongoChecks.Kind.TTL_KEY);
    }
}
