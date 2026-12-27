package ru.akvine.zond.rules.logical;

import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.Confidence;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.rules.EnterpriseRule;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.support.Review;
import ru.akvine.zond.rules.support.hibernate.JpaTransactions;

@Component
public class JpaWriteWithoutTransactionRule extends EnterpriseRule {
    public JpaWriteWithoutTransactionRule() {
        super(RuleCodes.JPA_WRITE_WITHOUT_TRANSACTION_RULE_CODE,
                "Для изменения данных JPA не видна транзакция",
                ErrorLevel.MAJOR, ErrorType.LOGICAL, Confidence.SUSPICION);
    }

    @Override
    public void inspect(Review scan) {
        JpaTransactions.writes(scan);
    }
}
