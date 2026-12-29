package ru.akvine.zond.rules.exceptions;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.BinaryExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.NameExpr;
import com.github.javaparser.ast.expr.ObjectCreationExpr;
import com.github.javaparser.ast.expr.UnaryExpr;
import com.github.javaparser.ast.stmt.BlockStmt;
import com.github.javaparser.ast.stmt.CatchClause;
import com.github.javaparser.ast.stmt.ExpressionStmt;
import com.github.javaparser.ast.stmt.IfStmt;
import com.github.javaparser.ast.stmt.ReturnStmt;
import com.github.javaparser.ast.stmt.Statement;
import com.github.javaparser.ast.stmt.TryStmt;
import java.util.List;
import java.util.Set;
import ru.akvine.zond.rules.support.ConstantValues;
import ru.akvine.zond.rules.support.Evidence;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.Nodes;

/** Отслеживает возврат ошибки строки, накопление таких ошибок и ранний выход вызывающего метода. */
public final class NumericErrorResults {
    private static final Set<String> MAPS = Set.of("HashMap", "LinkedHashMap", "TreeMap");
    private static final Set<String> LISTS = Set.of("ArrayList", "LinkedList");

    public enum Failure {
        UNKNOWN, THROWN, LOCAL_RETURN, NON_NULL, NON_EMPTY
    }

    private NumericErrorResults() {
    }

    public static Failure failure(CatchClause handler) {
        if (NumericGuardFlow.rejects(handler)) {
            return Failure.THROWN;
        }
        if (handler.getParentNode().orElse(null) instanceof TryStmt local && local.getFinallyBlock().isEmpty()
                && local.getCatchClauses().size() == 1 && handler.getBody().getStatements().size() == 1
                && handler.getBody().getStatement(0).isReturnStmt()) {
            // return завершает только данный метод. Его вызывающая сторона продолжит выполнение.
            return Failure.LOCAL_RETURN;
        }
        if (!(handler.getParentNode().orElse(null) instanceof TryStmt attempt)
                || attempt.getFinallyBlock().isPresent() || attempt.getCatchClauses().size() != 1
                || !(attempt.getParentNode().orElse(null) instanceof BlockStmt block)
                || !(block.getParentNode().orElse(null) instanceof MethodDeclaration)) {
            return Failure.UNKNOWN;
        }
        MethodCallExpr add = singleCall(handler.getBody());
        VariableDeclarator errors = collection(add);
        if (add == null || errors == null || !add.getNameAsString().equals("put") || !fresh(errors, MAPS)
                || !(last(block) instanceof IfStmt choice) || !empty(choice.getCondition(), errors)
                || choice.getElseStmt().isEmpty() || !returns(choice.getThenStmt(), true)
                || !returns(choice.getElseStmt().get(), false)) {
            return Failure.UNKNOWN;
        }
        return accumulates(errors, block, choice, "put") ? Failure.NON_NULL : Failure.UNKNOWN;
    }

    public static boolean collects(MethodCallExpr validation, MethodDeclaration method) {
        VariableDeclarator issue = Evidence.assigned(validation).orElse(null);
        if (issue == null || ConstantValues.isReassigned(issue) || method.getBody().isEmpty()
                || !(issue.getParentNode().flatMap(Node::getParentNode).orElse(null) instanceof ExpressionStmt declaration)
                || !(declaration.getParentNode().orElse(null) instanceof BlockStmt branch)
                || branch.getStatements().size() != 2 || branch.getStatement(0) != declaration
                || !(branch.getStatement(1) instanceof IfStmt test) || test.getElseStmt().isPresent()
                || !notNull(test.getCondition(), issue)) {
            return false;
        }
        MethodCallExpr add = singleCall(test.getThenStmt());
        VariableDeclarator errors = collection(add);
        BlockStmt body = method.getBody().get();
        if (errors == null || !fresh(errors, LISTS) || add == null || !add.getNameAsString().equals("add")
                || add.getArguments().size() != 1 || !same(add.getArgument(0), issue)
                || !(last(body) instanceof ReturnStmt result) || result.getExpression().isEmpty()
                || !same(result.getExpression().get(), errors)) {
            return false;
        }
        return accumulates(errors, body, result, "add");
    }

    public static boolean stopsOnErrors(MethodCallExpr check, MethodCallExpr use) {
        VariableDeclarator errors = Evidence.assigned(check).orElse(null);
        if (errors == null || ConstantValues.isReassigned(errors)
                || !(errors.getParentNode().flatMap(Node::getParentNode).orElse(null) instanceof ExpressionStmt assignment)
                || !(assignment.getParentNode().orElse(null) instanceof BlockStmt body)) {
            return false;
        }
        for (int i = 1; i < body.getStatements().size(); i++) {
            if (body.getStatement(i - 1) != assignment) {
                continue;
            }
            if (!(body.getStatement(i) instanceof IfStmt guard)
                    || !(Nodes.unwrap(guard.getCondition()) instanceof UnaryExpr negative)
                    || negative.getOperator() != UnaryExpr.Operator.LOGICAL_COMPLEMENT
                    || !empty(negative.getExpression(), errors) || !Evidence.before(guard, use)) {
                return false;
            }
            Statement rejection = single(guard.getThenStmt());
            return rejection instanceof ReturnStmt || rejection != null && rejection.isThrowStmt();
        }
        return false;
    }

    private static boolean accumulates(VariableDeclarator errors, BlockStmt body, Statement result, String method) {
        if (body.findFirst(ReturnStmt.class, statement -> statement != result && !Nodes.isInside(statement, result)
                && !Nodes.isInNestedScope(statement, body)).isPresent()) {
            return false;
        }
        for (NameExpr use : body.findAll(NameExpr.class)) {
            if (!same(use, errors) || Nodes.isInside(use, result)) {
                continue;
            }
            if (!(use.getParentNode().orElse(null) instanceof MethodCallExpr call)
                    || call.getScope().orElse(null) != use || !call.getNameAsString().equals(method)) {
                return false;
            }
        }
        return true;
    }

    private static boolean returns(Statement branch, boolean nullValue) {
        if (!(single(branch) instanceof ReturnStmt result) || result.getExpression().isEmpty()) {
            return false;
        }
        Expression value = Nodes.unwrap(result.getExpression().get());
        return nullValue ? value.isNullLiteralExpr() : value.isObjectCreationExpr();
    }

    private static boolean fresh(VariableDeclarator variable, Set<String> implementations) {
        return !ConstantValues.isReassigned(variable) && variable.getInitializer().orElse(null) instanceof ObjectCreationExpr init
                && implementations.contains(init.getType().getNameAsString()) && init.getAnonymousClassBody().isEmpty();
    }

    private static boolean same(Expression value, VariableDeclarator variable) {
        return Nodes.unwrap(value) instanceof NameExpr name && name.getNameAsString().equals(variable.getNameAsString())
                && LocalTypes.findDeclaration(name).orElse(null) == variable;
    }

    private static boolean notNull(Expression expression, VariableDeclarator variable) {
        return Nodes.unwrap(expression) instanceof BinaryExpr relation && relation.getOperator() == BinaryExpr.Operator.NOT_EQUALS
                && (relation.getLeft().isNullLiteralExpr() && same(relation.getRight(), variable)
                || relation.getRight().isNullLiteralExpr() && same(relation.getLeft(), variable));
    }

    private static boolean empty(Expression expression, VariableDeclarator errors) {
        return Nodes.unwrap(expression) instanceof MethodCallExpr test && test.getNameAsString().equals("isEmpty")
                && test.getArguments().isEmpty() && collection(test) == errors;
    }

    private static VariableDeclarator collection(MethodCallExpr site) {
        return site == null ? null : site.getScope().flatMap(LocalTypes::stableLocal).orElse(null);
    }

    private static MethodCallExpr singleCall(Statement statement) {
        return single(statement) instanceof ExpressionStmt action && action.getExpression() instanceof MethodCallExpr call
                ? call : null;
    }

    private static Statement last(BlockStmt block) {
        List<Statement> statements = block.getStatements();
        return statements.isEmpty() ? null : statements.getLast();
    }

    private static Statement single(Statement statement) {
        if (statement instanceof BlockStmt block) {
            return block.getStatements().size() == 1 ? block.getStatement(0) : null;
        }
        return statement;
    }
}
