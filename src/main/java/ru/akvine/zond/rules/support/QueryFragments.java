package ru.akvine.zond.rules.support;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.function.UnaryOperator;

/**
 * Конечные варианты текста одного выражения. Два фрагмента с противоположными условиями
 * одного пути нельзя склеить. Неизвестный фрагмент не заменяется пустой строкой.
 */
public record QueryFragments(List<Variant> variants, boolean complete) {
    public static final int MAX_VARIANTS = 16;
    public static final int MAX_LENGTH = 131_072;
    public static final QueryFragments UNKNOWN = new QueryFragments(List.of(), false);
    public static final QueryFragments UNREACHABLE = new QueryFragments(List.of(), true);
    public static final QueryFragments EMPTY = text("");

    public record Variant(String text, long positive, long negative) {
        public boolean compatible(long yes, long no) {
            return (yes & negative) == 0 && (no & positive) == 0;
        }
    }

    public QueryFragments {
        variants = List.copyOf(variants);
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
        Set<Variant> selected = new LinkedHashSet<>();
        for (Variant variant : variants) {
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
        Set<Variant> combined = new LinkedHashSet<>(variants);
        combined.addAll(alternative.variants);
        return result(combined);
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
        Set<Variant> combined = new LinkedHashSet<>();
        int length = 0;
        for (Variant left : variants) {
            for (Variant right : other.variants) {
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
        Set<Variant> changed = new LinkedHashSet<>();
        for (Variant value : variants) {
            changed.add(new Variant(function.apply(value.text()), value.positive(), value.negative()));
        }
        return result(changed);
    }

    public QueryFragments pathsWithEmptyText(boolean expected) {
        if (!complete) {
            return UNKNOWN;
        }
        Set<Variant> paths = new LinkedHashSet<>();
        for (Variant variant : variants) {
            if (variant.text().isEmpty() == expected) {
                paths.add(new Variant("", variant.positive(), variant.negative()));
            }
        }
        return result(paths);
    }

    public List<String> texts() {
        return variants.stream().map(Variant::text).distinct().toList();
    }
}
