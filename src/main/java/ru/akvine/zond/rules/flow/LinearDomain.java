package ru.akvine.zond.rules.flow;

import static java.math.BigInteger.*;
import static ru.akvine.zond.rules.flow.SmtBackend.Verdict;
import static ru.akvine.zond.rules.flow.SmtFormula.*;

import com.github.javaparser.ast.expr.BinaryExpr.Operator;
import java.math.BigInteger;
import java.util.*;
import java.util.Map.Entry;

/**
 * Линейные ограничения над целыми. Для порядка требуется отсутствие переполнения,
 * для равенства достаточно доказать однозначность разности по модулю разрядности.
 */
record LinearDomain(List<Row> rows) {
    static final LinearDomain EMPTY = new LinearDomain(List.of());
    private static final int MAX_ROWS = 48;
    // sum(a_i * x_i) <= b
    public record Row(Map<Input, BigInteger> a, BigInteger b) {
        public Row scale(BigInteger k) {
            HashMap<Input, BigInteger> next = new HashMap<Input, BigInteger>();
            if (k.signum() != 0) {
                a.forEach((v, n) -> next.put(v, n.multiply(k)));
            }
            return new Row(Map.copyOf(next), b.multiply(k));
        }

        public Row plus(Row r) {
            HashMap<Input, BigInteger> next = new HashMap<>(a);
            r.a.forEach((v, n) -> next.merge(v, n, BigInteger::add));
            next.values().removeIf(ZERO::equals);
            return new Row(Map.copyOf(next), b.add(r.b));
        }

        public Row reverse() {
            return scale(ONE.negate());
        }

        public Row strict() {
            return new Row(a, b.subtract(ONE));
        }
    }

    public record Form(Row row, boolean wide, BigInteger min, BigInteger max) {}

    public static Form read(Term t, FlowState state, boolean modular) {
        if (t instanceof Input x && (x.kind() == Kind.INT || x.kind() == Kind.LONG || x.kind() == Kind.LENGTH)) {
            IntegralRange r = x.domain(state);
            return r == null
                    ? null
                    : new Form(new Row(Map.of(x, ONE), ZERO), r.wide(), valueOf(r.min()), valueOf(r.max()));
        }
        if (t instanceof Literal n) {
            BigInteger k = valueOf(n.wide() ? n.value() : (int) n.value());
            return new Form(new Row(Map.of(), k.negate()), n.wide(), k, k);
        }
        if (!(t instanceof Operation op)) {
            return null;
        }
        Form l = read(op.left(), state, modular);
        Form r = read(op.right(), state, modular);
        if (l == null || r == null || !compatible(l, r)) {
            return null;
        }
        BigInteger low, high;
        Row row;
        switch (op.op()) {
            case PLUS -> {
                row = l.row.plus(r.row);
                low = l.min.add(r.min);
                high = l.max.add(r.max);
            }
            case MINUS -> {
                row = l.row.plus(r.row.reverse());
                low = l.min.subtract(r.max);
                high = l.max.subtract(r.min);
            }
            case MULTIPLY -> {
                Form factor = l.row.a.isEmpty() ? l : r, x = factor == l ? r : l;
                if (!factor.row.a.isEmpty()) {
                    return null;
                }
                BigInteger k = factor.row.b.negate();
                row = x.row.scale(k);
                BigInteger first = x.min.multiply(k), second = x.max.multiply(k);
                low = first.min(second);
                high = first.max(second);
            }
            default -> {
                return null;
            }
        }
        boolean wide = l.wide || r.wide;
        if (!modular && Math.max(low.bitLength(), high.bitLength()) > (wide ? 63 : 31)) {
            return null;
        }
        return new Form(row, wide, low, high);
    }

    // Знаковое расширение уже переполненного int до long не сохраняет линейную форму.
    public static boolean compatible(Form first, Form second) {
        if (first.wide == second.wide) {
            return true;
        }
        Form narrow = first.wide ? second : first;
        return narrow.min.bitLength() <= 31 && narrow.max.bitLength() <= 31;
    }

    private static Row difference(Comparison c, FlowState state) {
        boolean modular = c.op() == Operator.EQUALS || c.op() == Operator.NOT_EQUALS;
        Form a = read(c.left(), state, modular);
        Form b = read(c.right(), state, modular);
        if (a == null || b == null || !compatible(a, b)) {
            return null;
        }
        Row delta = a.row.plus(b.row.reverse());
        int width = a.wide || b.wide ? 64 : 32;
        if (!modular || Math.max(a.min.bitLength(), a.max.bitLength()) < width
                && Math.max(b.min.bitLength(), b.max.bitLength()) < width) {
            return delta;
        }
        // (x + y == z + y) эквивалентно x == z даже при переполнении.
        // Чтобы заменить равенство по модулю обычным, исключаем все ненулевые
        // кратные 2^N из диапазона разности после сокращения общих слагаемых.
        BigInteger low = delta.b.negate();
        BigInteger high = low;
        for (Entry<Input, BigInteger> part : delta.a.entrySet()) {
            IntegralRange domain = part.getKey().domain(state);
            BigInteger first = part.getValue().multiply(valueOf(domain.min()));
            BigInteger last = part.getValue().multiply(valueOf(domain.max()));
            low = low.add(first.min(last));
            high = high.add(first.max(last));
        }
        BigInteger modulus = ONE.shiftLeft(width);
        return low.compareTo(modulus.negate()) > 0 && high.compareTo(modulus) < 0 ? delta : null;
    }

    private static List<Row> constraints(Row row, Operator op) {
        return switch (op) {
            case EQUALS -> List.of(row, row.reverse());
            case LESS_EQUALS -> List.of(row);
            case LESS -> List.of(row.strict());
            case GREATER_EQUALS -> List.of(row.reverse());
            case GREATER -> List.of(row.reverse().strict());
            default -> List.of();
        };
    }

    public LinearDomain assume(Comparison c, FlowState state) {
        if (c == null || rows.size() >= 16) {
            return this;
        }
        Row row = difference(c, state);
        if (row == null || row.a.isEmpty()) {
            return this;
        }
        ArrayList<LinearDomain.Row> next = new ArrayList<>(rows);
        for (Row part : constraints(row, c.op())) {
            if (!next.contains(part)) {
                next.add(part);
            }
        }
        return new LinearDomain(List.copyOf(next));
    }

    public LinearDomain forget(String name) {
        if (rows.isEmpty()) {
            return this;
        }
        // Проекция на общие переменные до перезаписи. Из x<=t и t<=y остаётся x<=y.
        ArrayList<LinearDomain.Row> kept = new ArrayList<Row>();
        ArrayList<LinearDomain.Row> removed = new ArrayList<Row>();
        for (Row row : rows) {
            if (row.a.keySet().stream().anyMatch(i -> i.name().equals(name))) {
                removed.add(row);
            } else {
                kept.add(row);
            }
        }
        if (removed.isEmpty()) {
            return this;
        }
        for (Row p : removed) {
            for (Entry<Input, BigInteger> entry : p.a.entrySet()) {
                if (!entry.getKey().name().equals(name) || entry.getValue().signum() <= 0) {
                    continue;
                }
                for (Row m : removed) {
                    BigInteger b = m.a.getOrDefault(entry.getKey(), ZERO);
                    if (b.signum() >= 0 || kept.size() >= 16) {
                        continue;
                    }
                    LinearDomain.Row combined = p.scale(b.negate()).plus(m.scale(entry.getValue()));
                    if (combined.a.isEmpty()
                            || combined.b.bitLength() > 128
                            || combined.a.keySet().stream()
                                    .anyMatch(i -> i.name().equals(name))
                            || combined.a.values().stream().anyMatch(v -> v.bitLength() > 64)) {
                        continue;
                    }
                    if (!kept.contains(combined)) {
                        kept.add(combined);
                    }
                }
            }
        }
        return new LinearDomain(List.copyOf(kept));
    }

    // Уточнение интервалов проекцией каждой строки на одну координату.
    public boolean reduce(FlowState state) {
        for (Row row : rows) {
            BigInteger min = ZERO;
            boolean supported = true;
            for (Entry<Input, BigInteger> part : row.a.entrySet()) {
                IntegralRange domain = part.getKey().domain(state);
                if (domain == null) {
                    supported = false;
                    break;
                }
                BigInteger a = part.getValue();
                min = min.add(a.multiply(valueOf(a.signum() > 0 ? domain.min() : domain.max())));
            }
            if (!supported) {
                continue;
            }
            BigInteger room = row.b.subtract(min);
            if (room.signum() < 0) {
                return false;
            }
            for (Entry<Input, BigInteger> part : row.a.entrySet()) {
                Input x = part.getKey();
                if (x.kind() != Kind.INT && x.kind() != Kind.LONG) {
                    continue;
                }
                FlowValue value = state.get(x.name());
                IntegralRange range = value.range();
                BigInteger a = part.getValue();
                BigInteger step = room.divide(a.abs());
                BigInteger lo = valueOf(range.min());
                BigInteger hi = valueOf(range.max());
                if (a.signum() > 0) {
                    hi = hi.min(lo.add(step));
                } else {
                    lo = lo.max(hi.subtract(step));
                }
                IntegralRange narrowed =
                        range.intersect(IntegralRange.of(lo.longValueExact(), hi.longValueExact(), range.wide()));
                if (narrowed == null) {
                    return false;
                }
                if (!narrowed.equals(range)) {
                    state.refine(x.name(), value.withRange(narrowed));
                }
            }
        }
        return true;
    }

    public LinearDomain join(LinearDomain other) {
        if (this == other || rows.isEmpty()) {
            return this;
        }
        // На обоих путях сохраняется слабейшая из двух верхних границ одной линейной формы.
        ArrayList<LinearDomain.Row> merged = new ArrayList<Row>();
        for (Row row : rows) {
            other.rows.stream()
                    .filter(r -> r.a.equals(row.a))
                    .map(Row::b)
                    .min(BigInteger::compareTo)
                    .ifPresent(bound -> merged.add(new Row(row.a, row.b.max(bound))));
        }
        return new LinearDomain(List.copyOf(merged));
    }

    public boolean relates(Set<Input> inputs) {
        for (Row row : rows) {
            if (row.a.size() > 1 && !Collections.disjoint(row.a.keySet(), inputs)) {
                return true;
            }
        }
        return false;
    }

    public Verdict classify(Comparison c, Operator opposite, FlowState state) {
        if (rows.isEmpty() || c == null) {
            return Verdict.UNKNOWN;
        }
        Row goal = difference(c, state);
        if (goal == null || goal.a.isEmpty()) {
            return Verdict.UNKNOWN;
        }
        LinkedHashSet<Input> vars = new LinkedHashSet<>(goal.a.keySet());
        ArrayList<LinearDomain.Row> relevant = new ArrayList<Row>();
        boolean grew;
        do {
            grew = false;
            for (Row row : rows) {
                if (!Collections.disjoint(row.a.keySet(), vars) && !relevant.contains(row)) {
                    relevant.add(row);
                    grew |= vars.addAll(row.a.keySet());
                }
            }
        } while (grew);
        if (relevant.isEmpty() || vars.size() > 12) {
            return Verdict.UNKNOWN;
        }
        for (Input x : vars) {
            IntegralRange range = x.domain(state);
            if (range == null) {
                return Verdict.UNKNOWN;
            }
            relevant.add(new Row(Map.of(x, ONE), valueOf(range.max())));
            relevant.add(new Row(Map.of(x, ONE.negate()), valueOf(range.min()).negate()));
        }
        boolean yes = impossible(relevant, goal, c.op()), no = impossible(relevant, goal, opposite);
        return yes == no ? Verdict.UNKNOWN : yes ? Verdict.NEVER : Verdict.ALWAYS;
    }

    private boolean impossible(List<Row> base, Row row, Operator op) {
        if (op == Operator.NOT_EQUALS) {
            return impossible(base, row, Operator.LESS) && impossible(base, row, Operator.GREATER);
        }
        List<Row> system = new ArrayList<>(base);
        system.addAll(constraints(row, op));
        return octagon(system) || system.size() <= MAX_ROWS && eliminate(system);
    }

    // Граф разностей для +x и -x. Отрицательный цикл опровергает совместность.
    private boolean octagon(List<Row> system) {
        Map<Input, Integer> ids = new HashMap<>();
        for (LinearDomain.Row row : system) {
            for (Input x : row.a.keySet()) {
                ids.computeIfAbsent(x, k -> ids.size() * 2);
            }
        }
        int n = 2 * ids.size();
        BigInteger[][] d = new BigInteger[n][n];
        for (Row row : system) {
            if (row.a.isEmpty()
                    || row.a.size() > 2
                    || row.a.values().stream().anyMatch(a -> !a.abs().equals(ONE))) {
                continue;
            }
            Iterator<Input> terms = row.a.keySet().iterator();
            Input x = terms.next(), y = terms.hasNext() ? terms.next() : x;
            int i = ids.get(x) + (row.a.get(x).signum() < 0 ? 1 : 0);
            int j = ids.get(y) + (row.a.get(y).signum() < 0 ? 1 : 0);
            BigInteger b = x.equals(y) ? row.b.shiftLeft(1) : row.b;
            if (d[i][j ^ 1] == null || d[i][j ^ 1].compareTo(b) > 0) {
                d[i][j ^ 1] = d[j][i ^ 1] = b;
            }
        }
        for (int k = 0; k < n; k++) {
            for (int i = 0; i < n; i++) {
                if (d[i][k] == null) {
                    continue;
                }
                for (int j = 0; j < n; j++) {
                    if (d[k][j] != null) {
                        BigInteger bound = d[i][k].add(d[k][j]);
                        if (i == j && bound.signum() < 0) {
                            return true;
                        }
                        if (d[i][j] == null || d[i][j].compareTo(bound) > 0) {
                            d[i][j] = bound;
                        }
                    }
                }
            }
        }
        // Целочисленное замыкание. 2x <= 3 даёт x <= 1, в том числе для отрицательных границ.
        for (int i = 0; i < n; i += 2) {
            BigInteger upper = d[i][i + 1], lower = d[i + 1][i];
            if (upper != null
                    && lower != null
                    && upper.shiftRight(1).add(lower.shiftRight(1)).signum() < 0) {
                return true;
            }
        }
        return false;
    }

    // Проекция многогранника методом Фурье — Моцкина. При росте системы отказываемся от вывода.
    private boolean eliminate(List<Row> system) {
        Set<Input> inputs = new LinkedHashSet<>();
        system.forEach(row -> inputs.addAll(row.a.keySet()));
        for (Input x : inputs) {
            List<Row> plus = new ArrayList<>(), minus = new ArrayList<>(), next = new ArrayList<>();
            for (Row r : system) {
                int sign = r.a.getOrDefault(x, ZERO).signum();
                if (sign == 0) {
                    next.add(r);
                } else {
                    (sign > 0 ? plus : minus).add(r);
                }
            }
            for (Row p : plus) {
                for (Row m : minus) {
                    Row combined = p.scale(m.a.get(x).negate()).plus(m.scale(p.a.get(x)));
                    if (combined.a.isEmpty()) {
                        if (combined.b.signum() < 0) {
                            return true;
                        }
                    } else if (next.size() >= MAX_ROWS || combined.b.bitLength() > 256) {
                        return false;
                    } else if (!next.contains(combined)) {
                        next.add(combined);
                    }
                }
            }
            system = next;
        }
        return false;
    }
}
