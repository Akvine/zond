package ru.akvine.zond.rules.logical;

import com.github.javaparser.ast.expr.BinaryExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.Confidence;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.AbstractRule;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.support.JavaApiTypes;
import ru.akvine.zond.rules.support.Nodes;
import ru.akvine.zond.rules.support.NumericTypes;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

@Component
public class FloatBeforeDoubleCallRule extends AbstractRule {
    @Override
    public String code() {
        return RuleCodes.FLOAT_BEFORE_DOUBLE_CALL_RULE_CODE;
    }

    @Override
    public String description() {
        return "Ищет промежуточное умножение или деление в float перед вызовом математической функции с аргументом double";
    }

    @Override
    public ErrorLevel errorLevel() {
        return ErrorLevel.MINOR;
    }

    @Override
    public ErrorType errorType() {
        return ErrorType.LOGICAL;
    }

    @Override
    public Confidence confidence() {
        return Confidence.PROBABLE;
    }

    @Override
    public List<Violation> check(SourceFile sourceFile) {
        List<Violation> violations = new ArrayList<>();
        for (MethodCallExpr call : sourceFile.nodesOf(MethodCallExpr.class)) {
            if (!JavaApiTypes.requiresDoubleArguments(call)) {
                continue;
            }
            call.getArguments().stream().map(this::floatOperation).flatMap(Optional::stream).findFirst()
                    .ifPresent(operation -> violations.add(violation(sourceFile, operation,
                            "До вызова " + call.getNameAsString() + " операция '" + Nodes.text(operation)
                                    + "' выполняется в float. При расширении до double уже потерянная точность"
                                    + " не восстановится. Для больших значений возможно переполнение."
                                    + " Приведите один из операндов каждой такой операции к double.")));
        }
        return violations;
    }

    // В x*x + y*y оба произведения округляются до передачи аргумента в sqrt.
    // Явное приведение результата к float и границы других вызовов не пересекаем.
    public Optional<BinaryExpr> floatOperation(Expression expression) {
        Expression value = Nodes.unwrap(expression);
        if (!(value instanceof BinaryExpr binary)) {
            return Optional.empty();
        }
        return switch (binary.getOperator()) {
            case PLUS, MINUS -> floatOperation(binary.getLeft()).or(() -> floatOperation(binary.getRight()));
            case MULTIPLY, DIVIDE -> isFloatOperand(binary.getLeft()) && isFloatOperand(binary.getRight())
                    ? Optional.of(binary) : Optional.empty();
            default -> Optional.empty();
        };
    }

    public boolean isFloatOperand(Expression expression) {
        Expression value = Nodes.unwrap(expression);
        return !value.isLiteralExpr() && !value.isCastExpr()
                && NumericTypes.promoted(value).filter("float"::equals).isPresent();
    }
}
