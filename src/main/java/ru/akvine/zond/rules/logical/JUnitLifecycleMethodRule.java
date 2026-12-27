package ru.akvine.zond.rules.logical;

import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.Confidence;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.rules.EnterpriseRule;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.support.Review;
import ru.akvine.zond.rules.support.testing.JUnitChecks;

@Component
public class JUnitLifecycleMethodRule extends EnterpriseRule {
    public JUnitLifecycleMethodRule() {
        super(RuleCodes.J_UNIT_LIFECYCLE_METHOD_RULE_CODE,
                "Проверяет сигнатуры методов подготовки и завершения тестов с учётом движка и жизненного цикла",
                ErrorLevel.MAJOR, ErrorType.LOGICAL, Confidence.PROBABLE);
    }

    @Override
    public boolean appliesToTests() {
        return true;
    }

    @Override
    public void inspect(Review scan) {
        JUnitChecks.inspect(scan, JUnitChecks.Kind.LIFECYCLE);
    }
}
