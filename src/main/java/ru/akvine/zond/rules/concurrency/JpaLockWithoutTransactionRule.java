package ru.akvine.zond.rules.concurrency;

import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.Confidence;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.rules.EnterpriseRule;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.support.Review;
import ru.akvine.zond.rules.support.hibernate.JpaTransactions;

@Component
public class JpaLockWithoutTransactionRule extends EnterpriseRule {
    public JpaLockWithoutTransactionRule() {
        super(RuleCodes.JPA_LOCK_WITHOUT_TRANSACTION_RULE_CODE,
                "Для операции с блокировкой JPA не видна транзакция",
                ErrorLevel.MAJOR, ErrorType.CONCURRENCY, Confidence.PROBABLE);
    }

    @Override
    public void inspect(Review scan) {
        JpaTransactions.locks(scan);
    }
}
