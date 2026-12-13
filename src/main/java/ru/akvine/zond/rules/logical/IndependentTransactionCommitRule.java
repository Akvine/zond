package ru.akvine.zond.rules.logical;

import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.Confidence;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.rules.EnterpriseRule;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.support.EnterpriseAnalysis;
import ru.akvine.zond.rules.support.Review;

@Component
public class IndependentTransactionCommitRule extends EnterpriseRule {
    public IndependentTransactionCommitRule() {
        super(RuleCodes.INDEPENDENT_TRANSACTION_COMMIT_RULE_CODE,
                "Запись другим менеджером транзакций переживёт откат вызывающего метода",
                ErrorLevel.MAJOR, ErrorType.LOGICAL, Confidence.PROBABLE);
    }

    @Override
    protected void inspect(Review scan) {
        EnterpriseAnalysis.inspect(scan, EnterpriseAnalysis.Kind.INDEPENDENT_TRANSACTION_COMMIT);
    }
}
