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
public class MongoIndexPluginsRule extends EnterpriseRule {
    public MongoIndexPluginsRule() {
        super(RuleCodes.MONGO_INDEX_PLUGINS_RULE_CODE,
                "Находит несовместимые специальные типы внутри одного индекса MongoDB",
                ErrorLevel.MAJOR, ErrorType.LOGICAL, Confidence.PROBABLE);
    }

    @Override
    public void inspect(Review scan) {
        MongoChecks.inspect(scan, MongoChecks.Kind.INDEX_PLUGIN);
    }
}
