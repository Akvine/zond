package ru.akvine.zond.rules.resources;

import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.Confidence;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.rules.EnterpriseRule;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.support.Review;
import ru.akvine.zond.rules.support.memory.WeakOwners;

@Component
public class WeakMapStrongValueRule extends EnterpriseRule {
    public WeakMapStrongValueRule() {
        super(RuleCodes.WEAK_MAP_STRONG_VALUE_RULE_CODE,
                "Значение WeakHashMap ссылается на свой ключ",
                ErrorLevel.MAJOR, ErrorType.RESOURCE, Confidence.PROBABLE);
    }

    @Override
    public void inspect(Review scan) {
        WeakOwners.weakMaps(scan);
    }
}
