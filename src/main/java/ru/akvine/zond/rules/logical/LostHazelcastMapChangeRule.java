package ru.akvine.zond.rules.logical;

import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.Confidence;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.rules.EnterpriseRule;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.support.Review;
import ru.akvine.zond.rules.support.nosql.HazelcastChecks;

@Component
public class LostHazelcastMapChangeRule extends EnterpriseRule {
    public LostHazelcastMapChangeRule() {
        super(RuleCodes.LOST_HAZELCAST_MAP_CHANGE_RULE_CODE,
                "Ищет изменение копии значения Hazelcast IMap без обратной записи",
                ErrorLevel.MAJOR, ErrorType.LOGICAL, Confidence.PROBABLE);
    }

    @Override
    public void inspect(Review scan) {
        HazelcastChecks.inspect(scan, HazelcastChecks.Kind.COPY);
    }
}
