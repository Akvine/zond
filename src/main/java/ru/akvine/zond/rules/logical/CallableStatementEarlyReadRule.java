package ru.akvine.zond.rules.logical;

import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.Confidence;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.rules.EnterpriseRule;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.support.Review;
import ru.akvine.zond.rules.support.jdbc.CallableStatements;

@Component
public class CallableStatementEarlyReadRule extends EnterpriseRule {
    public CallableStatementEarlyReadRule() {
        super(RuleCodes.CALLABLE_STATEMENT_EARLY_READ_RULE_CODE,
                "Выходной параметр читается до выполнения процедуры",
                ErrorLevel.CRITICAL, ErrorType.LOGICAL, Confidence.PROBABLE);
    }

    @Override
    public void inspect(Review scan) {
        CallableStatements.inspect(scan, CallableStatements.Kind.EARLY_READ);
    }
}
