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
public class ConflictingServletOutputRule extends EnterpriseRule {
    public ConflictingServletOutputRule() {
        super(RuleCodes.CONFLICTING_SERVLET_OUTPUT_RULE_CODE,
                "Для одного ответа вызваны оба метода getWriter и getOutputStream",
                ErrorLevel.MAJOR, ErrorType.LOGICAL, Confidence.PROBABLE);
    }

    @Override
    public void inspect(Review scan) {
        ServletContracts.inspect(scan, ServletContracts.Kind.OUTPUT);
    }
}
