package ru.akvine.zond.rules.support;

import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.ConditionalExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;

import java.util.IdentityHashMap;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalInt;

import static ru.akvine.zond.rules.support.QueryFragments.UNKNOWN;

/** Имена, номера и количество аргументов вычисляются один раз для всех путей одного запроса. */
public final class QueryArguments {
    private static final int MAX_DEPTH = 16;
    private final QueryVariants engine;
    private final QueryStringCalls strings;
    private final Map<Expression, QueryFragments> names = new IdentityHashMap<>();
    private final Map<Expression, QueryFragments> positions = new IdentityHashMap<>();
    private final Map<Expression, QueryFragments> lengths = new IdentityHashMap<>();

    public QueryArguments(QueryVariants engine, QueryStringCalls strings) {
        this.engine = engine;
        this.strings = strings;
    }

    public Optional<String> name(Expression key, QueryFragments.Variant variant) {
        return select(names.computeIfAbsent(key, this::parameterNames), variant);
    }

    public Optional<Long> position(Expression key, QueryFragments.Variant variant) {
        QueryFragments values = positions.computeIfAbsent(key, expression -> numbers(expression, false, 0));
        return select(values, variant).map(Long::valueOf);
    }

    public OptionalInt length(Expression array, QueryFragments.Variant variant) {
        QueryFragments values = lengths.computeIfAbsent(array, expression -> numbers(expression, true, 0));
        return select(values, variant).map(text -> OptionalInt.of(Integer.parseInt(text))).orElseGet(OptionalInt::empty);
    }

    /** Если оставшиеся условия меняют значение, ни один из ключей нельзя считать единственным. */
    public Optional<String> select(QueryFragments values, QueryFragments.Variant query) {
        if (values.symbolic()) {
            if ((values.path().conditions() & ~(query.positive() | query.negative())) != 0) {
                return Optional.empty();
            }
            values = values.select(query.positive(), new IdentityHashMap<>());
        }
        if (!values.complete() || values.symbolic()) {
            return Optional.empty();
        }
        String selected = null;
        for (QueryFragments.Variant item : values.variants()) {
            if (query.compatible(item.positive(), item.negative())) {
                if (selected != null && !selected.equals(item.text())) {
                    return Optional.empty();
                }
                selected = item.text();
            }
        }
        return Optional.ofNullable(selected);
    }

    public QueryFragments parameterNames(Expression key) {
        Optional<String> fixed = QueryTexts.constant(key);
        if (fixed.isPresent()) {
            return QueryFragments.text(fixed.get());
        }
        Expression value = Nodes.unwrap(key);
        // Позицию setParameter(1, ...) нельзя преобразовывать в имя ":1".
        if (!(value instanceof ConditionalExpr choice
                && QueryTexts.constant(choice.getThenExpr()).isPresent()
                && QueryTexts.constant(choice.getElseExpr()).isPresent())
                && LocalTypes.typeOf(value).filter("String"::equals).isEmpty()) {
            return UNKNOWN;
        }
        return engine.restrict(engine.evaluate(value), value);
    }

    public QueryFragments numbers(Expression expression, boolean size, int depth) {
        if (depth >= MAX_DEPTH || !engine.step()) {
            return UNKNOWN;
        }
        Expression value = Nodes.unwrap(expression);
        if (size) {
            OptionalInt length = JdbcTemplateBindings.arrayLength(value);
            if (length.isEmpty()) {
                length = JdbcLocalBatch.arrayAt(value).map(JdbcTemplateBindings::arrayLength).orElseGet(OptionalInt::empty);
            }
            if (length.isPresent()) {
                return QueryFragments.text(Integer.toString(length.getAsInt()));
            }
        } else {
            Long index = ConstantOperations.number(value);
            if (index != null) {
                return QueryFragments.text(index.toString());
            }
        }
        if (value instanceof ConditionalExpr choice) {
            QueryFragments yes = numbers(choice.getThenExpr(), size, depth + 1);
            QueryFragments no = numbers(choice.getElseExpr(), size, depth + 1);
            return engine.guard(yes, choice.getCondition(), true).union(engine.guard(no, choice.getCondition(), false));
        }
        if (size && value instanceof MethodCallExpr call && call.getNameAsString().equals("toArray")
                && call.getScope().isPresent() && (call.getArguments().isEmpty()
                || call.getArguments().size() == 1 && JdbcTemplateBindings.arrayLength(call.getArgument(0)).orElse(-1) == 0)) {
            return strings.list(Nodes.unwrap(call.getScope().get()), "", true).orElse(UNKNOWN)
                    .transform(text -> Integer.toString(text.length()));
        }
        return LocalTypes.stableLocal(value).flatMap(VariableDeclarator::getInitializer)
                .map(initial -> numbers(initial, size, depth + 1)).orElse(UNKNOWN);
    }
}
