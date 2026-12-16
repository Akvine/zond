package ru.akvine.zond.rules.logical;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.expr.BinaryExpr;
import com.github.javaparser.ast.expr.CastExpr;
import com.github.javaparser.ast.expr.EnclosedExpr;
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
import ru.akvine.zond.rules.support.ShiftBounds;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;

@Component
public class SignedMaskRule extends AbstractRule {
    @Override
    public String code() {
        return RuleCodes.SIGNED_MASK_RULE_CODE;
    }

    @Override
    public String description() {
        return "Ищет бесполезную 32-битную маску и невозможную проверку знакового бита";
    }

    @Override
    public ErrorLevel errorLevel() {
        return ErrorLevel.MAJOR;
    }

    @Override
    public ErrorType errorType() {
        return ErrorType.LOGICAL;
    }

    @Override
    public List<Violation> check(SourceFile sourceFile) {
        List<Violation> violations = new ArrayList<>();
        for (BinaryExpr mask : sourceFile.nodesOf(BinaryExpr.class)) {
            if (mask.getOperator() != BinaryExpr.Operator.BINARY_AND) {
                continue;
            }
            Node node = grouped(mask);
            if (node.getParentNode().orElse(null) instanceof CastExpr cast
                    && Set.of("int", "short", "byte", "char").contains(cast.getType().asString())) {
                // Явное сужение само оставляет только младшие биты.
                continue;
            }
            if (allBits(mask.getLeft()) || allBits(mask.getRight())) {
                violations.add(violation(sourceFile, mask,
                        "Маска 0xFFFFFFFF имеет тип int и равна -1. Операция & сохраняет все биты, включая знак."
                                + " Для выделения младших 32 бит используйте 0xFFFFFFFFL"));
            } else if (testsPositiveSignBit(mask, node)) {
                violations.add(violation(sourceFile, mask,
                        "Результат выделения знакового бита равен нулю или отрицателен."
                                + " Для проверки установленного бита сравните маску с нулём через !="));
            }
        }
        return violations;
    }

    public boolean allBits(Expression operand) {
        Expression value = Nodes.unwrap(operand);
        return value.isIntegerLiteralExpr()
                && value.asIntegerLiteralExpr().getValue().replace("_", "").equalsIgnoreCase("0xffffffff");
    }

    public Node grouped(BinaryExpr mask) {
        Node node = mask;
        while (node.getParentNode().orElse(null) instanceof EnclosedExpr) {
            node = node.getParentNode().orElseThrow();
        }
        return node;
    }

    public boolean testsPositiveSignBit(BinaryExpr mask, Node node) {
        if (!(node.getParentNode().orElse(null) instanceof BinaryExpr relation)) {
            return false;
        }
        boolean left = relation.getLeft() == node;
        BinaryExpr.Operator op = left ? relation.getOperator() : ShiftBounds.reverse(relation.getOperator());
        if (op != BinaryExpr.Operator.GREATER && op != BinaryExpr.Operator.LESS_EQUALS) {
            return false;
        }
        Expression other = left ? relation.getRight() : relation.getLeft();
        return ShiftBounds.constant(other).filter(number -> number == 0).isPresent()
                && (signBit(mask.getLeft(), mask.getRight()) || signBit(mask.getRight(), mask.getLeft()));
    }

    public boolean signBit(Expression operand, Expression bits) {
        Expression value = Nodes.unwrap(bits);
        if (value instanceof BinaryExpr shift && shift.getOperator() == BinaryExpr.Operator.LEFT_SHIFT) {
            return ShiftBounds.constant(shift.getLeft()).filter(n -> n == 1).isPresent()
                    && ShiftBounds.constant(shift.getRight()).filter(count ->
                    count == 63 && Nodes.unwrap(shift.getLeft()).isLongLiteralExpr()
                            || count == 31 && Nodes.unwrap(shift.getLeft()).isIntegerLiteralExpr()
                            && promotedToInt(operand)).isPresent();
        }
        return value.isIntegerLiteralExpr() && promotedToInt(operand)
                && ShiftBounds.constant(value).filter(n -> n == Integer.MIN_VALUE).isPresent()
                || value.isLongLiteralExpr() && ShiftBounds.constant(value).filter(n -> n == Long.MIN_VALUE).isPresent();
    }

    public boolean promotedToInt(Expression operand) {
        return LocalTypes.typeOf(operand).filter(Set.of("Integer", "int", "Byte", "byte",
                "Short", "short", "Character", "char")::contains).isPresent();
    }
}
