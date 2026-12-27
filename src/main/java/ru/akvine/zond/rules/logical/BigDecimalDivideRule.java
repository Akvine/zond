package ru.akvine.zond.rules.logical;

import com.github.javaparser.ast.expr.MethodCallExpr;
import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.AbstractRule;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.support.money.DecimalArithmetic;

import java.util.List;

@Component
public class BigDecimalDivideRule extends AbstractRule {
    @Override
    public String code() {
        return RuleCodes.BIG_DECIMAL_DIVIDE_RULE_CODE;
    }

    @Override
    public String description() {
        return "Сканирует код и ищет BigDecimal.divide() без указания округления";
    }

    @Override
    public List<Violation> check(SourceFile sourceFile) {
        return sourceFile.nodesOf(MethodCallExpr.class).stream()
                .filter(DecimalArithmetic::uncertainDivision)
                .map(call -> violation(sourceFile, call, "BigDecimal.divide без округления может выбросить "
                        + "ArithmeticException при бесконечной десятичной дроби. Выберите допустимую точность "
                        + "и RoundingMode для этой операции"))
                .toList();
    }

    @Override
    public ErrorLevel errorLevel() {
        return ErrorLevel.MAJOR;
    }

    @Override
    public ErrorType errorType() {
        return ErrorType.LOGICAL;
    }

}
