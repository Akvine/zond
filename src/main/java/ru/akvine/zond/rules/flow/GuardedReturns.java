package ru.akvine.zond.rules.flow;

import static ru.akvine.zond.rules.flow.SmtFormula.*;

import com.github.javaparser.ast.body.CallableDeclaration;
import com.github.javaparser.ast.expr.BinaryExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.stmt.IfStmt;
import com.github.javaparser.ast.stmt.Statement;
import java.util.List;
import java.util.Map;
import ru.akvine.zond.rules.support.Nodes;

/** Частичная компиляция дерева return. Непредставимая ветвь отменяет всю формулу. */
final class GuardedReturns {
    private final Map<String, String> parameters;
    private final String resultType;
    private final SmtFormula reader = new SmtFormula();
    private int budget = 32;

    private GuardedReturns(CallableDeclaration<?> method, String type) {
        resultType = type;
        parameters = new java.util.HashMap<>();
        method.getParameters()
                .forEach(p -> parameters.put(p.getNameAsString(), p.getType().asString()));
    }

    public static SymbolicSummary compile(CallableDeclaration<?> method, List<Statement> body, String type) {
        if ((!INTEGRAL.contains(type) && !"boolean".equals(type))
                || body.isEmpty()
                || !body.getFirst().isIfStmt()) {
            return SymbolicSummary.UNKNOWN;
        }
        Term value = new GuardedReturns(method, type).tree(body, null);
        if (value == null || SymbolicSummary.collect(value, null, 32) > 32) {
            return SymbolicSummary.UNKNOWN;
        }
        return "boolean".equals(type)
                ? SymbolicSummary.of(
                        method, null, new Comparison(value, BinaryExpr.Operator.NOT_EQUALS, new Literal(0, false)))
                : SymbolicSummary.of(method, value, null);
    }

    private Term single(Statement statement, Term next) {
        return tree(statement.isBlockStmt() ? statement.asBlockStmt().getStatements() : List.of(statement), next);
    }

    private Term tree(List<Statement> statements, Term next) {
        Term tail = next;
        for (int i = statements.size() - 1; i >= 0; i--) {
            if (--budget < 0) {
                return null;
            }
            Statement statement = statements.get(i);
            if (statement.isReturnStmt()) {
                Expression expr = statement
                        .asReturnStmt()
                        .getExpression()
                        .map(Nodes::unwrap)
                        .orElse(null);
                if (expr == null) {
                    return null;
                }
                if ("boolean".equals(resultType)) {
                    if (!expr.isBooleanLiteralExpr()) {
                        return null;
                    }
                    tail = new Literal(expr.asBooleanLiteralExpr().getValue() ? 1 : 0, false);
                } else {
                    tail = SymbolicSummary.cast(resultType, reader.read(expr, parameters));
                }
            } else if (statement.isIfStmt()) {
                IfStmt branch = statement.asIfStmt();
                if (!(Nodes.unwrap(branch.getCondition()) instanceof BinaryExpr test)) {
                    return null;
                }
                switch (test.getOperator()) {
                    case LESS, LESS_EQUALS, EQUALS, NOT_EQUALS, GREATER, GREATER_EQUALS -> {}
                    default -> {
                        return null;
                    }
                }
                Fact fact = reader.comparison(test, test.getOperator(), parameters);
                if (fact == null) {
                    return null;
                }
                Term yes = single(branch.getThenStmt(), tail);
                Term no = branch.getElseStmt().isPresent()
                        ? single(branch.getElseStmt().get(), tail)
                        : tail;
                if (yes == null || no == null) {
                    return null;
                }
                tail = new Select((Comparison) fact.condition(), yes, no);
            } else {
                return null;
            }
            if (tail == null || SymbolicSummary.collect(tail, null, 32) > 32) {
                return null;
            }
        }
        return tail;
    }
}
