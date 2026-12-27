package ru.akvine.zond.rules.support;

import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.ArrayCreationExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;

import java.util.Optional;
import java.util.Set;

/** Верхняя граница числа строк для конкретного вызова batchUpdate в Spring JDBC. */
public final class JdbcBatchRows {
    private static final long UNKNOWN = -1;
    private static final int MAX_STEPS = 12;
    private static final String PARAMETER_SOURCE_UTILS =
            "org.springframework.jdbc.core.namedparam.SqlParameterSourceUtils";
    private static final Set<String> SINGLE_ROW_FACTORIES = Set.of("of", "ofEntries", "copyOf");

    private JdbcBatchRows() {
    }

    public static boolean empty(MethodCallExpr batch) {
        // batchUpdate(String... sql) с пустым массивом SQL вызывает ошибку проверки аргументов.
        return batch.getArguments().size() >= 2 && upperBound(batch) == 0;
    }

    public static boolean atMostOne(MethodCallExpr batch) {
        long count = upperBound(batch);
        return count == 0 || count == 1;
    }

    private static long upperBound(MethodCallExpr batch) {
        if (!JdbcBatches.isBatchUpdate(batch) || !JdbcBatches.hasSpringContract(batch.getScope().orElseThrow())) {
            return UNKNOWN;
        }
        int count = batch.getArguments().size();
        if (count == 1) {
            Expression sql = batch.getArgument(0);
            return LocalTypes.typeOf(sql).filter("String"::equals).isPresent() ? 1 : size(sql, MAX_STEPS);
        }
        if (count < 2 || count > 4) {
            return UNKNOWN;
        }
        Expression rows = batch.getArgument(1);
        if (count == 2 && initial(rows).isObjectCreationExpr()) {
            Optional<JdbcBatchSetter> setter = JdbcBatchSetter.of(batch);
            if (setter.isPresent()) {
                return setter.get().size().orElse(-1);
            }
        }
        long bound = size(rows, MAX_STEPS);
        if (bound < 0 && rows.isNameExpr()) {
            return JdbcLocalBatch.collect(rows, batch).map(values -> (long) values.size()).orElse(UNKNOWN);
        }
        return bound;
    }

    public static Expression initial(Expression expression) {
        Expression current = Nodes.unwrap(expression);
        for (int step = 0; step < MAX_STEPS; step++) {
            if (current.isCastExpr()) {
                current = Nodes.unwrap(current.asCastExpr().getExpression());
                continue;
            }
            if (!current.isNameExpr() && !current.isFieldAccessExpr()) {
                break;
            }
            Optional<Expression> value = QueryConstants.variable(current)
                    .filter(QueryConstants::stable)
                    .flatMap(VariableDeclarator::getInitializer);
            if (value.isEmpty()) {
                break;
            }
            current = Nodes.unwrap(value.get());
        }
        return current;
    }

    private static long size(Expression expression, int remaining) {
        if (remaining <= 0) {
            return UNKNOWN;
        }
        Expression value = initial(expression);
        if (value.isMethodCallExpr() || value == expression) {
            Optional<Expression> wrapped = JdbcCollections.source(value);
            if (wrapped.isPresent()) {
                return size(wrapped.get(), remaining - 1);
            }
        }
        if (value.isArrayCreationExpr() || value.isArrayInitializerExpr()) {
            return IterationBounds.upperBound(value, remaining);
        }
        if (!(value instanceof MethodCallExpr call)) {
            return UNKNOWN;
        }
        if (createsBatch(call)) {
            if (call.getArguments().size() != 1) {
                return call.getArguments().size();
            }
            Expression input = initial(call.getArgument(0));
            return singleMap(input) ? 1 : size(input, remaining - 1);
        }
        if (call.getNameAsString().equals("toArray") && call.getScope().isPresent()
                && call.getArguments().size() == 1) {
            return freshArray(call) ? size(call.getScope().get(), remaining - 1) : UNKNOWN;
        }
        if (call.getNameAsString().equals("toList") && call.getScope().filter(IterationBounds::isStream).isPresent()) {
            return IterationBounds.upperBound(call, remaining);
        }
        if (MethodCalls.isStaticCallOn(call, "java.util.Collections")) {
            return switch (call.getNameAsString()) {
                case "emptyList", "emptySet" -> 0;
                case "singletonList", "singleton" -> 1;
                case "nCopies" -> call.getArguments().size() == 2 ? IterationBounds.nonNegative(call.getArgument(0)) : UNKNOWN;
                default -> UNKNOWN;
            };
        }
        if (JdbcCollections.setFactory(call) && call.getArguments().isEmpty()) {
            return 0;
        }
        if (!collectionFactory(call)) {
            return UNKNOWN;
        }
        if (call.getArguments().size() == 1 && call.getTypeArguments()
                .filter(types -> types.size() == 1 && types.get(0).isArrayType()).isPresent()
                && call.getArgument(0) instanceof ArrayCreationExpr array && array.getLevels().size() == 1) {
            return 1;
        }
        return IterationBounds.upperBound(call, remaining);
    }

    public static boolean createsBatch(MethodCallExpr call) {
        return call.getNameAsString().equals("createBatch") && MethodCalls.isStaticCallOn(call, PARAMETER_SOURCE_UTILS);
    }

    public static boolean collectionFactory(MethodCallExpr call) {
        return call.getNameAsString().equals("of") && MethodCalls.isStaticCallOn(call, "java.util.List")
                || call.getNameAsString().equals("asList") && MethodCalls.isStaticCallOn(call, "java.util.Arrays");
    }

    // Если массив назначения больше результата, toArray оставит часть элементов исходного массива.
    public static boolean freshArray(MethodCallExpr call) {
        if (call.getArguments().size() != 1) {
            return false;
        }
        Expression destination = call.getArgument(0);
        return destination instanceof ArrayCreationExpr array && array.getLevels().size() == 1
                && IterationBounds.upperBound(array, MAX_STEPS) == 0
                || destination.isMethodReferenceExpr() && destination.asMethodReferenceExpr().getIdentifier().equals("new");
    }

    public static boolean singleMap(Expression value) {
        return value instanceof MethodCallExpr factory && SINGLE_ROW_FACTORIES.contains(factory.getNameAsString())
                && MethodCalls.isStaticCallOn(factory, "java.util.Map");
    }
}
