package ru.akvine.zond.rules.logical;

import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.Confidence;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.rules.EnterpriseRule;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.support.Review;
import ru.akvine.zond.rules.support.deployment.JvmCompatibility;

@Component
public class ConflictingGarbageCollectorsRule extends EnterpriseRule {
    public ConflictingGarbageCollectorsRule() {
        super(RuleCodes.CONFLICTING_GARBAGE_COLLECTORS_RULE_CODE,
                "Выявляет одновременный выбор разных сборщиков мусора HotSpot",
                ErrorLevel.CRITICAL, ErrorType.LOGICAL, Confidence.PROBABLE);
    }

    @Override
    public void inspect(Review scan) {
        JvmCompatibility.inspect(scan, JvmCompatibility.Kind.COLLECTORS);
    }
}
