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
public class LostEntryProcessorChangeRule extends EnterpriseRule {
    public LostEntryProcessorChangeRule() {
        super(RuleCodes.LOST_ENTRY_PROCESSOR_CHANGE_RULE_CODE,
                "Ищет изменение значения в Hazelcast EntryProcessor без вызова setValue",
                ErrorLevel.MAJOR, ErrorType.LOGICAL, Confidence.PROBABLE);
    }

    @Override
    public void inspect(Review scan) {
        HazelcastChecks.inspect(scan, HazelcastChecks.Kind.ENTRY);
    }
}
