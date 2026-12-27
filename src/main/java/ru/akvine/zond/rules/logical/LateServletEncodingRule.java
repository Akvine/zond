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
public class LateServletEncodingRule extends EnterpriseRule {
    public LateServletEncodingRule() {
        super(RuleCodes.LATE_SERVLET_ENCODING_RULE_CODE,
                "Кодировка Servlet меняется после выбора кодировки чтения или записи",
                ErrorLevel.MAJOR, ErrorType.LOGICAL, Confidence.PROBABLE);
    }

    @Override
    public void inspect(Review scan) {
        ServletContracts.inspect(scan, ServletContracts.Kind.ENCODING);
    }
}
