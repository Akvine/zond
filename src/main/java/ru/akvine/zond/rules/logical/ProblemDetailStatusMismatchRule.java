package ru.akvine.zond.rules.logical;

import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.Confidence;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.rules.EnterpriseRule;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.support.Review;
import ru.akvine.zond.rules.support.web.ResponseContracts;

@Component
public class ProblemDetailStatusMismatchRule extends EnterpriseRule {
    public ProblemDetailStatusMismatchRule() {
        super(RuleCodes.PROBLEM_DETAIL_STATUS_MISMATCH_RULE_CODE,
                "Статус HTTP расходится со статусом в ProblemDetail",
                ErrorLevel.MAJOR, ErrorType.LOGICAL, Confidence.PROBABLE);
    }

    @Override
    public void inspect(Review scan) {
        ResponseContracts.inspect(scan, ResponseContracts.Kind.PROBLEM);
    }
}
