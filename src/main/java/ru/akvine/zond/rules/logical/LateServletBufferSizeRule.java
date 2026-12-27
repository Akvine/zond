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
public class LateServletBufferSizeRule extends EnterpriseRule {
    public LateServletBufferSizeRule() {
        super(RuleCodes.LATE_SERVLET_BUFFER_SIZE_RULE_CODE,
                "Размер буфера ответа Servlet меняется после записи данных",
                ErrorLevel.MAJOR, ErrorType.LOGICAL, Confidence.PROBABLE);
    }

    @Override
    public void inspect(Review scan) {
        ServletContracts.inspect(scan, ServletContracts.Kind.BUFFER);
    }
}
