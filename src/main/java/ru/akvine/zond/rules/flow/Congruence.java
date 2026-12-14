package ru.akvine.zond.rules.flow;

import static ru.akvine.zond.rules.flow.SmtFormula.*;

/** x ≡ r mod m, m=0 обозначает конкретное число. При переполнении сохраняются младшие биты. */
record Congruence(long r, long m) {
    private static final Congruence TOP = new Congruence(0, 1);

    public static Congruence read(Term t, FlowState state) {
        if (t instanceof Literal n) {
            return new Congruence(n.value(), 0);
        }
        if (t instanceof Input x) {
            FlowValue value = state.get(x.name());
            if (value != null && value.isConstant()) {
                return new Congruence(value.min(), 0);
            }
            return state.residues.getOrDefault(x.name(), TOP);
        }
        if (!(t instanceof Operation op)) {
            return TOP;
        }
        Congruence a = read(op.left(), state), b = read(op.right(), state);
        // Операции int и long сохраняют остаток по модулю 2^32.
        long mod = 1L << 32;
        return switch (op.op()) {
            case PLUS, MINUS -> new Congruence(
                    op.op() == com.github.javaparser.ast.expr.BinaryExpr.Operator.PLUS ? a.r + b.r : a.r - b.r,
                    gcd(gcd(mod, a.m), b.m));
            case MULTIPLY -> new Congruence(a.r * b.r, gcd(gcd(mod, a.m * b.m), gcd(mod, gcd(a.r * b.m, a.m * b.r))));
            default -> TOP;
        };
    }

    private static long gcd(long a, long b) {
        while (b != 0) {
            long next = a % b;
            a = b;
            b = next;
        }
        return Math.abs(a);
    }

    public Congruence join(Congruence other) {
        if (equals(other)) {
            return this;
        }
        return new Congruence(r, gcd(gcd(m, other.m), gcd(1L << 32, r - other.r)));
    }

    public void store(String name, FlowState state) {
        if (m > 1) {
            state.residues.put(name, this);
        }
    }

    public IntegralRange intersect(IntegralRange range) {
        if (m <= 1) {
            return range;
        }
        long mod = Math.floorMod(r, m);
        long up = Math.floorMod(mod - Math.floorMod(range.min(), m), m);
        long down = Math.floorMod(Math.floorMod(range.max(), m) - mod, m);
        if (range.min() > Long.MAX_VALUE - up || range.max() < Long.MIN_VALUE + down) {
            return null;
        }
        long lo = range.min() + up, hi = range.max() - down;
        return lo > hi ? null : range.intersect(IntegralRange.of(lo, hi, range.wide()));
    }

    public Long remainder(long divisor, FlowValue numerator) {
        if (divisor == 0 || divisor == Long.MIN_VALUE || m <= 1 || m % divisor != 0) {
            return null;
        }
        long d = Math.abs(divisor);
        long value = Math.floorMod(r, d);
        if (value == 0 || numerator.min() >= 0) {
            return value;
        }
        return numerator.max() < 0 ? value - d : null;
    }
}
