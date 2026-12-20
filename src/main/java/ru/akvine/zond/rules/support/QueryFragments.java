package ru.akvine.zond.rules.support;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.UnaryOperator;

import ru.akvine.zond.rules.support.SymbolicQuery.Path;

/**
 * Малые множества строк обрабатываем точно, при росте числа сочетаний сохраняем
 * операции и условия в графе. Неизвестный фрагмент никогда не заменяется пустой строкой.
 */
public final class QueryFragments {
    public static final int MAX_VARIANTS = 16;
    public static final int MAX_LENGTH = 131_072;
    public static final QueryFragments UNKNOWN = new QueryFragments(List.of(), false);
    public static final QueryFragments UNREACHABLE = new QueryFragments(List.of(), true);
    public static final QueryFragments EMPTY = text("");

    private final List<Variant> finite;
    private final boolean complete;
    private final SymbolicQuery plan;
    private final Path path;

    public record Variant(String text, long positive, long negative) {
        public boolean compatible(long yes, long no) {
            return (yes & negative) == 0 && (no & positive) == 0;
        }

        public Path path() {
            return Path.of(positive, negative);
        }
    }

    public QueryFragments(List<Variant> variants, boolean complete) {
        this.finite = List.copyOf(variants);
        this.complete = complete;
        this.plan = null;
        Path facts = variants.isEmpty() ? Path.ANY : variants.getFirst().path();
        for (int i = 1; i < variants.size(); i++) {
            facts = facts.either(variants.get(i).path());
        }
        this.path = facts;
    }

    public QueryFragments(SymbolicQuery plan) {
        this(plan, List.of());
    }

    /** Готовые примеры применимы только к конечному запросу, дальнейшие операции используют граф. */
    public QueryFragments(SymbolicQuery plan, List<Variant> examples) {
        this.plan = plan;
        this.path = plan.path();
        this.finite = List.copyOf(examples);
        this.complete = true;
    }

    /** Известны ли все части выражения. Список примеров исчерпывающий только для конечной формы. */
    public boolean complete() {
        return complete;
    }

    public boolean symbolic() {
        return plan != null;
    }

    public SymbolicQuery plan() {
        return plan;
    }

    public Path path() {
        return path;
    }

    public int depth() {
        return symbolic() ? plan.depth() : 0;
    }

    public List<Variant> variants() {
        return symbolic() && finite.isEmpty() ? plan.examples() : finite;
    }

    public QueryFragments select(long flags, Map<SymbolicQuery, QueryFragments> memo) {
        if (symbolic()) {
            return plan.evaluate(flags, memo);
        }
        if (!path.accepts(flags)) {
            return UNREACHABLE;
        }
        if (finite.size() < 2) {
            return this;
        }
        Set<Variant> selected = new LinkedHashSet<>();
        for (Variant variant : finite) {
            if (variant.compatible(flags, ~flags)) {
                selected.add(variant);
            }
        }
        return result(selected);
    }

    public static QueryFragments text(String value) {
        if (value.length() > MAX_LENGTH) {
            return UNKNOWN;
        }
        return new QueryFragments(List.of(new Variant(value, 0, 0)), true);
    }

    public static QueryFragments result(Set<Variant> values) {
        if (values.isEmpty()) {
            return UNREACHABLE;
        }
        if (values.size() > MAX_VARIANTS || values.stream().mapToInt(v -> v.text().length()).sum() > MAX_LENGTH) {
            return UNKNOWN;
        }
        return new QueryFragments(new ArrayList<>(values), true);
    }

    public QueryFragments under(long condition, boolean expected) {
        if (!complete) {
            return UNKNOWN;
        }
        long yes = expected ? condition : 0;
        long no = expected ? 0 : condition;
        if ((yes & ~path.positive()) == 0 && (no & ~path.negative()) == 0) {
            return this;
        }
        if (symbolic()) {
            return SymbolicQuery.create(this, EMPTY, path.together(Path.of(yes, no)),
                    (source, ignored) -> source.under(condition, expected));
        }
        Set<Variant> selected = new LinkedHashSet<>();
        for (Variant variant : finite) {
            if (variant.compatible(yes, no)) {
                selected.add(new Variant(variant.text(), variant.positive() | yes, variant.negative() | no));
            }
        }
        return result(selected);
    }

    public QueryFragments union(QueryFragments alternative) {
        if (!complete || !alternative.complete) {
            return UNKNOWN;
        }
        if (this == UNREACHABLE) {
            return alternative;
        }
        if (alternative == UNREACHABLE || this == alternative) {
            return this;
        }
        if (!symbolic() && !alternative.symbolic()) {
            Set<Variant> combined = new LinkedHashSet<>(finite);
            combined.addAll(alternative.finite);
            QueryFragments merged = result(combined);
            if (merged.complete()) {
                return merged;
            }
        }
        return SymbolicQuery.create(this, alternative, path.either(alternative.path), QueryFragments::union);
    }

    public QueryFragments append(QueryFragments other) {
        if (this == UNREACHABLE || other == UNREACHABLE) {
            return UNREACHABLE;
        }
        if (!complete || !other.complete) {
            return UNKNOWN;
        }
        if (this == EMPTY) {
            return other;
        }
        if (other == EMPTY) {
            return this;
        }
        if (!symbolic() && !other.symbolic()) {
            QueryFragments joined = concatenate(other);
            if (joined.complete()) {
                return joined;
            }
        }
        return SymbolicQuery.create(this, other, path.together(other.path), QueryFragments::append);
    }

    public QueryFragments concatenate(QueryFragments other) {
        Set<Variant> combined = new LinkedHashSet<>();
        int length = 0;
        for (Variant left : finite) {
            for (Variant right : other.finite) {
                if (!left.compatible(right.positive(), right.negative())) {
                    continue;
                }
                length += left.text().length() + right.text().length();
                if (length > MAX_LENGTH) {
                    return UNKNOWN;
                }
                combined.add(new Variant(left.text() + right.text(), left.positive() | right.positive(),
                        left.negative() | right.negative()));
                if (combined.size() > MAX_VARIANTS) {
                    return UNKNOWN;
                }
            }
        }
        return result(combined);
    }

    public QueryFragments transform(UnaryOperator<String> function) {
        if (!complete) {
            return UNKNOWN;
        }
        if (symbolic()) {
            return SymbolicQuery.create(this, EMPTY, path, (source, ignored) -> source.transform(function));
        }
        Set<Variant> changed = new LinkedHashSet<>();
        for (Variant value : finite) {
            String text = function.apply(value.text());
            if (text == null || text.length() > MAX_LENGTH) {
                return UNKNOWN;
            }
            changed.add(new Variant(text, value.positive(), value.negative()));
        }
        return result(changed);
    }

    public QueryFragments pathsWithEmptyText(boolean expected) {
        if (!complete) {
            return UNKNOWN;
        }
        if (symbolic()) {
            return SymbolicQuery.create(this, EMPTY, path, (source, ignored) -> source.pathsWithEmptyText(expected));
        }
        Set<Variant> paths = new LinkedHashSet<>();
        for (Variant variant : finite) {
            if (variant.text().isEmpty() == expected) {
                paths.add(new Variant("", variant.positive(), variant.negative()));
            }
        }
        return result(paths);
    }

    public List<String> texts() {
        return variants().stream().map(Variant::text).distinct().toList();
    }
}
