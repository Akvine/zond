package ru.akvine.zond.rules.logical;

import com.github.javaparser.ast.expr.AssignExpr;
import com.github.javaparser.ast.expr.BinaryExpr;
import com.github.javaparser.ast.expr.ConditionalExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.stmt.BlockStmt;
import com.github.javaparser.ast.stmt.ExpressionStmt;
import com.github.javaparser.ast.stmt.IfStmt;
import com.github.javaparser.ast.stmt.ReturnStmt;
import com.github.javaparser.ast.stmt.Statement;
import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.SyntaxRule;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.support.Nodes;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;

@Component
public class IdenticalBranchesRule extends SyntaxRule {

    @Override
    public String code() {
        return RuleCodes.IDENTICAL_BRANCHES_RULE_CODE;
    }

    @Override
    public String description() {
        return "Сканирует код и ищет одинаковые ветки if / else и повторяющиеся условия в цепочке else if";
    }

    @Override
    public List<Violation> check(SourceFile sourceFile) {
        List<Violation> violations = new ArrayList<>();

        for (IfStmt ifStmt : sourceFile.nodesOf(IfStmt.class)) {
            Optional<Statement> elseBranch = ifStmt.getElseStmt().filter(branch -> !branch.isIfStmt());
            if (elseBranch.isPresent() && Nodes.text(ifStmt.getThenStmt()).equals(Nodes.text(elseBranch.get()))) {
                violations.add(violation(sourceFile, ifStmt,
                        "Ветки if и else одинаковы: условие '" + ifStmt.getCondition() + "' ни на что не влияет"));
            }

            if (isChainStart(ifStmt)) {
                reportRepeatedConditions(sourceFile, ifStmt, violations);
            }
        }

        for (ConditionalExpr ternary : sourceFile.nodesOf(ConditionalExpr.class)) {
            if (Nodes.text(ternary.getThenExpr()).equals(Nodes.text(ternary.getElseExpr()))) {
                violations.add(violation(sourceFile, ternary,
                        "Обе ветки тернарного оператора одинаковы: условие '" + ternary.getCondition()
                                + "' ни на что не влияет"));
            }
        }
        return violations;
    }

    @Override
    public ErrorLevel errorLevel() {
        return ErrorLevel.MAJOR;
    }

    @Override
    public ErrorType errorType() {
        return ErrorType.LOGICAL;
    }

    // Первый if в цепочке if / else if / else if
    public boolean isChainStart(IfStmt ifStmt) {
        return ifStmt.getParentNode()
                .filter(parent -> parent instanceof IfStmt outer
                        && outer.getElseStmt().filter(branch -> branch == ifStmt).isPresent())
                .isEmpty();
    }

    public void reportRepeatedConditions(SourceFile sourceFile, IfStmt start, List<Violation> violations) {
        Set<String> conditions = new HashSet<>();
        IfStmt current = start;
        IfStmt previous = null;
        while (current != null) {
            if (!conditions.add(Nodes.text(current.getCondition()))) {
                violations.add(violation(sourceFile, current,
                        "Условие '" + current.getCondition() + "' уже проверялось выше в этой цепочке else if:"
                                + " ветка никогда не выполнится"));
            } else if (previous != null && sameComputation(previous, current)) {
                Statement repeated = singleStatement(current.getThenStmt());
                violations.add(violation(sourceFile, repeated,
                        "Соседние ветви для разных условий выполняют одинаковое вычисление. "
                                + "Проверьте операнды или объедините условия, если совпадение намеренное."));
            }
            previous = current;
            current = current.getElseStmt()
                    .filter(Statement::isIfStmt)
                    .map(Statement::asIfStmt)
                    .orElse(null);
        }
    }

    public boolean sameComputation(IfStmt first, IfStmt second) {
        Statement repeated = singleStatement(second.getThenStmt());
        Expression result;
        if (repeated instanceof ExpressionStmt expression && expression.getExpression() instanceof AssignExpr assignment) {
            result = Nodes.unwrap(assignment.getValue());
        } else if (repeated instanceof ReturnStmt returned && returned.getExpression().isPresent()) {
            result = Nodes.unwrap(returned.getExpression().get());
        } else {
            return false;
        }
        // Соседние защитные ветви часто намеренно возвращают один и тот же литерал.
        if (!(result.isArrayAccessExpr() || result.isBinaryExpr() || result.isConditionalExpr())
                || !Nodes.text(repeated).equals(Nodes.text(singleStatement(first.getThenStmt())))) {
            return false;
        }
        Expression left = testedExpression(first.getCondition());
        Expression right = testedExpression(second.getCondition());
        return left != null && right != null && Nodes.text(left).equals(Nodes.text(right));
    }

    public Statement singleStatement(Statement statement) {
        if (statement instanceof BlockStmt block && block.getStatements().size() == 1) {
            return block.getStatement(0);
        }
        return statement;
    }

    public Expression testedExpression(Expression raw) {
        Expression condition = Nodes.unwrap(raw);
        if (condition instanceof MethodCallExpr call && call.getArguments().size() == 1
                && Set.of("startsWith", "endsWith", "equals", "equalsIgnoreCase", "contains", "matches")
                        .contains(call.getNameAsString())) {
            Expression receiver = call.getScope().orElse(null);
            return receiver != null && receiver.isLiteralExpr() ? Nodes.unwrap(call.getArgument(0)) : receiver;
        }
        if (condition instanceof BinaryExpr test) {
            return switch (test.getOperator()) {
                case EQUALS, NOT_EQUALS, LESS, LESS_EQUALS, GREATER, GREATER_EQUALS ->
                        Nodes.unwrap(test.getLeft().isLiteralExpr() ? test.getRight() : test.getLeft());
                default -> null;
            };
        }
        return null;
    }
}
