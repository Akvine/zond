package ru.akvine.zond.rules.logical;

import com.github.javaparser.ast.expr.MethodCallExpr;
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
public class PrematureRoundingRule extends EnterpriseRule {
    public PrematureRoundingRule() {
        super(RuleCodes.PREMATURE_ROUNDING_RULE_CODE,
                "Промежуточный денежный результат округляется до следующего умножения",
                ErrorLevel.MAJOR, ErrorType.LOGICAL, Confidence.SUSPICION);
    }

    @Override
    protected void inspect(Review scan) {
        scan.calls("setScale").filter(c -> FinanceFacts.decimal(c) && !FinanceFacts.rounding(c).isEmpty())
                .filter(c -> c.getParentNode().orElse(null) instanceof MethodCallExpr next && named(next, "multiply", "divide")
                        && next.getScope().orElse(null) == c)
                .forEach(c -> scan.report(c, "Уточните, нужно ли округлить значение только после расчёта"));
    }
}
