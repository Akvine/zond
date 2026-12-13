package ru.akvine.zond.rules.logical;

import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.Confidence;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.models.RuleParameter;
import ru.akvine.zond.rules.EnterpriseRule;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.support.Review;
import ru.akvine.zond.rules.support.TransactionFacts;

import java.util.List;

@Component
public class WriteAfterTransactionCommitRule extends EnterpriseRule {
    private static final RuleParameter DEPTH = new RuleParameter("max-call-depth", 4,
            "На сколько вызовов от слушателя искать запись в БД");

    public WriteAfterTransactionCommitRule() {
        super(RuleCodes.WRITE_AFTER_TRANSACTION_COMMIT_RULE_CODE,
                "Запись после коммита может остаться без новой транзакции",
                ErrorLevel.CRITICAL, ErrorType.LOGICAL, Confidence.PROBABLE);
    }

    @Override
    protected void inspect(Review scan) {
        scan.methods().filter(TransactionFacts::afterCommit).filter(m -> !TransactionFacts.requiresNew(m))
                .forEach(m -> TransactionFacts.writePath(scan, m, value(DEPTH)).ifPresent(path ->
                        scan.report(m, path + ". Проверьте REQUIRES_NEW через прокси отдельного бина")));
    }

    @Override public List<RuleParameter> parameters() { return List.of(DEPTH); }
}
