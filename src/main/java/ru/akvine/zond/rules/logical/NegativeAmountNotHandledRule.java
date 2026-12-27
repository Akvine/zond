package ru.akvine.zond.rules.logical;

import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.Confidence;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.rules.EnterpriseRule;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.support.Annotations;
import ru.akvine.zond.rules.support.ConstantValues;
import ru.akvine.zond.rules.support.Evidence;
import ru.akvine.zond.rules.support.FinanceFacts;
import ru.akvine.zond.rules.support.Review;

import java.math.BigDecimal;

@Component
public class NegativeAmountNotHandledRule extends EnterpriseRule {
    public NegativeAmountNotHandledRule() {
        super(RuleCodes.NEGATIVE_AMOUNT_NOT_HANDLED_RULE_CODE,
                "Денежное значение нарушает требование к знаку суммы",
                ErrorLevel.MAJOR, ErrorType.LOGICAL, Confidence.PROBABLE);
    }

    @Override
    public void inspect(Review scan) {
        scan.calls("transfer", "pay", "withdraw", "debit", "credit", "deposit").forEach(call -> {
            for (int i = 0; i < call.getArguments().size(); i++) {
                BigDecimal value = FinanceFacts.amount(call.getArgument(i)).orElse(null);
                if (value == null || value.signum() > 0) {
                    continue;
                }
                int position = i;
                Evidence.target(scan, call)
                        .filter(target -> position < target.getParameters().size())
                        .map(target -> target.getParameter(position))
                        .filter(parameter -> Annotations.has(parameter, "Positive")
                                || value.signum() < 0 && Annotations.has(parameter, "PositiveOrZero"))
                        .filter(parameter -> Evidence.method(call)
                                .filter(owner -> ConstantValues.isUnreachable(call, owner)).isEmpty())
                        .ifPresent(parameter -> scan.report(call, "Значение нарушает контракт " + parameter.getNameAsString()));
            }
        });
    }
}
