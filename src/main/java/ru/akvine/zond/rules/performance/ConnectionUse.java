package ru.akvine.zond.rules.performance;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.CastExpr;
import com.github.javaparser.ast.expr.EnclosedExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.NameExpr;
import com.github.javaparser.ast.expr.VariableDeclarationExpr;
import com.github.javaparser.ast.stmt.ExpressionStmt;
import com.github.javaparser.ast.stmt.ReturnStmt;
import ru.akvine.zond.rules.support.ConstantValues;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.Nodes;
import ru.akvine.zond.rules.support.UrlOrigins;

import java.util.Set;

/** openConnection готовит объект. Реальная работа начинается при connect или чтении ответа. */
public final class ConnectionUse {
    private static final Set<String> CONFIGURATION = Set.of("setConnectTimeout", "setReadTimeout",
            "setRequestMethod", "setRequestProperty", "addRequestProperty", "setDoInput", "setDoOutput",
            "setUseCaches", "setAllowUserInteraction", "setIfModifiedSince", "setDefaultUseCaches",
            "setInstanceFollowRedirects", "setFixedLengthStreamingMode", "setChunkedStreamingMode",
            "getURL", "getReadTimeout", "getConnectTimeout", "getDoInput", "getDoOutput", "getRequestMethod",
            "getRequestProperty", "getRequestProperties", "getUseCaches", "disconnect");

    private ConnectionUse() {
    }

    public static boolean mayConnect(MethodCallExpr request, Node entry) {
        if (!request.getNameAsString().equals("openConnection") || !UrlOrigins.opensUrl(request)) {
            return true;
        }
        Node scope = Nodes.enclosingCallable(request).orElse(null);
        return scope == null || consumes(request, scope, entry, 6);
    }

    public static boolean consumes(Expression input, Node scope, Node entry, int depth) {
        Expression value = input;
        while (value.getParentNode().orElse(null) instanceof CastExpr
                || value.getParentNode().orElse(null) instanceof EnclosedExpr) {
            value = (Expression) value.getParentNode().orElseThrow();
        }
        Node parent = value.getParentNode().orElse(null);
        if (parent instanceof ExpressionStmt) {
            return false;
        }
        if (parent instanceof ReturnStmt && entry instanceof MethodCallExpr use
                && !Nodes.isInside(entry, scope) && depth > 0) {
            Node caller = Nodes.enclosingCallable(use).orElse(null);
            if (caller != null && scope instanceof MethodDeclaration factory
                    && use.getNameAsString().equals(factory.getNameAsString())) {
                return consumes(use, caller, use, depth - 1);
            }
        }
        if (parent instanceof MethodCallExpr call) {
            if (call.getScope().orElse(null) == value) {
                return !CONFIGURATION.contains(call.getNameAsString());
            }
            return !NetworkLoopContext.collectionWrite(call);
        }
        if (parent instanceof VariableDeclarator local && local.getParentNode().orElse(null)
                instanceof VariableDeclarationExpr && depth > 0 && !ConstantValues.isReassigned(local)) {
            return scope.findFirst(NameExpr.class, name -> local.getNameAsString().equals(name.getNameAsString())
                    && LocalTypes.findDeclaration(name).orElse(null) == local
                    && !ConstantValues.isUnreachable(name, null)
                    && consumes(name, scope, entry, depth - 1)).isPresent();
        }
        return true;
    }
}
