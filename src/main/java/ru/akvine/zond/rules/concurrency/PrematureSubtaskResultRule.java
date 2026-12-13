package ru.akvine.zond.rules.concurrency;

import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.Confidence;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.rules.EnterpriseRule;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.support.ProtocolFlow;
import ru.akvine.zond.rules.support.Review;

@Component
public class PrematureSubtaskResultRule extends EnterpriseRule {
    public PrematureSubtaskResultRule() {
        super(RuleCodes.PREMATURE_SUBTASK_RESULT_RULE_CODE,
                "Результат подзадачи читается до завершения join",
                ErrorLevel.MAJOR, ErrorType.CONCURRENCY, Confidence.PROBABLE);
    }

    @Override
    protected void inspect(Review scan) {
        ProtocolFlow.inspect(scan, ProtocolFlow.Kind.PREMATURE_SUBTASK_RESULT);
    }
}
