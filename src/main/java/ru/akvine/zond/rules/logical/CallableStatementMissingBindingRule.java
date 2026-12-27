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
public class CallableStatementMissingBindingRule extends EnterpriseRule {
    public CallableStatementMissingBindingRule() {
        super(RuleCodes.CALLABLE_STATEMENT_MISSING_BINDING_RULE_CODE,
                "Входной или выходной параметр процедуры не привязан",
                ErrorLevel.MAJOR, ErrorType.LOGICAL, Confidence.PROBABLE);
    }

    @Override
    public void inspect(Review scan) {
        CallableStatements.inspect(scan, CallableStatements.Kind.MISSING);
    }
}
