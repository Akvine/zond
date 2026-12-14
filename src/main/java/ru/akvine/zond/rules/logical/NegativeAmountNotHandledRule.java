package ru.akvine.zond.rules.logical;

import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.Confidence;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.rules.EnterpriseRule;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.support.Annotations;
import ru.akvine.zond.rules.support.FinanceFacts;
import ru.akvine.zond.rules.support.Review;

import java.util.Set;

import static ru.akvine.zond.rules.support.Evidence.*;

@Component
public class NegativeAmountNotHandledRule extends EnterpriseRule {
    public NegativeAmountNotHandledRule() {
        super(RuleCodes.NEGATIVE_AMOUNT_NOT_HANDLED_RULE_CODE,
                "Отрицательное значение передано в операцию с положительной суммой",
                ErrorLevel.MAJOR, ErrorType.LOGICAL, Confidence.PROBABLE);
    }

    @Override
    protected void inspect(Review scan) {
        scan.calls("transfer", "pay", "withdraw", "debit", "credit", "deposit")
                .forEach(
                        c -> {
                            for (int i = 0; i < c.getArguments().size(); i++) {
                                int position = i;
                                if (FinanceFacts.amount(c.getArgument(i))
                                        .filter(a -> a.signum() < 0)
                                        .isEmpty()) {
                                    continue;
                                }
                                target(scan, c)
                                        .filter(
                                                m ->
                                                        position < m.getParameters().size()
                                                                && Annotations.hasAny(
                                                                        m.getParameter(position),
                                                                        Set.of(
                                                                                "Positive",
                                                                                "PositiveOrZero")))
                                        .ifPresent(
                                                m ->
                                                        scan.report(
                                                                c,
                                                                "Значение нарушает контракт "
                                                                        + m.getParameter(position)
                                                                                .getNameAsString()));
                            }
                        });
    }
}
