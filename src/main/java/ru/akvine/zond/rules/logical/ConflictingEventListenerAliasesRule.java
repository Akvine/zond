package ru.akvine.zond.rules.logical;

import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.Confidence;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.rules.EnterpriseRule;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.support.Review;
import ru.akvine.zond.rules.support.events.SpringEventChecks;

@Component
public class ConflictingEventListenerAliasesRule extends EnterpriseRule {
    public ConflictingEventListenerAliasesRule() {
        super(RuleCodes.CONFLICTING_EVENT_LISTENER_ALIASES_RULE_CODE,
                "Ищет конфликт атрибутов classes и value у слушателя Spring",
                ErrorLevel.CRITICAL, ErrorType.LOGICAL, Confidence.PROBABLE);
    }

    @Override
    public void inspect(Review scan) {
        SpringEventChecks.inspect(scan, SpringEventChecks.Kind.ALIASES);
    }
}
