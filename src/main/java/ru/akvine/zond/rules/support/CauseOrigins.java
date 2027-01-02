package ru.akvine.zond.rules.support;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.Parameter;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.ObjectCreationExpr;
import com.github.javaparser.ast.stmt.CatchClause;
import com.github.javaparser.ast.stmt.ThrowStmt;
import com.github.javaparser.ast.stmt.TryStmt;

import java.util.List;
import java.util.Set;

/** Для getCause() различаем пустую причину, переданный объект и неизвестное состояние внешнего исключения. */
public final class CauseOrigins {
    public enum State {
        EMPTY, PRESENT, UNKNOWN
    }

    private static final Set<String> STANDARD = Set.of(
            "Throwable", "Exception", "RuntimeException", "IllegalStateException", "IllegalArgumentException",
            "NullPointerException", "UnsupportedOperationException", "ArithmeticException", "IOException",
            "IndexOutOfBoundsException", "ClassCastException", "NumberFormatException");

    private CauseOrigins() {
    }

    public static boolean mayBeEmpty(CatchClause clause) {
        if (!clause.getParameter().getType().isClassOrInterfaceType()) {
            return false;
        }
        String name = clause.getParameter().getType().asClassOrInterfaceType().getNameAsString();
        String owner = (name.equals("IOException") ? "java.io." : "java.lang.") + name;
        if (!STANDARD.contains(name) || !LibraryTypes.compatible(clause.getParameter().getType(), owner)) {
            return false;
        }
        if (clause.getParentNode().orElse(null) instanceof TryStmt attempt
                && attempt.getTryBlock().getStatements().size() == 1
                && attempt.getTryBlock().getStatement(0) instanceof ThrowStmt thrown
                && LocalTypes.initialExpression(thrown.getExpression()) instanceof ObjectCreationExpr created) {
            return initial(created) == State.EMPTY;
        }
        return true;
    }

    public static boolean readsCause(Expression value) {
        return value instanceof MethodCallExpr call && call.getNameAsString().equals("getCause")
                && call.getArguments().isEmpty() && call.getScope().isPresent();
    }

    public static boolean emptyAtCreation(ObjectCreationExpr created) {
        return initial(created) == State.EMPTY;
    }

    public static State initial(ObjectCreationExpr created) {
        String type = created.getType().getNameAsString();
        if (!STANDARD.contains(type) || created.getAnonymousClassBody().isPresent()) {
            return State.UNKNOWN;
        }
        String expected = (type.equals("IOException") ? "java.io." : "java.lang.") + type;
        if (!LibraryTypes.isType(created.getType(), expected)) {
            return State.UNKNOWN;
        }
        List<Expression> args = created.getArguments();
        if (args.isEmpty() || args.size() == 1 && LocalTypes.typeOf(args.getFirst()).filter("String"::equals).isPresent()) {
            return State.EMPTY;
        }
        if (args.size() > 2) {
            return State.UNKNOWN;
        }
        return argument(args.getLast());
    }

    public static State argument(Expression input) {
        Expression value = LocalTypes.initialExpression(input);
        while (value.isCastExpr()) {
            value = Nodes.unwrap(value.asCastExpr().getExpression());
        }
        if (value.isNullLiteralExpr()) {
            return State.EMPTY;
        }
        if (value.isObjectCreationExpr() || LocalTypes.findDeclaration(value)
                .filter(Parameter.class::isInstance)
                .filter(parameter -> parameter.getParentNode().orElse(null) instanceof CatchClause).isPresent()) {
            return State.PRESENT;
        }
        return State.UNKNOWN;
    }

    public static State read(MethodCallExpr getter) {
        Expression receiver = getter.getScope().orElseThrow();
        LocalDefinitions definitions = new LocalDefinitions(getter);
        Expression source = definitions.source(receiver);
        if (source instanceof MethodCallExpr init && initializes(init)) {
            return argument(init.getArgument(0));
        }
        ObjectCreationExpr allocation = allocation(source);
        if (allocation == null) {
            return State.UNKNOWN;
        }
        State result = initial(allocation);
        if (result != State.EMPTY || allocation == receiver || Nodes.isInside(allocation, receiver)) {
            return result;
        }
        Node scope = Nodes.enclosingCallable(getter).orElse(null);
        if (scope == null || Nodes.isInNestedScope(getter, scope)) {
            return State.UNKNOWN;
        }
        for (MethodCallExpr action : scope.findAll(MethodCallExpr.class)) {
            if (action == getter || !Evidence.between(allocation, action, getter) || Nodes.isInNestedScope(action, scope)
                    || ConstantValues.isUnreachable(action, scope)) {
                continue;
            }
            if (initializes(action) && action.getScope().filter(scopeValue ->
                    allocation(definitions.source(scopeValue)) == allocation).isPresent()) {
                return argument(action.getArgument(0)) == State.EMPTY ? State.EMPTY : State.UNKNOWN;
            }
            if (action.getArguments().stream().anyMatch(arg -> arg.isNameExpr()
                    && allocation(definitions.source(arg)) == allocation)) {
                return State.UNKNOWN;
            }
        }
        return State.EMPTY;
    }

    public static boolean initializes(MethodCallExpr method) {
        return method.getNameAsString().equals("initCause") && method.getArguments().size() == 1;
    }

    public static ObjectCreationExpr allocation(Expression value) {
        if (value instanceof ObjectCreationExpr created) {
            return created;
        }
        if (value.isNameExpr() && LocalTypes.findDeclaration(value).orElse(null) instanceof Parameter parameter
                && parameter.getParentNode().orElse(null) instanceof CatchClause clause
                && clause.getParentNode().orElse(null) instanceof TryStmt attempt
                && attempt.getResources().isEmpty() && attempt.getTryBlock().getStatements().size() == 1
                && attempt.getTryBlock().getStatement(0) instanceof ThrowStmt thrown
                && Nodes.unwrap(thrown.getExpression()) instanceof ObjectCreationExpr created) {
            return created;
        }
        return null;
    }
}
