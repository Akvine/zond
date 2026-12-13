package ru.akvine.zond.rules.concurrency;

import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.Confidence;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.rules.EnterpriseRule;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.support.ConcurrentProtocols;
import ru.akvine.zond.rules.support.Review;

@Component
public class IgnoredCompareAndSetRule extends EnterpriseRule {
    public IgnoredCompareAndSetRule() {
        super(RuleCodes.IGNORED_COMPARE_AND_SET_RULE_CODE,
                "Потерян результат условного обновления общего состояния",
                ErrorLevel.MAJOR, ErrorType.CONCURRENCY, Confidence.SUSPICION);
    }

    @Override
    protected void inspect(Review scan) {
        ConcurrentProtocols.inspect(scan, ConcurrentProtocols.Kind.IGNORED_COMPARE_AND_SET);
    }
}
