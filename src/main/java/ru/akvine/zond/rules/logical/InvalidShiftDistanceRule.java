package ru.akvine.zond.rules.logical;

import com.github.javaparser.ast.expr.AssignExpr;
import com.github.javaparser.ast.expr.BinaryExpr;
import com.github.javaparser.ast.expr.Expression;
import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.AbstractRule;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.support.ConstantValues;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.Nodes;
import ru.akvine.zond.rules.support.ShiftBounds;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Set;

@Component
public class InvalidShiftDistanceRule extends AbstractRule {
    private static final Set<BinaryExpr.Operator> SHIFTS = Set.of(BinaryExpr.Operator.LEFT_SHIFT,
            BinaryExpr.Operator.SIGNED_RIGHT_SHIFT, BinaryExpr.Operator.UNSIGNED_RIGHT_SHIFT);
    private static final Set<AssignExpr.Operator> ASSIGNMENTS = Set.of(AssignExpr.Operator.LEFT_SHIFT,
            AssignExpr.Operator.SIGNED_RIGHT_SHIFT, AssignExpr.Operator.UNSIGNED_RIGHT_SHIFT);
    private static final Set<String> INT_OPERANDS = Set.of(
            "byte", "Byte", "short", "Short", "char", "Character", "int", "Integer");

    @Override
    public String code() {
        return RuleCodes.INVALID_SHIFT_DISTANCE_RULE_CODE;
    }

    @Override
    public String description() {
        return "Ищет сдвиги на отрицательное число бит или за пределы разрядности левого операнда";
    }

    @Override
    public List<Violation> check(SourceFile sourceFile) {
        List<Violation> violations = new ArrayList<>();
        for (BinaryExpr shift : sourceFile.nodesOf(BinaryExpr.class)) {
            if (SHIFTS.contains(shift.getOperator())) {
                checkShift(sourceFile, shift, shift.getLeft(), shift.getRight()).ifPresent(violations::add);
            }
        }
        for (AssignExpr shift : sourceFile.nodesOf(AssignExpr.class)) {
            if (ASSIGNMENTS.contains(shift.getOperator())) {
                checkShift(sourceFile, shift, shift.getTarget(), shift.getValue()).ifPresent(violations::add);
            }
        }
        return violations;
    }

    public Optional<Violation> checkShift(SourceFile source, Expression shift, Expression operand, Expression amount) {
        Optional<Long> constant = distance(amount);
        if (constant.isPresent() && constant.get() >= 0 && constant.get() < Integer.SIZE) {
            return Optional.empty();
        }
        // JLS 15.19. Тип результата присваивания и тип расстояния не влияют на ширину.
        String type = LocalTypes.typeOf(operand).orElse("");
        int width;
        if (INT_OPERANDS.contains(type)) {
            width = Integer.SIZE;
        } else if (type.equals("long") || type.equals("Long")) {
            width = Long.SIZE;
        } else {
            return Optional.empty();
        }
        if (ConstantValues.isUnreachable(shift, Nodes.enclosingCallable(shift).orElseGet(shift::findRootNode))) {
            return Optional.empty();
        }
        if (constant.isEmpty()) {
            if (ShiftBounds.outsideWidth(amount, width)) {
                return Optional.of(violation(source, shift, "В выражении '" + shift
                        + "' условие ветви исключает все допустимые расстояния сдвига от 0 до " + (width - 1)
                        + ". Java использует только младшие биты расстояния."));
            }
            return Optional.empty();
        }
        long bits = constant.get();
        if (bits >= 0 && bits < width) {
            return Optional.empty();
        }
        return Optional.of(violation(source, shift, "В выражении '" + shift + "' левый операнд занимает "
                + width + " бит. Из расстояния " + bits + " Java берёт только младшие биты"
                + " и выполняет сдвиг на " + (bits & (width - 1))));
    }

    public Optional<Long> distance(Expression expression) {
        return ShiftBounds.constant(expression);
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
