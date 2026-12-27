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
public class CallableStatementParameterIndexRule extends EnterpriseRule {
    public CallableStatementParameterIndexRule() {
        super(RuleCodes.CALLABLE_STATEMENT_PARAMETER_INDEX_RULE_CODE,
                "Номер параметра вызова процедуры вне диапазона",
                ErrorLevel.CRITICAL, ErrorType.LOGICAL, Confidence.PROBABLE);
    }

    @Override
    public void inspect(Review scan) {
        CallableStatements.inspect(scan, CallableStatements.Kind.INDEX);
    }
}
