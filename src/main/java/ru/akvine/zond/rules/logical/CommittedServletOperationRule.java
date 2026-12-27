package ru.akvine.zond.rules.logical;

import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.Confidence;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.rules.EnterpriseRule;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.support.Review;
import ru.akvine.zond.rules.support.web.ServletContracts;

@Component
public class CommittedServletOperationRule extends EnterpriseRule {
    public CommittedServletOperationRule() {
        super(RuleCodes.COMMITTED_SERVLET_OPERATION_RULE_CODE,
                "Операция Servlet требует ещё не отправленного ответа",
                ErrorLevel.MAJOR, ErrorType.LOGICAL, Confidence.PROBABLE);
    }

    @Override
    public void inspect(Review scan) {
        ServletContracts.inspect(scan, ServletContracts.Kind.COMMITTED);
    }
}
