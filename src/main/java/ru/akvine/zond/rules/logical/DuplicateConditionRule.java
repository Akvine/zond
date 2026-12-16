package ru.akvine.zond.rules.logical;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.FieldDeclaration;
import com.github.javaparser.ast.body.Parameter;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.BinaryExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.UnaryExpr;
import com.github.javaparser.ast.stmt.IfStmt;
import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.AbstractRule;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.support.LibraryTypes;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.Nodes;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;

@Component
public class DuplicateConditionRule extends AbstractRule {
    private static final Set<String> STRING_PREDICATES = Set.of("startsWith", "endsWith", "equalsIgnoreCase", "contains");

    @Override
    public String code() {
        return RuleCodes.DUPLICATE_CONDITION_RULE_CODE;
    }

    @Override
    public String description() {
        return "Сканирует код и ищет повторяющиеся условия в if / else if и логических выражениях";
    }

    @Override
    public List<Violation> check(SourceFile sourceFile) {
        List<Violation> violations = new ArrayList<>();
        for (IfStmt first : sourceFile.nodesOf(IfStmt.class)) {
            if (isElseIf(first)) {
                continue;
            }
            // Идем по цепочке от первого if: повторное условие никогда не выполнится - его ветку уже заняло первое
            Set<String> conditions = new HashSet<>();
            Optional<IfStmt> current = Optional.of(first);
            while (current.isPresent()) {
                IfStmt branch = current.get();
                if (!conditions.add(branch.getCondition().toString())) {
                    violations.add(violation(sourceFile, branch,
                            "Условие '" + branch.getCondition() + "' уже проверялось выше в этой же цепочке:"
                                    + " до этой ветки выполнение не дойдет никогда; скорее всего, условие"
                                    + " скопировали и забыли изменить"));
                }
                current = branch.getElseStmt().filter(next -> next instanceof IfStmt).map(next -> (IfStmt) next);
            }
        }
        for (BinaryExpr expression : sourceFile.nodesOf(BinaryExpr.class)) {
            if (repeatedStringCheck(expression) || absorbs(expression)) {
                violations.add(violation(sourceFile, expression.getRight(),
                        "Повторная проверка '" + expression.getLeft()
                                + "' делает правую часть условия избыточной. Проверьте сравниваемые значения"));
            }
        }
        return violations;
    }

    // Повтор имеет смысл только для стабильных операндов. Два next().startsWith("x") читают разные строки.
    public boolean repeatedStringCheck(BinaryExpr expression) {
        if (expression.getOperator() != BinaryExpr.Operator.AND && expression.getOperator() != BinaryExpr.Operator.OR) {
            return false;
        }
        Expression first = Nodes.unwrap(expression.getLeft());
        return (first.isMethodCallExpr() || first.isUnaryExpr())
                && first.equals(Nodes.unwrap(expression.getRight())) && stableStringCheck(first);
    }

    public boolean stableStringCheck(Expression expression) {
        if (expression instanceof UnaryExpr unary && unary.getOperator() == UnaryExpr.Operator.LOGICAL_COMPLEMENT) {
            return stableStringCheck(Nodes.unwrap(unary.getExpression()));
        }
        if (!(expression instanceof MethodCallExpr call) || !STRING_PREDICATES.contains(call.getNameAsString())
                || call.getArguments().size() != 1) {
            return false;
        }
        Expression argument = Nodes.unwrap(call.getArgument(0));
        return stableString(argument) && call.getScope().map(Nodes::unwrap).filter(this::stableString).isPresent();
    }

    public boolean stableString(Expression value) {
        return value.isStringLiteralExpr() || value.isTextBlockLiteralExpr()
                || stableValue(value) && LibraryTypes.isType(value, "java.lang.String");
    }

    // В A || (A && B) и A && (A || B) второй A вычисляется сразу после первого.
    // Вариант A || (B && A) небезопасно упрощать: вызов B может изменить A.
    public boolean absorbs(BinaryExpr expression) {
        if (expression.getOperator() != BinaryExpr.Operator.OR && expression.getOperator() != BinaryExpr.Operator.AND) {
            return false;
        }
        Expression first = Nodes.unwrap(expression.getLeft());
        return Nodes.unwrap(expression.getRight()) instanceof BinaryExpr nested
                && nested.getOperator() == (expression.getOperator() == BinaryExpr.Operator.OR
                ? BinaryExpr.Operator.AND : BinaryExpr.Operator.OR)
                && first.equals(Nodes.unwrap(nested.getLeft())) && stablePredicate(first);
    }

    public boolean stablePredicate(Expression expression) {
        if (expression instanceof UnaryExpr unary && unary.getOperator() == UnaryExpr.Operator.LOGICAL_COMPLEMENT) {
            return stablePredicate(Nodes.unwrap(unary.getExpression()));
        }
        if (expression instanceof BinaryExpr comparison) {
            return switch (comparison.getOperator()) {
                case EQUALS, NOT_EQUALS, LESS, LESS_EQUALS, GREATER, GREATER_EQUALS ->
                        stableValue(comparison.getLeft()) && stableValue(comparison.getRight());
                default -> false;
            };
        }
        if (expression instanceof MethodCallExpr call) {
            return stableStringCheck(call) || call.getNameAsString().equals("equals") && call.getArguments().size() == 1
                    && call.getScope().filter(this::stableString).isPresent()
                    && stableValue(call.getArgument(0));
        }
        return stableValue(expression);
    }

    public boolean stableValue(Expression expression) {
        Expression value = Nodes.unwrap(expression);
        if (value.isLiteralExpr()) {
            return true;
        }
        Node declared = LocalTypes.findDeclaration(value).orElse(null);
        return declared instanceof Parameter || declared instanceof VariableDeclarator variable
                && !(variable.getParentNode().orElse(null) instanceof FieldDeclaration);
    }

    @Override
    public ErrorLevel errorLevel() {
        return ErrorLevel.MAJOR;
    }

    @Override
    public ErrorType errorType() {
        return ErrorType.LOGICAL;
    }

    public boolean isElseIf(IfStmt branch) {
        return branch.getParentNode()
                .filter(parent -> parent instanceof IfStmt outer
                        && outer.getElseStmt().filter(next -> next == branch).isPresent())
                .isPresent();
    }
}
