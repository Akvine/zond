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
public class InvalidJUnitRepetitionsRule extends EnterpriseRule {
    public InvalidJUnitRepetitionsRule() {
        super(RuleCodes.INVALID_J_UNIT_REPETITIONS_RULE_CODE,
                "Проверяет количество повторов и порог остановки @RepeatedTest",
                ErrorLevel.MAJOR, ErrorType.LOGICAL, Confidence.PROBABLE);
    }

    @Override
    public boolean appliesToTests() {
        return true;
    }

    @Override
    public void inspect(Review scan) {
        JUnitChecks.inspect(scan, JUnitChecks.Kind.REPEATS);
    }
}
