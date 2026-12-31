package ru.akvine.zond.rules.performance;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.Parameter;
import com.github.javaparser.ast.body.TypeDeclaration;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.ObjectCreationExpr;
import com.github.javaparser.ast.stmt.BlockStmt;
import com.github.javaparser.ast.stmt.Statement;
import ru.akvine.zond.rules.support.ConstantValues;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.MethodCalls;
import ru.akvine.zond.rules.support.Nodes;
import ru.akvine.zond.rules.support.Types;

/** Разворачивает простую операцию с известной реализацией и связывает формальные параметры с аргументами. */
public record AccumulatorCall(MethodCallExpr site, MethodDeclaration helper, MethodCallExpr operation) {
    public static MethodDeclaration implementation(MethodCallExpr call) {
        MethodDeclaration method;
        if ((call.getScope().isEmpty() || call.getScope().get().isThisExpr())
                && Nodes.enclosingCallable(call).flatMap(Node::getParentNode).orElse(null) instanceof TypeDeclaration<?> owner) {
            method = MethodCalls.findCallee(call, owner).orElse(null);
        } else {
            method = Types.declaration(call).orElse(null);
        }
        if (method == null || method.getParameters().size() != call.getArguments().size()
                || method.getBody().isEmpty() || !(method.isStatic() || method.isPrivate() || method.isFinal())) {
            return null;
        }
        for (Parameter parameter : method.getParameters()) {
            if (parameter.isVarArgs() || ConstantValues.isReassigned(parameter)) {
                return null;
            }
        }
        return method;
    }

    public static Expression expression(MethodDeclaration method, boolean result) {
        BlockStmt body = method.getBody().orElseThrow();
        if (body.getStatements().size() != 1) {
            return null;
        }
        Statement only = body.getStatement(0);
        if (only.isReturnStmt()) {
            return only.asReturnStmt().getExpression().map(Nodes::unwrap).orElse(null);
        }
        return !result && only.isExpressionStmt() ? Nodes.unwrap(only.asExpressionStmt().getExpression()) : null;
    }

    public static Snapshot snapshot(MethodCallExpr call) {
        if (call.getArguments().isEmpty() || call.getArguments().stream().noneMatch(Expression::isNameExpr)) {
            return null;
        }
        MethodDeclaration method = implementation(call);
        if (method == null) {
            return null;
        }
        Expression value = expression(method, true);
        Snapshot copy = value instanceof ObjectCreationExpr object ? Snapshot.of(object)
                : value instanceof MethodCallExpr invocation ? Snapshot.of(invocation) : null;
        if (copy == null) {
            return null;
        }
        Expression source = new AccumulatorCall(call, method, null).actual(copy.source());
        return source == copy.source() ? null : new Snapshot(call, Snapshot.root(source), copy.kind());
    }

    public static AccumulatorCall mutation(MethodCallExpr call, AccumulatorLoop loop) {
        if (call.getArguments().isEmpty() || call.getArguments().stream()
                .noneMatch(value -> loop.refersTo(LocalTypes.aliasReference(value)))) {
            return null;
        }
        MethodDeclaration method = implementation(call);
        if (method == null || !(expression(method, false) instanceof MethodCallExpr operation)) {
            return null;
        }
        return new AccumulatorCall(call, method, operation);
    }

    public Expression actual(Expression value) {
        if (helper != null) {
            Node declaration = LocalTypes.findDeclaration(value).orElse(null);
            for (int i = 0; i < helper.getParameters().size(); i++) {
                if (declaration == helper.getParameter(i)) {
                    return site.getArgument(i);
                }
            }
        }
        return value;
    }

    public Expression argument(int position) {
        return actual(operation.getArgument(position));
    }

    public boolean receiver(AccumulatorLoop loop) {
        Expression target = Snapshot.receiver(operation);
        return target != null && loop.refersTo(Snapshot.root(actual(target)));
    }
}
