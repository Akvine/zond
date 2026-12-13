package ru.akvine.zond.rules.logical;

import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.Confidence;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.rules.EnterpriseRule;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.support.CacheFacts;
import ru.akvine.zond.rules.support.Review;

import static ru.akvine.zond.rules.support.Evidence.*;

@Component
public class CacheKeyMissingParameterRule extends EnterpriseRule {
    public CacheKeyMissingParameterRule() {
        super(RuleCodes.CACHE_KEY_MISSING_PARAMETER_RULE_CODE,
                "В ключе кеша пропущен параметр возвращаемого выражения",
                ErrorLevel.CRITICAL, ErrorType.LOGICAL, Confidence.PROBABLE);
    }

    @Override
    protected void inspect(Review scan) {
        CacheFacts.missing(scan, false);
    }
}
