package ru.akvine.zond.rules.support;

import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.LambdaExpr;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.type.Type;

import java.util.Set;

/** Успешные чтения с обязательным результатом и мапперы примитивных столбцов JDBC. */
public final class JdbcReadResults {
    private static final Set<String> PRIMITIVES = Set.of("getBoolean", "getByte", "getShort", "getInt", "getLong",
            "getFloat", "getDouble", "wasNull");

    private JdbcReadResults() {
    }

    public static boolean notNull(MethodCallExpr call) {
        if (call.getScope().isEmpty()) {
            return false;
        }
        Expression scope = LocalTypes.initialExpression(call.getScope().get());
        if (Evidence.named(call, "single", "singleValue", "optional",
                "optionalValue", "list", "listOfRows", "singleColumn", "singleRow", "set")
                && JdbcClientCall.of(call) != null) {
            return true;
        }
        if (Evidence.named(call, "queryForObject")) {
            return mappedPrimitive(call);
        }
        return Evidence.named(call, "getFirst", "getLast", "get") && scope instanceof MethodCallExpr query
                && query.getNameAsString().equals("query") && mappedPrimitive(query);
    }

    public static String scalarType(Expression value) {
        if (!(Nodes.unwrap(value) instanceof MethodCallExpr call) || !call.getNameAsString().equals("queryForObject")
                || call.getScope().filter(JdbcBatches::hasSpringContract).isEmpty()) {
            return "";
        }
        int index = JdbcBatches.isNamedTemplate(call.getScope().get()) ? 2 : 1;
        if (call.getArguments().size() <= index || !call.getArgument(index).isClassExpr()) {
            return "";
        }
        Type type = call.getArgument(index).asClassExpr().getType();
        String name = LocalTypes.typeName(type);
        return LibraryTypes.compatible(type, "java.lang." + name) ? name : "";
    }

    public static boolean mappedPrimitive(MethodCallExpr call) {
        if (!DatabaseExecution.executes(call)) {
            return false;
        }
        for (Expression argument : call.getArguments()) {
            if (!(argument instanceof LambdaExpr lambda) || lambda.getParameters().size() != 2) {
                continue;
            }
            Expression value = IterationMemo.result(lambda);
            if (value instanceof MethodCallExpr getter && PRIMITIVES.contains(getter.getNameAsString())
                    && getter.getScope().flatMap(LocalTypes::findDeclaration).orElse(null) == lambda.getParameter(0)) {
                return true;
            }
        }
        return false;
    }
}
