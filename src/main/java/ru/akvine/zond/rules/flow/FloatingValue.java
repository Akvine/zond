package ru.akvine.zond.rules.flow;

import com.github.javaparser.ast.expr.BinaryExpr.Operator;
import java.util.Set;

/** Точная константа, в том числе -0.0, либо множество допустимых классов чисел IEEE 754. */
record FloatingValue(boolean single, Double exact, int classes) {
    private static final int FINITE = 1, NAN = 2, INFINITE = 4;
    private static final int ANY = FINITE | NAN | INFINITE;
    private static final Set<String> OWNERS = Set.of("Float", "Double", "java.lang.Float", "java.lang.Double");

    public static boolean supports(String type) {
        return "float".equals(type) || "double".equals(type);
    }

    public static FloatingValue unknown(String type) {
        return new FloatingValue("float".equals(type), null, ANY);
    }

    public static FloatingValue of(double x, boolean single) {
        double n = single ? (float) x : x;
        return new FloatingValue(single, n, Double.isNaN(n) ? NAN : Double.isInfinite(n) ? INFINITE : FINITE);
    }

    public static FloatingValue constant(String owner, String name) {
        if (!OWNERS.contains(owner)) {
            return null;
        }
        boolean single = owner.endsWith("Float");
        return switch (name) {
            case "NaN" -> of(Double.NaN, single);
            case "POSITIVE_INFINITY" -> of(Double.POSITIVE_INFINITY, single);
            case "NEGATIVE_INFINITY" -> of(Double.NEGATIVE_INFINITY, single);
            case "MAX_VALUE" -> of(single ? Float.MAX_VALUE : Double.MAX_VALUE, single);
            case "MIN_VALUE" -> of(single ? Float.MIN_VALUE : Double.MIN_VALUE, single);
            case "MIN_NORMAL" -> of(single ? Float.MIN_NORMAL : Double.MIN_NORMAL, single);
            default -> null;
        };
    }

    public static FloatingValue convert(FlowValue value, boolean single) {
        FloatingValue fp = value.fp();
        if (fp != null) {
            if (fp.single == single) {
                return fp;
            }
            if (fp.exact != null) {
                return of(fp.exact, single);
            }
            int flags = single && (fp.classes & FINITE) != 0 ? fp.classes | INFINITE : fp.classes;
            return new FloatingValue(single, null, flags);
        }
        if (value.isConstant()) {
            return of(single ? (double) (float) value.min() : (double) value.min(), single);
        }
        return new FloatingValue(single, null, value.numeric() ? FINITE : ANY);
    }

    public FloatingValue join(FloatingValue other) {
        if (equals(other)) {
            return this;
        }
        return new FloatingValue(single && other.single, null, classes | other.classes);
    }

    public FloatingValue negate() {
        return exact == null ? this : of(-exact, single);
    }

    public boolean nonFinite() {
        return (classes & FINITE) == 0;
    }

    public boolean zero() {
        return exact != null && exact == 0.0;
    }

    public boolean nan() {
        return classes == NAN;
    }

    public boolean known() {
        return exact != null || classes != ANY;
    }

    public String description() {
        if (classes == NAN) {
            return "NaN";
        }
        if (classes == INFINITE) {
            return exact == null ? "бесконечность" : exact.toString();
        }
        return "NaN или бесконечность";
    }

    public static int check(String owner, String name) {
        if (!OWNERS.contains(owner)) {
            return 0;
        }
        return switch (name) {
            case "isNaN" -> NAN;
            case "isInfinite" -> INFINITE;
            case "isFinite" -> FINITE;
            default -> 0;
        };
    }

    public FloatingValue refine(int test, boolean positive) {
        int filtered = classes & (positive ? test : ~test);
        if (filtered == 0) {
            return null;
        }
        return filtered == NAN ? of(Double.NaN, single) : new FloatingValue(single, exact, filtered);
    }

    private static boolean useFloat(FlowValue a, FlowValue b) {
        return (a.fp() == null || a.fp().single) && (b.fp() == null || b.fp().single);
    }

    public static Boolean compare(FlowValue a, Operator op, FlowValue b) {
        boolean single = useFloat(a, b);
        FloatingValue x = convert(a, single), y = convert(b, single);
        if (x.nan() || y.nan()) {
            return op == Operator.NOT_EQUALS;
        }
        if (x.exact == null || y.exact == null) {
            return null;
        }
        double l = x.exact, r = y.exact;
        return switch (op) {
            case EQUALS -> l == r;
            case NOT_EQUALS -> l != r;
            case LESS -> l < r;
            case LESS_EQUALS -> l <= r;
            case GREATER -> l > r;
            case GREATER_EQUALS -> l >= r;
            default -> null;
        };
    }

    public static FloatingValue arithmetic(FlowValue a, Operator op, FlowValue b) {
        boolean single = useFloat(a, b);
        FloatingValue x = convert(a, single), y = convert(b, single);
        if (op != Operator.PLUS
                && op != Operator.MINUS
                && op != Operator.MULTIPLY
                && op != Operator.DIVIDE
                && op != Operator.REMAINDER) {
            return new FloatingValue(single, null, ANY);
        }
        if (x.nan() || y.nan()) {
            return of(Double.NaN, single);
        }
        if (x.exact == null || y.exact == null) {
            if (y.zero() && op == Operator.DIVIDE) {
                return new FloatingValue(single, null, NAN | INFINITE);
            }
            if (y.zero() && op == Operator.REMAINDER) {
                return of(Double.NaN, single);
            }
            return new FloatingValue(single, null, ANY);
        }
        double l = x.exact, r = y.exact;
        // Вычисляем float непосредственно, чтобы не округлять результат дважды.
        return of(
                switch (op) {
                    case PLUS -> single ? (float) l + (float) r : l + r;
                    case MINUS -> single ? (float) l - (float) r : l - r;
                    case MULTIPLY -> single ? (float) l * (float) r : l * r;
                    case DIVIDE -> single ? (float) l / (float) r : l / r;
                    case REMAINDER -> single ? (float) l % (float) r : l % r;
                    default -> throw new IllegalArgumentException(op.name());
                },
                single);
    }
}
