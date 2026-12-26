package ru.akvine.zond.rules.support;

import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.ObjectCreationExpr;

import java.sql.Types;
import java.util.Optional;
import java.util.Set;

/** Условия, при которых StatementCreatorUtils устанавливает NULL без запроса типа у драйвера. */
public enum JdbcParameterType {
    EXPLICIT, OTHER, UNKNOWN;

    private static final Set<String> PRIMITIVES = Set.of(
            "boolean", "byte", "short", "int", "long", "float", "double", "char");

    public static JdbcParameterType of(Expression expression) {
        Expression type = JdbcBatchRows.initial(expression);
        String name = type.isFieldAccessExpr() ? type.asFieldAccessExpr().getNameAsString()
                : type.isNameExpr() ? type.asNameExpr().getNameAsString() : "";
        if ("TYPE_UNKNOWN".equals(name) || "MIN_VALUE".equals(name)) {
            return UNKNOWN;
        }
        if ("OTHER".equals(name)) {
            return OTHER;
        }
        if (type.isFieldAccessExpr() || type.isNameExpr()) {
            return EXPLICIT;
        }
        Long code = ConstantOperations.number(type);
        if (code != null && code == Integer.MIN_VALUE) {
            return UNKNOWN;
        }
        return code != null && code == Types.OTHER ? OTHER : EXPLICIT;
    }

    public static Optional<ObjectCreationExpr> wrapper(Expression value) {
        return JdbcBatchRows.initial(value).toObjectCreationExpr()
                .filter(object -> object.getType().getNameAsString().equals("SqlParameterValue")
                        && object.getArguments().size() >= 2);
    }

    public static boolean mayNeedMetadata(Expression expression, JdbcParameterType type, boolean named) {
        Expression value = JdbcBatchRows.initial(expression);
        Optional<ObjectCreationExpr> wrapper = wrapper(value);
        if (wrapper.isPresent()) {
            ObjectCreationExpr object = wrapper.get();
            type = of(object.getArgument(0));
            if (type == OTHER && object.getArguments().size() == 3
                    && LocalTypes.typeOf(object.getArgument(1)).filter("String"::equals).isPresent()
                    && definitelyNonNull(object.getArgument(1))) {
                type = EXPLICIT;
            }
            value = JdbcBatchRows.initial(object.getArgument(object.getArguments().size() - 1));
        }
        if (type == EXPLICIT) {
            return false;
        }
        // В именованном запросе Spring разворачивает Iterable и группы Object[] в отдельные позиции.
        if (named && value.isMethodCallExpr() && JdbcBatchRows.collectionFactory(value.asMethodCallExpr())) {
            return value.asMethodCallExpr().getArguments().stream().anyMatch(item ->
                    item.isArrayCreationExpr() || !definitelyNonNull(item));
        }
        if (named && wrapper.isEmpty() && expression.getParentNode().orElse(null) instanceof MethodCallExpr factory
                && (factory.getNameAsString().equals("of") || factory.getNameAsString().equals("entry"))
                && MethodCalls.isStaticCallOn(factory, "java.util.Map") && !LinearSources.isCollection(value)) {
            // Map.of и Map.entry отвергают null до вызова JDBC. Внутри коллекции остаются отдельные значения.
            return false;
        }
        return !definitelyNonNull(value);
    }

    public static boolean definitelyNonNull(Expression expression) {
        Expression value = JdbcBatchRows.initial(expression);
        return value.isLiteralExpr() && !value.isNullLiteralExpr() || value.isObjectCreationExpr()
                || value.isArrayCreationExpr() || value.isClassExpr() || value.isThisExpr()
                || LocalTypes.typeOf(value).filter(PRIMITIVES::contains).isPresent();
    }
}
