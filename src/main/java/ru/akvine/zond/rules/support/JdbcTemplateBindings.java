package ru.akvine.zond.rules.support;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.ArrayCreationExpr;
import com.github.javaparser.ast.expr.ArrayInitializerExpr;
import com.github.javaparser.ast.expr.CastExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.LambdaExpr;
import com.github.javaparser.ast.expr.MethodCallExpr;

import java.util.LinkedHashSet;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.Set;
import java.util.function.BiConsumer;

/** Аргументы перегруженных методов Spring JDBC. Параметры запроса отделены от типов, мапперов и callback. */
public final class JdbcTemplateBindings {
    private static final Set<String> CALLBACKS = Set.of("query", "queryForObject", "queryForStream");
    private static final Set<String> RESULT_HANDLERS = Set.of("RowMapper", "ResultSetExtractor", "RowCallbackHandler");
    private static final Set<String> PRIMITIVE_ARRAYS = Set.of(
            "byte[]", "short[]", "int[]", "long[]", "double[]", "float[]", "char[]", "boolean[]");

    private JdbcTemplateBindings() {
    }

    public static void named(MethodCallExpr call, QueryParameters parameters, BiConsumer<Node, String> report,
                             QueryBindingPath reachable) {
        Set<String> missing = new LinkedHashSet<>();
        for (QueryParameters.Token token : parameters.tokens()) {
            if (token.value().startsWith(":")) {
                missing.add(token.value());
            }
        }
        if (missing.isEmpty()) {
            return;
        }
        if (call.getArguments().size() > 1) {
            Optional<Set<String>> supplied = NamedParameterKeys.of(call.getArgument(1), reachable);
            if (supplied.isEmpty()) {
                return;
            }
            // Лишние ключи разрешены. Одна и та же карта часто используется для данных и для COUNT.
            missing.removeAll(supplied.get());
        }
        if (!missing.isEmpty()) {
            report.accept(call, "В NamedParameterJdbcTemplate не переданы параметры запроса "
                    + String.join(", ", missing) + ". Проверьте имена ключей");
        }
    }

    public static void positional(MethodCallExpr call, QueryParameters parameters, BiConsumer<Node, String> report,
                             QueryBindingPath reachable) {
        Optional<LambdaExpr> setter = setter(call);
        if (setter.isPresent()) {
            new StatementBindings(parameters, true, report, reachable).checkSetter(setter.get());
            return;
        }
        OptionalInt count = count(call, reachable);
        int expected = parameters.tokens().size();
        if (count.isPresent() && count.getAsInt() != expected) {
            report.accept(call, "В запросе JdbcTemplate позиций для значений (?) — " + expected
                    + ", передано значений — " + count.getAsInt() + ". Проверьте порядок и количество аргументов");
        }
    }

    public static Optional<LambdaExpr> setter(MethodCallExpr call) {
        int size = call.getArguments().size();
        boolean update = size == 2 && "update".equals(call.getNameAsString());
        boolean query = size == 3 && "query".equals(call.getNameAsString())
                && (callback(call.getArgument(2)) || RESULT_HANDLERS.contains(type(call.getArgument(2))));
        if (!update && !query) {
            return Optional.empty();
        }
        Expression argument = Nodes.unwrap(call.getArgument(1));
        Expression value = LocalTypes.stableLocal(argument).flatMap(VariableDeclarator::getInitializer)
                .map(Nodes::unwrap).orElse(argument);
        if (value instanceof CastExpr cast && "PreparedStatementSetter".equals(LocalTypes.typeName(cast.getType()))) {
            value = Nodes.unwrap(cast.getExpression());
        }
        return value.toLambdaExpr();
    }

    public static OptionalInt count(MethodCallExpr call, QueryBindingPath path) {
        int arguments = call.getArguments().size();
        if (arguments == 1) {
            return OptionalInt.of(0);
        }
        String method = call.getNameAsString();
        Expression first = Nodes.unwrap(call.getArgument(1));
        // Перегрузки query(sql, Object[], [int[]], RowMapper) и update(sql, Object[], int[]).
        if (arguments > 2 && referenceArray(first)) {
            if (CALLBACKS.contains(method) || "queryForList".equals(method) || isTypeArray(call.getArgument(2))) {
                return path.length(first);
            }
        }
        int start = 1;
        if (CALLBACKS.contains(method)) {
            if (arguments > 2 && ("PreparedStatementSetter".equals(type(first))
                    || callback(call.getArgument(2)) || isTypeArray(call.getArgument(2)))) {
                return OptionalInt.empty();
            }
            // Неизвестный тип первого аргумента может скрывать прежнюю перегрузку с Object[].
            if (arguments > 2 && type(first).isEmpty() && !callback(first)) {
                return OptionalInt.empty();
            }
            start++;
        } else if ("queryForList".equals(method)) {
            if (first.isClassExpr() || "Class".equals(type(first))) {
                start++;
            } else if (type(first).isEmpty() && !referenceArray(first)) {
                return OptionalInt.empty();
            }
        }
        int values = arguments - start;
        if (values != 1) {
            return OptionalInt.of(values);
        }
        Expression sole = Nodes.unwrap(call.getArgument(start));
        if (referenceArray(sole)) {
            return path.length(sole);
        }
        // Передаётся ровно один аргумент. Его тип может выбрать Object... или PreparedStatementSetter.
        String type = type(sole);
        if (sole.isNullLiteralExpr() || sole.isMethodReferenceExpr() || sole.isLambdaExpr()
                || type.isEmpty() || "PreparedStatementSetter".equals(type) || type.endsWith("StatementSetter")) {
            return OptionalInt.empty();
        }
        return OptionalInt.of(1);
    }

    public static boolean callback(Expression expression) {
        return expression.isLambdaExpr() || expression.isMethodReferenceExpr() || expression.isClassExpr();
    }

    public static String type(Expression expression) {
        if (expression instanceof ArrayCreationExpr array) {
            return LocalTypes.typeName(array.createdType());
        }
        return LocalTypes.typeOf(expression).orElse("");
    }

    public static boolean isTypeArray(Expression expression) {
        return "int[]".equals(type(expression));
    }

    public static boolean referenceArray(Expression expression) {
        if (expression instanceof MethodCallExpr call && call.getNameAsString().equals("toArray")
                && call.getScope().isPresent() && call.getArguments().size() <= 1) {
            return true;
        }
        String type = type(expression);
        return type.endsWith("[]") && !PRIMITIVE_ARRAYS.contains(type);
    }

    public static OptionalInt arrayLength(Expression expression) {
        Expression value = LocalTypes.stableLocal(expression)
                .flatMap(VariableDeclarator::getInitializer).map(Nodes::unwrap).orElse(expression);
        if (value instanceof ArrayInitializerExpr initializer) {
            return OptionalInt.of(initializer.getValues().size());
        }
        if (value instanceof ArrayCreationExpr array) {
            if (array.getInitializer().isPresent()) {
                return OptionalInt.of(array.getInitializer().get().getValues().size());
            }
            Long size = array.getLevels().get(0).getDimension().map(ConstantOperations::number).orElse(null);
            if (size != null && size >= 0 && size <= Integer.MAX_VALUE) {
                return OptionalInt.of(size.intValue());
            }
        }
        return OptionalInt.empty();
    }
}
