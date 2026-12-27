package ru.akvine.zond.rules.logical;

import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.Confidence;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.rules.EnterpriseRule;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.support.ConstantValues;
import ru.akvine.zond.rules.support.FinanceFacts;
import ru.akvine.zond.rules.support.Nodes;
import ru.akvine.zond.rules.support.Review;

@Component
public class MoneyCurrencyMismatchRule extends EnterpriseRule {
    public MoneyCurrencyMismatchRule() {
        super(RuleCodes.MONEY_CURRENCY_MISMATCH_RULE_CODE,
                "В денежной операции участвуют разные явно заданные валюты",
                ErrorLevel.CRITICAL, ErrorType.LOGICAL, Confidence.PROBABLE);
    }

    @Override
    public void inspect(Review scan) {
        // Moneta compareTo упорядочивает сначала по коду валюты, а эти операции требуют одинаковых валют.
        scan.calls("add", "subtract", "isGreaterThan", "isGreaterThanOrEqualTo", "isLessThan",
                        "isLessThanOrEqualTo", "isEqualTo")
                .filter(call -> call.getArguments().size() == 1 && call.getScope().isPresent())
                .forEach(call -> {
                    String left = FinanceFacts.currency(call.getScope().orElseThrow());
                    if (left.isEmpty()) {
                        return;
                    }
                    String right = FinanceFacts.currency(call.getArgument(0));
                    if (!right.isEmpty() && !left.equals(right) && Nodes.enclosingCallable(call)
                            .filter(owner -> ConstantValues.isUnreachable(call, owner)).isEmpty()) {
                        scan.report(call, "Перед " + call.getNameAsString() + " согласуйте валюты " + left + " и " + right);
                    }
                });
    }
}
