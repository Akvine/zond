package ru.akvine.zond.rules.logical;

import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.Confidence;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.rules.EnterpriseRule;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.support.Evidence;
import ru.akvine.zond.rules.support.FinanceFacts;
import ru.akvine.zond.rules.support.Review;

import static ru.akvine.zond.rules.support.Evidence.*;

@Component
public class InconsistentRoundingModeRule extends EnterpriseRule {
    public InconsistentRoundingModeRule() {
        super(RuleCodes.INCONSISTENT_ROUNDING_MODE_RULE_CODE,
                "Для одного значения и масштаба применены разные способы округления",
                ErrorLevel.MAJOR, ErrorType.LOGICAL, Confidence.SUSPICION);
    }

    @Override
    protected void inspect(Review scan) {
        scan.calls("setScale").filter(c -> c.getArguments().size() == 2 && !FinanceFacts.rounding(c).isEmpty()
                && FinanceFacts.decimal(c)).forEach(c -> method(c).stream().flatMap(Evidence::inside)
                .filter(other -> named(other, "setScale") && other.getArguments().size() == 2 && before(other, c)
                        && sameReceiver(c, other) && other.getArgument(0).equals(c.getArgument(0))
                        && !FinanceFacts.rounding(other).isBlank() && !FinanceFacts.rounding(other).equals(FinanceFacts.rounding(c)))
                .findFirst().ifPresent(first -> scan.report(c, "Сверьте " + FinanceFacts.rounding(first) + " и " + FinanceFacts.rounding(c))));
    }
}
