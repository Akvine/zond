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
public class CallableStatementInOutReuseRule extends EnterpriseRule {
    public CallableStatementInOutReuseRule() {
        super(RuleCodes.CALLABLE_STATEMENT_IN_OUT_REUSE_RULE_CODE,
                "Повторный вызов процедуры использует INOUT без явной привязки",
                ErrorLevel.MAJOR, ErrorType.LOGICAL, Confidence.SUSPICION);
    }

    @Override
    public void inspect(Review scan) {
        CallableStatements.inspect(scan, CallableStatements.Kind.REUSE);
    }
}
