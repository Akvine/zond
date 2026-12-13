package ru.akvine.zond.rules.logical;

import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.Confidence;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.rules.EnterpriseRule;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.support.EnterpriseAnalysis;
import ru.akvine.zond.rules.support.Review;

@Component
public class ExactDecimalArithmeticRule extends EnterpriseRule {
    public ExactDecimalArithmeticRule() {
        super(RuleCodes.EXACT_DECIMAL_ARITHMETIC_RULE_CODE,
                "Точная операция BigDecimal приводит к ArithmeticException",
                ErrorLevel.MAJOR, ErrorType.LOGICAL, Confidence.PROBABLE);
    }

    @Override
    protected void inspect(Review scan) {
        EnterpriseAnalysis.inspect(scan, EnterpriseAnalysis.Kind.EXACT_DECIMAL_ARITHMETIC);
    }
}
