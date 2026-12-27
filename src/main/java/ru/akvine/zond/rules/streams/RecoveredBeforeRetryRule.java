package ru.akvine.zond.rules.streams;

import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.Confidence;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.rules.EnterpriseRule;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.support.Review;
import ru.akvine.zond.rules.support.retry.ReactorRetries;

@Component
public class RecoveredBeforeRetryRule extends EnterpriseRule {
    public RecoveredBeforeRetryRule() {
        super(RuleCodes.RECOVERED_BEFORE_RETRY_RULE_CODE,
                "Обработка ошибки не оставляет сигнала для повторной попытки",
                ErrorLevel.MAJOR, ErrorType.STREAM, Confidence.PROBABLE);
    }

    @Override
    public void inspect(Review scan) {
        ReactorRetries.inspect(scan, ReactorRetries.Kind.RECOVERED);
    }
}
