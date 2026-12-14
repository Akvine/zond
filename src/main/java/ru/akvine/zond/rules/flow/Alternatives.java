package ru.akvine.zond.rules.flow;

import java.util.*;
import ru.akvine.zond.rules.flow.SmtFormula.Comparison;
import ru.akvine.zond.rules.flow.SmtFormula.Term;

/** Бюджет на число пар (ветвь, переменная). Слияние не выбрасывает отдельные пути. */
record Alternatives(List<Map<String, FlowValue>> arms) {
    static final Alternatives EMPTY = new Alternatives(List.of());

    public static Alternatives merge(FlowState a, FlowState b) {
        Set<String> keys = new HashSet<>();
        for (FlowState source : List.of(a, b)) {
            for (Map<String, FlowValue> arm : source.alternatives.arms) {
                keys.addAll(arm.keySet());
            }
        }
        for (String key : a.names()) {
            FlowValue x = a.get(key), y = b.get(key);
            if (y != null && (!Objects.equals(x.range(), y.range()) || x.nullness() != y.nullness())) {
                keys.add(key);
            }
        }
        keys.removeIf(k -> !a.has(k) || !b.has(k));
        if (keys.size() < 2) {
            return EMPTY;
        }
        if (keys.size() > 12) {
            // Сначала значения с точными константами, null и возможным нулевым делителем.
            keys = new LinkedHashSet<>(keys.stream()
                    .sorted(Comparator.<String>comparingInt(k -> priority(a.get(k)) + priority(b.get(k)))
                            .reversed()
                            .thenComparing(k -> k))
                    .limit(12)
                    .toList());
        }
        int maxArms = Math.min(24, 96 / keys.size());
        List<Map<String, FlowValue>> result = new ArrayList<>();
        for (FlowState source : List.of(a, b)) {
            List<Map<String, FlowValue>> variants = source.alternatives.arms;
            if (variants.isEmpty()) {
                variants = List.of(Map.of());
            }
            for (Map<String, FlowValue> variant : variants) {
                Map<String, FlowValue> values = new HashMap<>();
                for (String key : keys) {
                    values.put(key, variant.getOrDefault(key, source.get(key)));
                }
                if (!result.contains(values)) {
                    result.add(Map.copyOf(values));
                }
                if (result.size() > maxArms) {
                    return EMPTY;
                }
            }
        }
        return new Alternatives(List.copyOf(result));
    }

    private static int priority(FlowValue value) {
        return value.isNull() || value.isConstant(0) ? 3 : value.numeric() && value.min() == value.max() ? 2 : 1;
    }

    public Alternatives forget(String key) {
        if (arms.isEmpty() || !arms.getFirst().containsKey(key)) {
            return this;
        }
        if (arms.getFirst().size() <= 2) {
            return EMPTY;
        }
        return new Alternatives(arms.stream()
                .map(arm -> {
                    HashMap<String, FlowValue> next = new HashMap<>(arm);
                    next.remove(key);
                    return Map.copyOf(next);
                })
                .toList());
    }

    public Alternatives restrict(Map<String, FlowValue> values) {
        return restrict(values, null);
    }

    // Сначала считаем выражение внутри каждой ветви. Декартово произведение
    // независимых интервалов создало бы пары, которых в программе не было.
    public IntegralRange evaluate(Term expression) {
        IntegralRange result = null;
        for (Map<String, FlowValue> arm : arms) {
            IntegralRange range = evaluate(expression, arm);
            if (range == null) {
                return null;
            }
            result = result == null ? range : result.union(range);
        }
        return result;
    }

    public static IntegralRange evaluate(Term expression, Map<String, FlowValue> arm) {
        if (expression instanceof SmtFormula.Input input) {
            FlowValue value = arm.get(input.name());
            if (value == null || !value.numeric()
                    || input.kind() != SmtFormula.Kind.INT && input.kind() != SmtFormula.Kind.LONG
                    || value.range().wide() != (input.kind() == SmtFormula.Kind.LONG)) {
                return null;
            }
            return value.range();
        }
        if (expression instanceof SmtFormula.Literal number) {
            return IntegralRange.constant(number.value(), number.wide());
        }
        if (expression instanceof SmtFormula.Cast cast) {
            IntegralRange operand = evaluate(cast.value(), arm);
            return operand == null ? null : operand.cast(cast.type());
        }
        if (expression instanceof SmtFormula.Operation operation) {
            IntegralRange left = evaluate(operation.left(), arm);
            IntegralRange right = evaluate(operation.right(), arm);
            return left == null || right == null ? null : left.arithmetic(operation.op(), right);
        }
        return null;
    }

    public static boolean allows(Comparison test, Map<String, FlowValue> arm) {
        if (test == null) {
            return true;
        }
        IntegralRange left = evaluate(test.left(), arm);
        IntegralRange right = evaluate(test.right(), arm);
        return left == null || right == null || left.restrict(test.op(), right) != null;
    }

    public Alternatives restrict(Map<String, FlowValue> values, Comparison test) {
        if (arms.isEmpty()) {
            return this;
        }
        List<Map<String, FlowValue>> possible = new ArrayList<>();
        for (Map<String, FlowValue> arm : arms) {
            if (allows(test, arm)
                    && arm.entrySet().stream().allMatch(e -> overlaps(e.getValue(), values.get(e.getKey())))) {
                possible.add(arm);
            }
        }
        if (possible.size() == arms.size()) {
            return this;
        }
        if (possible.isEmpty()) {
            return test == null ? EMPTY : null;
        }
        for (String key : possible.getFirst().keySet()) {
            FlowValue current = values.get(key);
            FlowValue common = possible.getFirst().get(key);
            for (int i = 1; i < possible.size(); i++) {
                common = common.join(possible.get(i).get(key));
            }
            if (current.numeric() && common.numeric()) {
                IntegralRange range = current.range().intersect(common.range());
                if (range != null) {
                    values.put(key, current.withRange(range));
                }
            } else if (common.isNull() || common.isNotNull()) {
                values.put(key, current.withNullness(common.nullness(), common.reason(), common.origin()));
            }
        }
        return possible.size() == 1 ? EMPTY : new Alternatives(List.copyOf(possible));
    }

    private boolean overlaps(FlowValue a, FlowValue b) {
        if (a.numeric() && b.numeric()) {
            return a.range().intersect(b.range()) != null;
        }
        return !(a.isNull() && b.isNotNull() || a.isNotNull() && b.isNull());
    }
}
