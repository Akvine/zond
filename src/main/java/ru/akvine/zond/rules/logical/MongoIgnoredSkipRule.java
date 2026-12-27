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
public class MongoIgnoredSkipRule extends EnterpriseRule {
    public MongoIgnoredSkipRule() {
        super(RuleCodes.MONGO_IGNORED_SKIP_RULE_CODE,
                "Ищет отрицательный skip в курсоре Java-драйвера MongoDB",
                ErrorLevel.MINOR, ErrorType.LOGICAL, Confidence.PROBABLE);
    }

    @Override
    public void inspect(Review scan) {
        MongoChecks.inspect(scan, MongoChecks.Kind.IGNORED_SKIP);
    }
}
