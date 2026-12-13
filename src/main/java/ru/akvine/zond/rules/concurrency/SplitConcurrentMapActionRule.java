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
public class SplitConcurrentMapActionRule extends EnterpriseRule {
    public SplitConcurrentMapActionRule() {
        super(RuleCodes.SPLIT_CONCURRENT_MAP_ACTION_RULE_CODE,
                "Проверка ключа и запись в ConcurrentMap выполняются раздельно",
                ErrorLevel.MAJOR, ErrorType.CONCURRENCY, Confidence.SUSPICION);
    }

    @Override
    protected void inspect(Review scan) {
        ConcurrentProtocols.inspect(scan, ConcurrentProtocols.Kind.SPLIT_CONCURRENT_MAP_ACTION);
    }
}
