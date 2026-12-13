package ru.akvine.zond.rules.performance;

import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.Confidence;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.rules.EnterpriseRule;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.support.CacheFacts;
import ru.akvine.zond.rules.support.CodeContexts;
import ru.akvine.zond.rules.support.HttpCalls;
import ru.akvine.zond.rules.support.Review;

import static ru.akvine.zond.rules.support.Evidence.*;

@Component
public class CacheStampedeRiskRule extends EnterpriseRule {
    public CacheStampedeRiskRule() {
        super(RuleCodes.CACHE_STAMPEDE_RISK_RULE_CODE,
                "Дорогая загрузка кеша допускает одновременные обращения по одному ключу",
                ErrorLevel.MAJOR, ErrorType.PERFORMANCE, Confidence.SUSPICION);
    }

    @Override
    protected void inspect(Review scan) {
        for (CacheFacts.Entry e : CacheFacts.entries(scan, "Cacheable")) {
            if (!"true".equals(member(e.annotation(), "sync")) && !e.method().isSynchronized()
                    && inside(e.method()).anyMatch(c -> HttpCalls.describeKnownClient(c).isPresent()
                    && !CodeContexts.isUnderExplicitLock(c))) {
                scan.report(e.annotation(), "Проверьте объединение одновременных запросов к " + e.region() + " при промахе");
            }
        }
    }
}
