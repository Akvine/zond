package ru.akvine.zond.rules.support;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;

import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.Set;
import java.util.function.BiConsumer;

/** Сопоставляет конкретные строки Spring JDBC batchUpdate с одним достижимым вариантом SQL. */
public final class JdbcBatchBindings {
    private final MethodCallExpr call;
    private final QueryParameters parameters;
    private final QueryBindingPath path;
    private final BiConsumer<Node, String> report;

    public JdbcBatchBindings(MethodCallExpr call, QueryParameters parameters, QueryBindingPath path,
                             BiConsumer<Node, String> report) {
        this.call = call;
        this.parameters = parameters;
        this.path = path;
        this.report = report;
    }

    public void check(boolean named) {
        if (!named) {
            Optional<JdbcBatchSetter> setter = JdbcBatchSetter.of(call);
            if (setter.isPresent()) {
                checkSetter(setter.get());
                return;
            }
            if (call.getArguments().size() == 4) {
                return;
            }
        }
        Optional<List<Expression>> rows = JdbcBatchValues.rows(call)
                .or(() -> JdbcBatchValues.mappedRow(call).map(List::of));
        if (rows.isEmpty() || rows.get().isEmpty()) {
            return;
        }
        if (named) {
            namedRows(rows.get());
        } else {
            positionalRows(rows.get());
        }
    }

    private void checkSetter(JdbcBatchSetter setter) {
        new StatementBindings(parameters, true, report, path).checkSetter(setter, call);
    }

    private void positionalRows(List<Expression> rows) {
        int count = parameters.tokens().size();
        for (int index = 0; index < rows.size(); index++) {
            Expression row = rows.get(index);
            OptionalInt length = path.length(row);
            if (length.isEmpty() || length.getAsInt() == count) {
                continue;
            }
            String consequence = index > 0 && length.getAsInt() < count
                    ? " Драйвер может повторно использовать значение из предыдущей строки."
                    : " Проверьте количество значений до отправки пакета.";
            report.accept(row, "В строке " + (index + 1) + " пакета JdbcTemplate передано значений "
                    + length.getAsInt() + ", в запросе позиций для значений (?) " + count + "." + consequence);
        }
    }

    private void namedRows(List<Expression> rows) {
        Set<String> required = new LinkedHashSet<>();
        for (QueryParameters.Token token : parameters.tokens()) {
            if (token.value().startsWith(":")) {
                required.add(token.value().substring(1));
            }
        }
        if (required.isEmpty()) {
            return;
        }
        Map<String, Integer> firstWidths = new LinkedHashMap<>();
        for (int index = 0; index < rows.size(); index++) {
            Expression expression = rows.get(index);
            JdbcNamedRow row = new JdbcNamedRow(expression, call);
            if (!row.complete()) {
                checkDirectExpression(expression, required, index);
                continue;
            }
            Set<String> missing = new LinkedHashSet<>(required);
            missing.removeAll(row.keys());
            if (!missing.isEmpty()) {
                missing(expression, missing, index);
                continue;
            }
            for (String key : required) {
                compareWidth(row.value(key), index, key, firstWidths);
            }
        }
    }

    private void checkDirectExpression(Expression expression, Set<String> required, int index) {
        // У сохранённого в переменную массива содержимое источника может измениться до batchUpdate.
        if (!Nodes.isInside(expression, call) || expression.isNameExpr()) {
            return;
        }
        NamedParameterKeys.inspect(expression, path).ifPresent(supplied -> {
            Set<String> missing = new LinkedHashSet<>(required);
            missing.removeIf(key -> supplied.supplies(":" + key));
            if (!missing.isEmpty()) {
                missing(expression, missing, index);
            }
        });
    }

    private void missing(Expression expression, Set<String> missing, int index) {
        report.accept(expression, "В строке " + (index + 1)
                + " пакета NamedParameterJdbcTemplate не переданы параметры запроса "
                + String.join(", ", missing) + ". Проверьте имена ключей.");
    }

    private void compareWidth(Expression value, int index, String key, Map<String, Integer> firstWidths) {
        OptionalInt width = width(value);
        if (width.isEmpty()) {
            return;
        }
        int count = width.getAsInt();
        if (index == 0) {
            firstWidths.put(key, count);
            return;
        }
        Integer first = firstWidths.get(key);
        if (first != null && first != count) {
            String consequence = first > count
                    ? " В запросе могут остаться значения предыдущей строки."
                    : " Для дополнительных значений нет позиций в подготовленном запросе.";
            report.accept(value, "Параметр '" + key + "' в строке " + (index + 1) + " пакета занимает "
                    + count + " позиций, а в первой строке " + first + ". Spring готовит SQL по первой строке."
                    + consequence + " Разделите пакет по размеру списка.");
        }
    }

    private OptionalInt width(Expression expression) {
        Expression value = JdbcBatchValues.contents(expression, call);
        for (int step = 0; step < 12; step++) {
            Optional<Expression> wrapped = JdbcCollections.source(value);
            if (wrapped.isEmpty()) {
                break;
            }
            value = JdbcBatchValues.contents(wrapped.get(), call);
        }
        if (value.isLiteralExpr()) {
            return OptionalInt.of(1);
        }
        if (!(value instanceof MethodCallExpr collection)) {
            return OptionalInt.empty();
        }
        Optional<Integer> setSize = JdbcCollections.setSize(collection);
        if (setSize.isPresent()) {
            return OptionalInt.of(setSize.get());
        }
        if (MethodCalls.isStaticCallOn(collection, "java.util.Collections")
                && Set.of("singletonList", "singleton").contains(collection.getNameAsString())
                && collection.getArguments().size() == 1) {
            return elementWidth(collection.getArgument(0));
        }
        if (!JdbcBatchRows.collectionFactory(collection) && !JdbcCollections.setFactory(collection)) {
            return OptionalInt.empty();
        }
        if (collection.getArguments().size() == 1 && collection.getTypeArguments().isEmpty()
                && !collection.getArgument(0).isLiteralExpr()) {
            return OptionalInt.empty();
        }
        long total = 0;
        for (Expression item : collection.getArguments()) {
            OptionalInt count = elementWidth(item);
            if (count.isEmpty()) {
                return OptionalInt.empty();
            }
            total += count.getAsInt();
        }
        return total <= Integer.MAX_VALUE ? OptionalInt.of((int) total) : OptionalInt.empty();
    }

    private OptionalInt elementWidth(Expression item) {
        if (item.isLiteralExpr()) {
            return OptionalInt.of(1);
        }
        String type = JdbcBatchValues.declaredType(item);
        if (type.equals("Object[]") || type.equals("java.lang.Object[]")) {
            return path.length(item);
        }
        return OptionalInt.empty();
    }
}
