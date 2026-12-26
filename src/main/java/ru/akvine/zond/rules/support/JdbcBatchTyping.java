package ru.akvine.zond.rules.support;

import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;

import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Pattern;

/** Анализирует только переданные в этот пакет значения и только используемые запросом параметры. */
public final class JdbcBatchTyping {
    private static final Pattern MAP_ARRAY = Pattern.compile("(java\\.util\\.)?\\w*Map(<.*>)?\\[]");
    private static final Pattern MAP_COLLECTION = Pattern.compile(
            "(java\\.util\\.)?\\w*(List|Collection|Set)<\\s*(java\\.util\\.)?\\w*Map\\b.*");
    private static final Pattern OBJECT_ARRAYS = Pattern.compile(
            "(java\\.util\\.)?\\w*(List|Collection)<\\s*(java\\.lang\\.)?Object\\[]\\s*>");

    private final MethodCallExpr batch;
    private final boolean named;
    private final Optional<QueryParameters> parameters;

    public JdbcBatchTyping(MethodCallExpr batch) {
        this.batch = batch;
        named = batch.getScope().filter(JdbcBatches::isNamedTemplate).isPresent();
        parameters = new QueryConstants().resolve(batch.getArgument(0))
                .flatMap(sql -> SpringJdbcParameters.parse(sql, named));
    }

    public boolean named() {
        return named;
    }

    public boolean needsTypes() {
        if (parameters.filter(query -> query.tokens().isEmpty()).isPresent()) {
            return false;
        }
        Optional<List<Expression>> rows = JdbcBatchValues.rows(batch)
                .or(() -> JdbcBatchValues.mappedRow(batch).map(List::of));
        if (named) {
            return rows.map(this::namedRows).orElseGet(this::maps);
        }
        if (batch.getArguments().size() > 3) {
            return false;
        }
        return positional(rows);
    }

    private boolean maps() {
        Expression argument = batch.getArgument(1);
        Expression input = JdbcBatchRows.initial(argument);
        if (MAP_ARRAY.matcher(JdbcBatchValues.declaredType(argument)).matches()
                || MAP_ARRAY.matcher(JdbcBatchValues.declaredType(input)).matches()) {
            return true;
        }
        if (!(input instanceof MethodCallExpr call) || call.getArguments().size() != 1) {
            return false;
        }
        if (JdbcBatchRows.createsBatch(call)) {
            String type = JdbcBatchValues.declaredType(call.getArgument(0));
            return MAP_ARRAY.matcher(type).matches() || MAP_COLLECTION.matcher(type).matches();
        }
        if (call.getNameAsString().equals("toArray") && call.getScope().isPresent()) {
            return MAP_ARRAY.matcher(JdbcBatchValues.declaredType(call.getArgument(0))).matches()
                    || MAP_COLLECTION.matcher(JdbcBatchValues.declaredType(call.getScope().get())).matches();
        }
        return false;
    }

    private boolean namedRows(List<Expression> rows) {
        Set<String> used = new HashSet<>();
        parameters.ifPresent(query -> query.tokens().forEach(token -> {
            if (token.value().startsWith(":")) {
                used.add(token.value().substring(1));
            }
        }));
        JdbcNamedRow first = null;
        for (Expression expression : rows) {
            JdbcNamedRow row = new JdbcNamedRow(expression, batch);
            if (!row.complete()) {
                if (row.map() || maps()) {
                    return true;
                }
                continue;
            }
            for (String key : row.keys()) {
                if (parameters.isPresent() && !used.contains(key)) {
                    continue;
                }
                JdbcParameterType type = row.type(key);
                // Spring строит PreparedStatementCreatorFactory по первой строке. Следующая строка
                // без собственного типа пользуется объявлением из фабрики для того же параметра.
                if (type == JdbcParameterType.UNKNOWN && first != null) {
                    type = first.type(key);
                }
                if (JdbcParameterType.mayNeedMetadata(row.value(key), type, true)) {
                    return true;
                }
            }
            if (first == null && expression == rows.getFirst()) {
                first = row;
            }
        }
        return false;
    }

    private boolean positional(Optional<List<Expression>> rows) {
        List<Expression> types = List.of();
        if (batch.getArguments().size() == 3) {
            Expression supplied = JdbcBatchValues.contents(batch.getArgument(2), batch);
            Optional<List<Expression>> explicit = JdbcBatchValues.elements(supplied);
            if (explicit.isEmpty()) {
                return false;
            }
            types = explicit.get();
        }
        if (rows.isEmpty()) {
            return OBJECT_ARRAYS.matcher(JdbcBatchValues.declaredType(batch.getArgument(1))).matches()
                    && incomplete(types);
        }
        for (Expression row : rows.get()) {
            Optional<List<Expression>> elements = JdbcBatchValues.elements(JdbcBatchValues.contents(row, batch));
            if (elements.isEmpty()) {
                if (incomplete(types)) {
                    return true;
                }
                continue;
            }
            List<Expression> values = elements.get();
            for (int index = 0; index < values.size(); index++) {
                JdbcParameterType type = index < types.size()
                        ? JdbcParameterType.of(types.get(index)) : JdbcParameterType.UNKNOWN;
                if (JdbcParameterType.mayNeedMetadata(values.get(index), type, false)) {
                    return true;
                }
            }
        }
        return false;
    }

    private boolean incomplete(List<Expression> types) {
        int count = parameters.map(query -> query.tokens().size()).orElse(types.size());
        return types.isEmpty() || count > types.size()
                || types.stream().limit(count).map(JdbcParameterType::of).anyMatch(type -> type != JdbcParameterType.EXPLICIT);
    }
}
