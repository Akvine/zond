package ru.akvine.zond.rules.performance;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.FieldDeclaration;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.Parameter;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.AssignExpr;
import com.github.javaparser.ast.expr.BinaryExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.LambdaExpr;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.UnaryExpr;
import com.github.javaparser.ast.stmt.BlockStmt;
import com.github.javaparser.ast.stmt.IfStmt;
import com.github.javaparser.ast.stmt.ReturnStmt;
import com.github.javaparser.ast.stmt.Statement;
import ru.akvine.zond.rules.support.Evidence;
import ru.akvine.zond.rules.support.LibraryTypes;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.Nodes;

/** Определяет, пропускается ли именно этот запрос метаданных при попадании в кэш. */
public final class ReflectionCache {
    private ReflectionCache() {
    }

    public static boolean guards(MethodDeclaration method, MethodCallExpr scan) {
        Expression key = scan.getNameAsString().equals("getBeanInfo") && !scan.getArguments().isEmpty()
                ? scan.getArgument(0) : scan.getScope().orElse(null);
        if (key == null) {
            return false;
        }
        for (MethodCallExpr lookup : method.findAll(MethodCallExpr.class)) {
            if (lookup.getScope().isEmpty() || lookup.getArguments().isEmpty()
                    || !Evidence.named(lookup, "computeIfAbsent", "get", "getIfPresent", "containsKey")) {
                continue;
            }
            Node cache = LocalTypes.findDeclaration(lookup.getScope().get()).orElse(null);
            if (!persistent(cache) || invalidated(method, cache)) {
                continue;
            }
            if (lookup.getNameAsString().equals("computeIfAbsent")) {
                if (lookup.getArguments().size() == 2 && Nodes.unwrap(lookup.getArgument(1)) instanceof LambdaExpr load
                        && load.getParameters().size() == 1 && Nodes.isInside(scan, load.getBody())
                        && load.getBody().findFirst(ReturnStmt.class, statement -> statement.getExpression()
                        .map(Nodes::unwrap).filter(Expression::isNullLiteralExpr).isPresent()).isEmpty()
                        && (same(key, lookup.getArgument(0))
                        || LocalTypes.findDeclaration(key).orElse(null) == load.getParameter(0))) {
                    return true;
                }
            } else if (same(key, lookup.getArgument(0)) && Evidence.before(lookup, scan)
                    && onMiss(method, lookup, scan)) {
                return true;
            }
        }
        return false;
    }

    private static boolean persistent(Node cache) {
        if (!(cache instanceof Parameter) && !(cache instanceof VariableDeclarator variable
                && variable.getParentNode().orElse(null) instanceof FieldDeclaration)) {
            return false;
        }
        String type = LibraryTypes.declarationType(cache).map(LocalTypes::typeName).orElse("");
        return type.endsWith("Map") || type.endsWith("Cache") || type.equals("ClassValue");
    }

    private static boolean invalidated(MethodDeclaration method, Node cache) {
        if (method.findFirst(AssignExpr.class, write ->
                LocalTypes.findDeclaration(write.getTarget()).orElse(null) == cache).isPresent()) {
            return true;
        }
        return method.findFirst(MethodCallExpr.class, call -> Evidence.named(call, "clear", "remove", "invalidate",
                "invalidateAll") && call.getScope().flatMap(LocalTypes::findDeclaration).orElse(null) == cache).isPresent();
    }

    private static boolean same(Expression key, Expression argument) {
        Node source = LocalTypes.findDeclaration(key).orElse(null);
        if (source != null) {
            return source == LocalTypes.findDeclaration(argument).orElse(null);
        }
        return Nodes.unwrap(key).equals(Nodes.unwrap(argument));
    }

    private static boolean onMiss(MethodDeclaration method, MethodCallExpr lookup, MethodCallExpr scan) {
        VariableDeclarator hit = Evidence.assigned(lookup).orElse(null);
        for (IfStmt guard : method.findAll(IfStmt.class)) {
            Expression test = Nodes.unwrap(guard.getCondition());
            boolean missing;
            if (lookup.getNameAsString().equals("containsKey")) {
                missing = test instanceof UnaryExpr unary && unary.getOperator() == UnaryExpr.Operator.LOGICAL_COMPLEMENT;
                Expression compared = missing ? Nodes.unwrap(test.asUnaryExpr().getExpression()) : test;
                if (compared != lookup) {
                    continue;
                }
            } else if (test instanceof BinaryExpr comparison
                    && (comparison.getOperator() == BinaryExpr.Operator.EQUALS
                    || comparison.getOperator() == BinaryExpr.Operator.NOT_EQUALS)) {
                Expression value = comparison.getLeft().isNullLiteralExpr() ? comparison.getRight()
                        : comparison.getRight().isNullLiteralExpr() ? comparison.getLeft() : null;
                if (value == null || Nodes.unwrap(value) != lookup
                        && (hit == null || LocalTypes.findDeclaration(value).orElse(null) != hit)) {
                    continue;
                }
                if (hit != null && method.findFirst(AssignExpr.class, write ->
                        LocalTypes.findDeclaration(write.getTarget()).orElse(null) == hit
                                && Evidence.between(lookup, write, guard)).isPresent()) {
                    continue;
                }
                missing = comparison.getOperator() == BinaryExpr.Operator.EQUALS;
            } else {
                continue;
            }
            if (missing && Nodes.isInside(scan, guard.getThenStmt()) || !missing
                    && guard.getElseStmt().filter(other -> Nodes.isInside(scan, other)).isPresent()) {
                return true;
            }
            if (!missing && returns(guard.getThenStmt()) && Evidence.before(guard, scan)
                    && guard.getParentNode().orElse(null) instanceof BlockStmt block && Nodes.isInside(scan, block)) {
                return true;
            }
        }
        return false;
    }

    private static boolean returns(Statement statement) {
        if (statement instanceof BlockStmt block && !block.getStatements().isEmpty()) {
            return block.getStatements().getLast().orElseThrow().isReturnStmt();
        }
        return statement.isReturnStmt();
    }
}
