package ru.akvine.zond.rules.concurrency;

import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.Confidence;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.rules.EnterpriseRule;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.support.Review;
import ru.akvine.zond.rules.support.concurrent.FutureResults;

@Component
public class FutureOutcomeMismatchRule extends EnterpriseRule {
    public FutureOutcomeMismatchRule() {
        super(RuleCodes.FUTURE_OUTCOME_MISMATCH_RULE_CODE,
                "Результат Future читается без подтверждения нужного состояния",
                ErrorLevel.MAJOR, ErrorType.CONCURRENCY, Confidence.PROBABLE);
    }

    @Override
    public void inspect(Review scan) {
        FutureResults.inspect(scan);
    }
}
