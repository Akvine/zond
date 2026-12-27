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
public class CallableStatementModeConflictRule extends EnterpriseRule {
    public CallableStatementModeConflictRule() {
        super(RuleCodes.CALLABLE_STATEMENT_MODE_CONFLICT_RULE_CODE,
                "Направление параметра в JDBC расходится с объявлением процедуры",
                ErrorLevel.MAJOR, ErrorType.LOGICAL, Confidence.PROBABLE);
    }

    @Override
    public void inspect(Review scan) {
        CallableStatements.inspect(scan, CallableStatements.Kind.DIRECTION);
    }
}
