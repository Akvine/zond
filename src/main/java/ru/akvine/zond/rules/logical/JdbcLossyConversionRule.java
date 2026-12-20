package ru.akvine.zond.rules.logical;

import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.Confidence;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.rules.EnterpriseRule;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.support.JdbcResults;
import ru.akvine.zond.rules.support.Review;

@Component
public class JdbcLossyConversionRule extends EnterpriseRule {
    public JdbcLossyConversionRule() {
        super(RuleCodes.JDBC_LOSSY_CONVERSION_RULE_CODE,
                "При чтении из БД возможна потеря точности или часового пояса",
                ErrorLevel.MINOR, ErrorType.LOGICAL, Confidence.SUSPICION);
    }

    @Override
    public void inspect(Review scan) {
        JdbcResults.inspect(scan, JdbcResults.Kind.CONVERSION);
    }
}
