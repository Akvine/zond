package ru.akvine.zond.rules.flow;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.expr.ArrayAccessExpr;
import com.github.javaparser.ast.expr.BinaryExpr;
import com.github.javaparser.ast.expr.ConditionalExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.UnaryExpr;
import com.github.javaparser.ast.stmt.BlockStmt;
import com.github.javaparser.ast.stmt.IfStmt;
import com.github.javaparser.ast.stmt.ForStmt;
import com.github.javaparser.ast.stmt.ReturnStmt;
import com.github.javaparser.ast.stmt.Statement;
import ru.akvine.zond.rules.support.Guards;
import ru.akvine.zond.rules.support.Nodes;

import java.util.List;
import java.util.Optional;

/** Связывает проверку вызывающего кода с конкретной веткой возврата null. */
public final class NullableResultGuards {
    public record Selection(Expression condition, boolean whenTrue, Expression value) {
    }

    private NullableResultGuards() {
    }

    public static boolean excludesNull(MethodCallExpr read, FlowInterpreter.Host host) {
        if (read.getScope().isEmpty() || read.getArguments().size() > 1
                || !FlowAccessPaths.simpleReceiver(read)) {
            return false;
        }
        MethodDeclaration source = host.accessorTarget(read);
        Selection selection = source == null ? null : selection(source);
        if (selection == null || !elementRead(selection.value())) {
            return false;
        }
        return Guards.isProven(read, (test, truth) -> truth && (read.getArguments().isEmpty()
                ? matchesPresence(read, test, source, selection, host)
                : matchesBound(read, test, source, selection, host)), ignored -> false);
    }

    private static Selection selection(MethodDeclaration method) {
        if (method.getBody().isEmpty()) {
            return null;
        }
        List<Statement> statements = method.getBody().orElseThrow().getStatements();
        if (statements.size() == 1 && returned(statements.getFirst()) instanceof ConditionalExpr choice) {
            Expression success = Nodes.unwrap(choice.getThenExpr());
            Expression failure = Nodes.unwrap(choice.getElseExpr());
            if (success.isNullLiteralExpr() != failure.isNullLiteralExpr()) {
                return new Selection(Nodes.unwrap(choice.getCondition()), failure.isNullLiteralExpr(),
                        success.isNullLiteralExpr() ? failure : success);
            }
        }
        if (statements.size() == 2 && statements.getFirst() instanceof IfStmt branch
                && branch.getElseStmt().isEmpty()) {
            Expression exit = returned(branch.getThenStmt());
            Expression value = returned(statements.getLast());
            if (exit != null && exit.isNullLiteralExpr() && value != null) {
                return new Selection(Nodes.unwrap(branch.getCondition()), false, value);
            }
        }
        return null;
    }

    private static Expression returned(Statement statement) {
        if (statement instanceof BlockStmt block && block.getStatements().size() == 1) {
            statement = block.getStatement(0);
        }
        return statement instanceof ReturnStmt result ? result.getExpression().map(Nodes::unwrap).orElse(null) : null;
    }

    private static boolean elementRead(Expression expression) {
        return expression instanceof ArrayAccessExpr || expression instanceof MethodCallExpr call
                && call.getNameAsString().equals("get") && call.getArguments().size() == 1;
    }

    private static boolean matchesPresence(MethodCallExpr read, Expression test, MethodDeclaration source,
                                           Selection selection, FlowInterpreter.Host host) {
        if (!(test instanceof MethodCallExpr check) || !check.getArguments().isEmpty()
                || !check.getScope().equals(read.getScope()) || !check.getNameAsString().startsWith("has")) {
            return false;
        }
        Expression expected = selection.condition();
        if (!selection.whenTrue()) {
            if (!(expected instanceof UnaryExpr unary) || unary.getOperator() != UnaryExpr.Operator.LOGICAL_COMPLEMENT) {
                return false;
            }
            expected = Nodes.unwrap(unary.getExpression());
        }
        MethodDeclaration predicate = host.accessorTarget(check);
        if (predicate == null || !sameOwner(source, predicate) || !unchanged(check, read, null)) {
            return false;
        }
        if (expected instanceof MethodCallExpr method && method.getScope().isEmpty()
                && method.getArguments().isEmpty() && method.getNameAsString().equals(predicate.getNameAsString())) {
            return true;
        }
        return expected.equals(singleReturn(predicate));
    }

    private static boolean matchesBound(MethodCallExpr read, Expression test, MethodDeclaration source,
                                        Selection selection, FlowInterpreter.Host host) {
        if (!(test instanceof BinaryExpr comparison) || comparison.getOperator() != BinaryExpr.Operator.LESS
                || !read.getArgument(0).isNameExpr() || !read.getArgument(0).equals(comparison.getLeft())
                || source.getParameters().size() != 1 || !(selection.condition() instanceof BinaryExpr limit)
                || !limit.getLeft().isNameExpr()
                || !limit.getLeft().asNameExpr().getNameAsString().equals(source.getParameter(0).getNameAsString())) {
            return false;
        }
        Expression threshold = limit.getRight();
        if (!selection.whenTrue() && limit.getOperator() == BinaryExpr.Operator.GREATER
                && threshold instanceof BinaryExpr minus && minus.getOperator() == BinaryExpr.Operator.MINUS
                && minus.getRight().isIntegerLiteralExpr() && minus.getRight().asIntegerLiteralExpr().getValue().equals("1")) {
            threshold = minus.getLeft();
        } else if (limit.getOperator() != (selection.whenTrue()
                ? BinaryExpr.Operator.LESS : BinaryExpr.Operator.GREATER_EQUALS)) {
            return false;
        }
        if (!(comparison.getRight() instanceof MethodCallExpr size) || !size.getArguments().isEmpty()
                || !size.getScope().equals(read.getScope())) {
            return false;
        }
        MethodDeclaration sizeMethod = host.accessorTarget(size);
        return sizeMethod != null && sameOwner(source, sizeMethod) && threshold.equals(singleReturn(sizeMethod))
                && unchanged(size, read, read.getArgument(0).asNameExpr().getNameAsString());
    }

    private static boolean sameOwner(MethodDeclaration first, MethodDeclaration second) {
        return first.getParentNode().orElse(null) == second.getParentNode().orElse(null);
    }

    private static Expression singleReturn(MethodDeclaration method) {
        Optional<BlockStmt> body = method.getBody();
        if (body.isEmpty() || body.get().getStatements().size() != 1) {
            return null;
        }
        return returned(body.get().getStatement(0));
    }

    private static boolean unchanged(MethodCallExpr check, MethodCallExpr read, String index) {
        Node common = check.getParentNode().orElse(null);
        while (common != null && !common.isAncestorOf(read)) {
            common = common.getParentNode().orElse(null);
        }
        if (common == null || check.getEnd().isEmpty() || read.getBegin().isEmpty()) {
            return false;
        }
        Expression receiver = read.getScope().orElseThrow();
        List<Expression> updates = common instanceof ForStmt loop ? loop.getUpdate() : List.of();
        return common.findFirst(Expression.class, expression -> {
            if (updates.stream().anyMatch(update -> update == expression || update.isAncestorOf(expression))) {
                return false;
            }
            if (expression.getBegin().isEmpty() || !expression.getBegin().get().isAfter(check.getEnd().get())
                    || !expression.getBegin().get().isBefore(read.getBegin().get())) {
                return false;
            }
            if (expression instanceof MethodCallExpr call) {
                return call.getScope().filter(receiver::equals).isPresent()
                        || call.getArguments().stream().anyMatch(receiver::equals);
            }
            if (expression.isAssignExpr()) {
                Expression target = expression.asAssignExpr().getTarget();
                return receiver.equals(target) || index != null && target.isNameExpr()
                        && target.asNameExpr().getNameAsString().equals(index);
            }
            return expression instanceof UnaryExpr unary && index != null && unary.getExpression().isNameExpr()
                    && unary.getExpression().asNameExpr().getNameAsString().equals(index);
        }).isEmpty();
    }
}
