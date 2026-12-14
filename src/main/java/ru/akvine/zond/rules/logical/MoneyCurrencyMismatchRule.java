package ru.akvine.zond.rules.logical;

import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.Confidence;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.rules.EnterpriseRule;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.support.FinanceFacts;
import ru.akvine.zond.rules.support.Review;

import static ru.akvine.zond.rules.support.Evidence.*;

@Component
public class MoneyCurrencyMismatchRule extends EnterpriseRule {
    public MoneyCurrencyMismatchRule() {
        super(RuleCodes.MONEY_CURRENCY_MISMATCH_RULE_CODE,
                "В денежной операции участвуют разные явно заданные валюты",
                ErrorLevel.CRITICAL, ErrorType.LOGICAL, Confidence.PROBABLE);
    }

    @Override
    protected void inspect(Review scan) {
        scan.calls("add", "subtract", "compareTo")
                .filter(c -> c.getArguments().size() == 1 && c.getScope().isPresent())
                .forEach(
                        c -> {
                            String left = FinanceFacts.currency(c.getScope().orElseThrow());
                            if (left.isEmpty()) {
                                return;
                            }
                            String right = FinanceFacts.currency(c.getArgument(0));
                            if (!right.isEmpty() && !left.equals(right)) {
                                scan.report(
                                        c,
                                        "Перед "
                                                + c.getNameAsString()
                                                + " согласуйте валюты "
                                                + left
                                                + " и "
                                                + right);
                            }
                        });
    }
}
