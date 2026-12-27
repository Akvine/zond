package ru.akvine.zond.rules.logical;

import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.Confidence;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.rules.EnterpriseRule;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.support.Review;
import ru.akvine.zond.rules.support.io.StreamAvailability;

@Component
public class ReturnedUnfilledInputRule extends EnterpriseRule {
    public ReturnedUnfilledInputRule() {
        super(RuleCodes.RETURNED_UNFILLED_INPUT_RULE_CODE,
                "Вместо прочитанных данных возвращается незаполненный массив",
                ErrorLevel.MAJOR, ErrorType.LOGICAL, Confidence.PROBABLE);
    }

    @Override
    public void inspect(Review scan) {
        StreamAvailability.of(scan).stream().filter(StreamAvailability.Problem::unfilled)
                .forEach(problem -> problem.report(scan));
    }
}
