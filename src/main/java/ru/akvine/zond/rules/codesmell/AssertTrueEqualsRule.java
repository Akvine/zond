package ru.akvine.zond.rules.codesmell;

import com.github.javaparser.ast.expr.BinaryExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.AbstractRule;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.MethodCalls;
import ru.akvine.zond.rules.support.Nodes;
import ru.akvine.zond.rules.support.TestAssertions;

import java.util.List;
import java.util.Set;

@Component
public class AssertTrueEqualsRule extends AbstractRule {
    private static final String EQUALS = "equals";
    private static final Set<String> PRIMITIVES = Set.of("byte", "short", "int", "long", "double", "float", "boolean", "char");
    private static final Set<String> BOOLEAN_ASSERTIONS = Set.of("assertTrue", "assertFalse");

    @Override
    public String code() {
        return RuleCodes.ASSERT_TRUE_EQUALS_RULE_CODE;
    }

    @Override
    public String description() {
        return "Сканирует код и ищет assertTrue(a.equals(b)) и assertTrue(a == b) вместо assertEquals";
    }

    @Override
    public List<Violation> check(SourceFile sourceFile) {
        return sourceFile.nodesOf(MethodCallExpr.class).stream()
                .filter(call -> BOOLEAN_ASSERTIONS.contains(call.getNameAsString()))
                .filter(TestAssertions::libraryCall)
                .filter(call -> call.getArguments().stream().anyMatch(this::comparesValues))
                .map(call -> violation(sourceFile, call, "'" + call + "' проверяет результат сравнения."
                        + " Чтобы видеть значения при сбое, " + advice(call)))
                .toList();
    }

    private String advice(MethodCallExpr assertion) {
        Expression comparison = assertion.getArguments().stream().filter(this::comparesValues)
                .findFirst().map(Nodes::unwrap).orElseThrow();
        boolean expectedEqual = assertion.getNameAsString().equals("assertTrue");
        if (comparison instanceof BinaryExpr binary) {
            if (binary.getOperator() == BinaryExpr.Operator.NOT_EQUALS) {
                expectedEqual = !expectedEqual;
            }
            String left = LocalTypes.typeOf(binary.getLeft()).orElse("");
            String right = LocalTypes.typeOf(binary.getRight()).orElse("");
            if (Set.of("double", "float").contains(left) || Set.of("double", "float").contains(right)) {
                return "сохраните семантику сравнения дробных чисел, включая NaN и знаковые нули.";
            }
            if (!PRIMITIVES.contains(left) && !PRIMITIVES.contains(right)) {
                if (left.isEmpty() || right.isEmpty()) {
                    return expectedEqual ? "рассмотрите assertSame для ссылок или assertEquals для значений."
                            : "рассмотрите assertNotSame для ссылок или assertNotEquals для значений.";
                }
                return expectedEqual ? "используйте assertSame для идентичности ссылок."
                        : "используйте assertNotSame для различия ссылок.";
            }
        }
        return expectedEqual ? "рассмотрите assertEquals для ожидаемого и фактического значений."
                : "рассмотрите assertNotEquals для сравнения значений.";
    }

    @Override
    public ErrorLevel errorLevel() {
        return ErrorLevel.MINOR;
    }

    @Override
    public ErrorType errorType() {
        return ErrorType.CODE_SMELL;
    }

    // a.equals(b) либо a == b; сравнение с null оставляем assertNull / assertNotNull
    private boolean comparesValues(Expression argument) {
        Expression value = Nodes.unwrap(argument);
        if (value.isMethodCallExpr()) {
            MethodCallExpr call = value.asMethodCallExpr();
            return MethodCalls.isObjectsEquality(call) || EQUALS.equals(call.getNameAsString()) && call.getArguments().size() == 1
                    && call.getScope().isPresent();
        }
        if (!value.isBinaryExpr()) {
            return false;
        }
        BinaryExpr binary = value.asBinaryExpr();
        boolean isEquality = binary.getOperator() == BinaryExpr.Operator.EQUALS
                || binary.getOperator() == BinaryExpr.Operator.NOT_EQUALS;
        return isEquality && !binary.getLeft().isNullLiteralExpr() && !binary.getRight().isNullLiteralExpr();
    }

    // Правило проверяет сами тесты
    @Override
    public boolean appliesToTests() {
        return true;
    }
}
