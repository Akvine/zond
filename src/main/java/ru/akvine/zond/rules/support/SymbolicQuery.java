package ru.akvine.zond.rules.support;

import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.BinaryOperator;

import static ru.akvine.zond.rules.support.QueryFragments.MAX_LENGTH;
import static ru.akvine.zond.rules.support.QueryFragments.UNKNOWN;
import static ru.akvine.zond.rules.support.QueryFragments.UNREACHABLE;

/**
 * Граф операций над текстом. Ветки ссылаются на общий префикс, даже когда у него миллионы
 * сочетаний фильтров. Для обычных парсеров SQL извлекаем ограниченный набор примеров.
 * Каждый пример строится целиком при одном согласованном наборе значений условий.
 */
public record SymbolicQuery(QueryFragments left, QueryFragments right, Path path, int depth,
                            BinaryOperator<QueryFragments> operation) {
    public static final int MAX_DEPTH = 384;
    public static final int MAX_EXAMPLES = 160;

    public record Examples(List<QueryFragments.Variant> variants, boolean exhaustive) {}

    /** Обязательные факты и множество всех встреченных условий, включая необязательные. */
    public record Path(long positive, long negative, long conditions) {
        public static final Path ANY = new Path(0, 0, 0);

        public static Path of(long positive, long negative) {
            return new Path(positive, negative, positive | negative);
        }

        public Path together(Path other) {
            return new Path(positive | other.positive, negative | other.negative, conditions | other.conditions);
        }

        public Path either(Path other) {
            return new Path(positive & other.positive, negative & other.negative, conditions | other.conditions);
        }

        public boolean possible() {
            return (positive & negative) == 0;
        }

        public boolean accepts(long flags) {
            return (positive & ~flags) == 0 && (negative & flags) == 0;
        }

        public long choose(long defaults) {
            return (positive | defaults) & ~negative & conditions;
        }
    }

    public static QueryFragments create(QueryFragments left, QueryFragments right, Path path,
                                        BinaryOperator<QueryFragments> operation) {
        if (!path.possible()) {
            return UNREACHABLE;
        }
        int depth = Math.max(left.depth(), right.depth()) + 1;
        if (depth > MAX_DEPTH || path.conditions() == 0) {
            return UNKNOWN;
        }
        return new QueryFragments(new SymbolicQuery(left, right, path, depth, operation));
    }

    public List<QueryFragments.Variant> examples() {
        return expand().variants();
    }

    private long freeConditions() {
        return path.conditions() & ~(path.positive() | path.negative());
    }

    public boolean fitsExampleBudget() {
        int bits = Long.bitCount(freeConditions());
        return bits < Integer.SIZE - 1 && (1 << bits) <= MAX_EXAMPLES;
    }

    public Examples expand() {
        Set<QueryFragments.Variant> results = new LinkedHashSet<>();
        boolean exhaustive = fitsExampleBudget();
        int remaining = MAX_LENGTH;
        for (long flags : assignments()) {
            QueryFragments result = evaluate(flags, new IdentityHashMap<>());
            if (!result.complete() || result.symbolic()) {
                exhaustive = false;
                continue;
            }
            for (QueryFragments.Variant variant : result.variants()) {
                if (results.contains(variant)) {
                    continue;
                }
                if (variant.text().length() > remaining || results.size() >= MAX_EXAMPLES) {
                    return new Examples(List.copyOf(results), false);
                }
                results.add(variant);
                remaining -= variant.text().length();
            }
        }
        return new Examples(List.copyOf(results), exhaustive);
    }

    public QueryFragments evaluate(long flags, Map<SymbolicQuery, QueryFragments> memo) {
        if (!path.accepts(flags)) {
            return UNREACHABLE;
        }
        QueryFragments cached = memo.get(this);
        if (cached != null) {
            return cached;
        }
        QueryFragments value = operation.apply(left.select(flags, memo), right.select(flags, memo));
        // Несколько неразличимых веток (например, switch без известных меток) всё ещё
        // могут превысить бюджет. Не интерпретируем такой результат как пустой фрагмент.
        if (value.symbolic()) {
            value = UNKNOWN;
        }
        memo.put(this, value);
        return value;
    }

    /** По одному пути через каждую ветку и оба предельных варианта для необязательных частей. */
    public Set<Long> assignments() {
        Set<Long> flags = new LinkedHashSet<>();
        flags.add(path.choose(0));
        flags.add(path.choose(-1L));
        Set<SymbolicQuery> visited = Collections.newSetFromMap(new IdentityHashMap<>());
        collect(left, path, visited, flags);
        collect(right, path, visited, flags);
        // Пары независимых условий получают также противоположные значения, в том числе
        // когда оба входят в один из общих префиксов графа.
        for (int step = 1; step < Long.SIZE; step *= 2) {
            long stripes = 0;
            for (int bit = 0; bit < Long.SIZE; bit++) {
                if ((bit & step) != 0) {
                    stripes |= 1L << bit;
                }
            }
            flags.add(path.choose(stripes));
            flags.add(path.choose(~stripes));
        }
        // Сначала сохраняем прежние приоритетные примеры на случай исчерпания бюджета длины.
        // Дополняем их только если все подмножества свободных битов помещаются в бюджет.
        if (fitsExampleBudget()) {
            long free = freeConditions();
            for (long subset = free; subset != 0; subset = (subset - 1) & free) {
                flags.add(path.choose(subset));
            }
        }
        return flags;
    }

    public void collect(QueryFragments value, Path context, Set<SymbolicQuery> visited, Set<Long> flags) {
        if (flags.size() >= MAX_EXAMPLES) {
            return;
        }
        Path branch = context.together(value.path());
        if (!branch.possible()) {
            return;
        }
        if (value.symbolic()) {
            SymbolicQuery query = value.plan();
            if (visited.add(query)) {
                flags.add(branch.choose(0));
                flags.add(branch.choose(-1L));
                collect(query.left(), branch, visited, flags);
                collect(query.right(), branch, visited, flags);
            }
            return;
        }
        for (QueryFragments.Variant variant : value.variants()) {
            Path leaf = branch.together(variant.path());
            if (leaf.possible()) {
                flags.add(leaf.choose(0));
                flags.add(leaf.choose(-1L));
            }
        }
    }
}
