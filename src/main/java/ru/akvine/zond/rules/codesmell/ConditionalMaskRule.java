package ru.akvine.zond.rules.codesmell;

import com.github.javaparser.ast.expr.BinaryExpr;
import com.github.javaparser.ast.expr.ConditionalExpr;
import com.github.javaparser.ast.expr.Expression;
import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.AbstractRule;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.support.LocalTypes;

import java.util.ArrayList;
import java.util.List;

@Component
public class ConditionalMaskRule extends AbstractRule {
    @Override
    public String code() {
        return RuleCodes.CONDITIONAL_MASK_RULE_CODE;
    }

    @Override
    public String description() {
        return "Проверяет границы побитовых операций в ветвях условного выражения";
    }

    @Override
    public ErrorLevel errorLevel() {
        return ErrorLevel.INFO;
    }

    @Override
    public ErrorType errorType() {
        return ErrorType.CODE_SMELL;
    }

    @Override
    public List<Violation> check(SourceFile sourceFile) {
        List<Violation> violations = new ArrayList<>();
        for (ConditionalExpr choice : sourceFile.nodesOf(ConditionalExpr.class)) {
            if (masked(choice.getThenExpr()) || masked(choice.getElseExpr())) {
                violations.add(violation(sourceFile, choice,
                        "Побитовая операция применяется к отдельной ветви условного выражения. Выделите границы операции скобками, "
                                + "чтобы отличить её от обработки результата всего выражения"));
            }
        }
        return violations;
    }

    public boolean masked(Expression branch) {
        // EnclosedExpr намеренно сохраняем. Скобки уже показывают, где заканчивается операция.
        if (!(branch instanceof BinaryExpr operation)) {
            return false;
        }
        return switch (operation.getOperator()) {
            case BINARY_AND, BINARY_OR, XOR -> mask(operation.getLeft()) || mask(operation.getRight());
            default -> false;
        };
    }

    public boolean mask(Expression expression) {
        if (expression.isIntegerLiteralExpr() || expression.isLongLiteralExpr()) {
            return true;
        }
        if (!expression.isFieldAccessExpr() && !expression.isNameExpr()) {
            return false;
        }
        String name = expression.isFieldAccessExpr() ? expression.asFieldAccessExpr().getNameAsString()
                : expression.asNameExpr().getNameAsString();
        if (!name.equals("MAX_VALUE") && !name.equals("MIN_VALUE") && !name.endsWith("_MASK")) {
            return false;
        }
        return LocalTypes.typeOf(expression).map(type -> switch (type) {
            case "byte", "short", "int", "long", "Byte", "Short", "Integer", "Long" -> true;
            default -> false;
        }).orElseGet(() -> expression.isFieldAccessExpr()
                && (expression.asFieldAccessExpr().getScope().toString().equals("Integer")
                || expression.asFieldAccessExpr().getScope().toString().equals("Long")));
    }
}
