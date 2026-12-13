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

import java.math.BigDecimal;
import java.util.regex.Pattern;

import static ru.akvine.zond.rules.support.Evidence.*;

@Component
public class PercentageScaleMismatchRule extends EnterpriseRule {
    private static final Pattern PERCENT = Pattern.compile("(?i).*percent(age)?");

    public PercentageScaleMismatchRule() {
        super(RuleCodes.PERCENTAGE_SCALE_MISMATCH_RULE_CODE,
                "Процент умножается на сумму без преобразования в долю",
                ErrorLevel.MAJOR, ErrorType.LOGICAL, Confidence.SUSPICION);
    }

    @Override
    protected void inspect(Review scan) {
        scan.calls("multiply").filter(c -> c.getArguments().size() == 1 && FinanceFacts.decimal(c))
                .filter(c -> c.getArgument(0).isNameExpr() && PERCENT.matcher(ref(c.getArgument(0))).matches())
                .filter(c -> FinanceFacts.amount(c.getArgument(0)).filter(v -> v.compareTo(BigDecimal.ONE) > 0
                        && v.compareTo(BigDecimal.valueOf(100)) <= 0).isPresent())
                .filter(c -> c.findAncestor(MethodCallExpr.class, a -> named(a, "divide", "movePointLeft")).isEmpty())
                .forEach(c -> scan.report(c, "Проверьте единицы " + c.getArgument(0) + " и деление на 100"));
    }
}
