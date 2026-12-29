package ru.akvine.zond.rules.support;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.TypeDeclaration;
import com.github.javaparser.ast.expr.AssignExpr;
import com.github.javaparser.ast.expr.LambdaExpr;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.ObjectCreationExpr;
import com.github.javaparser.ast.expr.UnaryExpr;

import java.util.Set;

/** Ограниченная проверка повторно вычисляемого ключа. Чтение счётчика с изменением сюда не относится. */
public final class MapKeyExpressions {
    private static final Set<String> STRING_OPERATIONS = Set.of("concat", "strip", "trim", "replace",
            "substring", "toLowerCase", "toUpperCase", "intern", "length", "charAt");
    private static final Set<String> ACCESSORS = Set.of("get", "getKey", "getValue", "getId", "getUuid");
    private static final Set<String> NUMERIC_READS = Set.of("intValue", "longValue", "shortValue", "byteValue");

    private MapKeyExpressions() {
    }

    public static boolean repeatable(MethodCallExpr call) {
        String name = call.getNameAsString();
        if (conversion(call)) {
            return true;
        }
        MethodDeclaration method = Types.declaration(call).orElse(null);
        if (method == null && (call.getScope().isEmpty() || call.getScope().orElseThrow().isThisExpr())
                && Nodes.enclosingCallable(call).flatMap(Node::getParentNode).orElse(null) instanceof TypeDeclaration<?> owner) {
            method = MethodCalls.findCallee(call, owner).orElse(null);
        }
        if (method != null && method.getBody().isPresent()) {
            return simpleBody(method);
        }
        return call.getScope().isPresent() && (ACCESSORS.contains(name)
                || name.startsWith("get") && name.length() > 3 && Character.isUpperCase(name.charAt(3))
                && !name.startsWith("getAnd") && !name.startsWith("getNext") && call.getArguments().isEmpty());
    }

    public static boolean conversion(MethodCallExpr call) {
        if (call.getScope().isEmpty()) {
            return false;
        }
        String name = call.getNameAsString();
        if (NUMERIC_READS.contains(name) && call.getArguments().isEmpty()) {
            return true;
        }
        return STRING_OPERATIONS.contains(name)
                && LocalTypes.typeOf(call.getScope().orElseThrow()).filter("String"::equals).isPresent()
                || (name.equals("join") || name.equals("valueOf")) && LibrarySymbols.on(call, "java.lang.String");
    }

    public static boolean simpleBody(MethodDeclaration method) {
        if (method.getBody().isEmpty() || method.getBody().orElseThrow().getStatements().size() > 6) {
            return false;
        }
        return method.getBody().orElseThrow().findFirst(Node.class, node ->
                node instanceof AssignExpr || node instanceof ObjectCreationExpr || node instanceof LambdaExpr
                        || node instanceof UnaryExpr unary && switch (unary.getOperator()) {
                            case PREFIX_DECREMENT, PREFIX_INCREMENT, POSTFIX_INCREMENT, POSTFIX_DECREMENT -> true;
                            default -> false;
                        }
                        || node instanceof MethodCallExpr call && !conversion(call) && !join(call)).isEmpty();
    }

    public static boolean join(MethodCallExpr call) {
        return switch (call.getNameAsString()) {
            case "stream" -> LibrarySymbols.on(call, "java.util.Arrays");
            case "joining" -> LibrarySymbols.on(call, "java.util.stream.Collectors");
            case "collect" -> call.getArguments().size() == 1
                    && call.getArgument(0) instanceof MethodCallExpr factory
                    && factory.getNameAsString().equals("joining");
            default -> false;
        };
    }
}
