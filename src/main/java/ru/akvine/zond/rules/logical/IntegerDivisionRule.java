package ru.akvine.zond.rules.logical;

import com.github.javaparser.ast.expr.BinaryExpr;
import com.github.javaparser.ast.expr.Expression;
import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.AbstractRule;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.Nodes;
import ru.akvine.zond.rules.support.NumericTypes;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Set;

@Component
public class IntegerDivisionRule extends AbstractRule {
    private static final Set<String> FLOATING_TYPES = Set.of("double", "float", "Double", "Float");

    @Override
    public String code() {
        return RuleCodes.INTEGER_DIVISION_RULE_CODE;
    }

    @Override
    public String description() {
        return "Сканирует код и ищет целочисленное деление, результат которого записывается в double или float";
    }

    @Override
    public List<Violation> check(SourceFile sourceFile) {
        List<Violation> violations = new ArrayList<>();
        for (LocalTypes.TypedExpression typed : LocalTypes.findTypedExpressions(sourceFile.unit(), this::hasDivision)) {
            if (!FLOATING_TYPES.contains(typed.targetType())) {
                continue;
            }
            findIntegerDivision(typed.expression()).ifPresent(division -> violations.add(violation(
                    sourceFile, division,
                    "Целочисленное деление '" + division + "' записывается в " + typed.targetType()
                            + ": дробная часть отбрасывается еще до присваивания (5 / 2 = 2, а не 2.5);"
                            + " приведите один из операндов к double")));
        }
        return violations;
    }

    // Тип места назначения нужен только выражению с делением
    public boolean hasDivision(Expression expression) {
        return expression.findAll(BinaryExpr.class).stream()
                .anyMatch(binary -> binary.getOperator() == BinaryExpr.Operator.DIVIDE);
    }

    @Override
    public ErrorLevel errorLevel() {
        return ErrorLevel.MAJOR;
    }

    @Override
    public ErrorType errorType() {
        return ErrorType.LOGICAL;
    }

    // Идем только по арифметике: в аргументах вызовов и под приведением типа деление уже другого типа
    public Optional<BinaryExpr> findIntegerDivision(Expression expression) {
        Expression value = Nodes.unwrap(expression);
        if (value.isConditionalExpr()) {
            return findIntegerDivision(value.asConditionalExpr().getThenExpr())
                    .or(() -> findIntegerDivision(value.asConditionalExpr().getElseExpr()));
        }
        if (!value.isBinaryExpr()) {
            return Optional.empty();
        }

        BinaryExpr binary = value.asBinaryExpr();
        if (NumericTypes.losesFraction(binary)) {
            return Optional.of(binary);
        }
        return switch (binary.getOperator()) {
            case PLUS, MINUS, MULTIPLY, DIVIDE, REMAINDER ->
                    findIntegerDivision(binary.getLeft()).or(() -> findIntegerDivision(binary.getRight()));
            default -> Optional.empty();
        };
    }
}
