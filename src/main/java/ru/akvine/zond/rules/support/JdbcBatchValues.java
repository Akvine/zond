package ru.akvine.zond.rules.support;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.Parameter;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.ArrayCreationExpr;
import com.github.javaparser.ast.expr.ArrayInitializerExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.LambdaExpr;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.NameExpr;
import com.github.javaparser.ast.stmt.BlockStmt;

import java.util.List;
import java.util.Optional;
import java.util.Set;

/** Содержимое строк пакета. В отличие от длины массива его элементы могут меняться через вторую ссылку. */
public final class JdbcBatchValues {
    private static final int MAX_STEPS = 12;
    private static final Set<String> MATERIALIZERS = Set.of("toArray", "toList");

    private JdbcBatchValues() {
    }

    public static Optional<List<Expression>> rows(MethodCallExpr batch) {
        return rows(batch.getArgument(1), batch, MAX_STEPS);
    }

    private static Optional<List<Expression>> rows(Expression input, MethodCallExpr batch, int remaining) {
        if (remaining <= 0) {
            return Optional.empty();
        }
        Expression value = contents(input, batch);
        Optional<Expression> wrapped = JdbcCollections.source(value);
        if (wrapped.isPresent()) {
            return rows(wrapped.get(), batch, remaining - 1);
        }
        if (!(value instanceof MethodCallExpr call)) {
            return elements(value).or(() -> JdbcLocalBatch.collect(input, batch));
        }
        int count = call.getArguments().size();
        if (JdbcBatchRows.createsBatch(call)) {
            if (count != 1) {
                return Optional.of(List.copyOf(call.getArguments()));
            }
            Expression argument = call.getArgument(0);
            if (JdbcBatchRows.singleMap(contents(argument, batch))) {
                return Optional.of(List.of(argument));
            }
            return rows(argument, batch, remaining - 1);
        }
        if (call.getNameAsString().equals("toArray") && call.getScope().isPresent()
                && JdbcBatchRows.freshArray(call)) {
            return rows(call.getScope().get(), batch, remaining - 1);
        }
        if (call.getNameAsString().equals("singletonList") && count == 1
                && MethodCalls.isStaticCallOn(call, "java.util.Collections")) {
            return Optional.of(List.of(call.getArgument(0)));
        }
        if (!JdbcBatchRows.collectionFactory(call)) {
            return Optional.empty();
        }
        if (count == 1 && call.getTypeArguments().isEmpty()) {
            Expression argument = contents(call.getArgument(0), batch);
            if (argument instanceof ArrayCreationExpr array && array.getLevels().size() > 1
                    || declaredType(call.getArgument(0)).endsWith("[][]")) {
                return elements(argument);
            }
            if (argument instanceof ArrayCreationExpr || argument instanceof ArrayInitializerExpr) {
                return Optional.empty();
            }
        }
        return Optional.of(List.copyOf(call.getArguments()));
    }

    /** Выражение одной строки из stream.map(...). Не задаёт ни размера, ни порядка входного потока. */
    public static Optional<Expression> mappedRow(MethodCallExpr batch) {
        Expression values = contents(batch.getArgument(1), batch);
        if (values instanceof MethodCallExpr factory && JdbcBatchRows.createsBatch(factory)
                && factory.getArguments().size() == 1) {
            values = contents(factory.getArgument(0), batch);
        }
        if (!(values instanceof MethodCallExpr terminal) || !MATERIALIZERS.contains(terminal.getNameAsString())) {
            return Optional.empty();
        }
        if (terminal.getScope().orElse(null) instanceof MethodCallExpr map
                && map.getNameAsString().equals("map") && map.getArguments().size() == 1
                && map.getScope().filter(IterationBounds::isStream).isPresent()
                && map.getArgument(0) instanceof LambdaExpr lambda) {
            return lambda.getExpressionBody();
        }
        return Optional.empty();
    }

    /** Значения строки на момент записи. Внешняя ссылка или запись по индексу лишает нас такого доказательства. */
    public static Optional<List<Expression>> unchangedElements(Expression row, MethodCallExpr batch) {
        return elements(contents(row, batch))
                .or(() -> JdbcLocalBatch.unchangedArrayAt(row, batch).flatMap(JdbcBatchValues::elements));
    }

    public static Optional<List<Expression>> elements(Expression value) {
        if (value instanceof ArrayInitializerExpr initializer) {
            return Optional.of(List.copyOf(initializer.getValues()));
        }
        if (value instanceof ArrayCreationExpr creation) {
            if (creation.getInitializer().isPresent()) {
                return Optional.of(List.copyOf(creation.getInitializer().get().getValues()));
            }
            if (IterationBounds.upperBound(value, MAX_STEPS) == 0) {
                return Optional.of(List.of());
            }
        }
        return Optional.empty();
    }

    public static Expression contents(Expression expression, MethodCallExpr batch) {
        Expression current = Nodes.unwrap(expression);
        for (int step = 0; step < MAX_STEPS; step++) {
            if (current.isCastExpr()) {
                current = Nodes.unwrap(current.asCastExpr().getExpression());
                continue;
            }
            if (!(current instanceof NameExpr name)) {
                break;
            }
            VariableDeclarator local = LocalTypes.stableLocal(name).orElse(null);
            if (local == null || local.getInitializer().isEmpty() || !exclusive(local, name, batch)) {
                break;
            }
            current = Nodes.unwrap(local.getInitializer().get());
        }
        return current;
    }

    private static boolean exclusive(VariableDeclarator local, NameExpr argument, MethodCallExpr batch) {
        BlockStmt block = local.findAncestor(BlockStmt.class).orElse(null);
        if (block == null || Nodes.isInNestedScope(argument, block) || !Nodes.isInside(batch, block)) {
            return false;
        }
        return block.findFirst(NameExpr.class, other -> other != argument
                && other.getNameAsString().equals(argument.getNameAsString())
                && !Evidence.before(batch, other) && LocalTypes.findDeclaration(other).orElse(null) == local).isEmpty();
    }

    /** Включает аргументы типа и размерность массива, необходимые при выборе перегрузки. */
    public static String declaredType(Expression value) {
        Expression argument = Nodes.unwrap(value);
        if (argument.isArrayCreationExpr()) {
            return argument.asArrayCreationExpr().createdType().asString();
        }
        if (argument.isCastExpr()) {
            return argument.asCastExpr().getType().asString();
        }
        Node declared = LocalTypes.findDeclaration(argument).orElse(null);
        if (declared instanceof Parameter parameter) {
            return parameter.getType().asString() + (parameter.isVarArgs() ? "[]" : "");
        }
        return declared instanceof VariableDeclarator local ? local.getType().asString() : "";
    }
}
