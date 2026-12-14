package ru.akvine.zond.rules.flow;

import com.github.javaparser.ast.expr.BinaryExpr.Operator;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;

/**
 * Множество целых чисел из нескольких непересекающихся отрезков. Условие x != 0 оставляет два
 * отрезка. При исчерпании бюджета расширяем множество до оболочки и не теряем достижимых значений.
 * wide обозначает арифметику long даже у диапазона из единственного числа 0L.
 */
public final class IntegralRange {
    private static final int MAX_PARTS = 4;
    private static final IntegralRange INT = of(Integer.MIN_VALUE, Integer.MAX_VALUE, false);
    private static final IntegralRange LONG = of(Long.MIN_VALUE, Long.MAX_VALUE, true);

    public record Span(long low, long high) {}

    public List<Span> spans() {
        return parts;
    }

    private final List<Span> parts;
    private final boolean wide;

    private IntegralRange(List<Span> parts, boolean wide) {
        this.parts = parts;
        this.wide = wide;
    }

    public static IntegralRange full(boolean wide) {
        return wide ? LONG : INT;
    }

    public static IntegralRange type(String type) {
        return switch (type) {
            case "byte" -> of(Byte.MIN_VALUE, Byte.MAX_VALUE, false);
            case "short" -> of(Short.MIN_VALUE, Short.MAX_VALUE, false);
            case "char" -> of(Character.MIN_VALUE, Character.MAX_VALUE, false);
            case "boolean" -> of(0, 1, false);
            case "long" -> LONG;
            default -> INT;
        };
    }

    public static IntegralRange limit(String owner, String field) {
        if (!"MIN_VALUE".equals(field) && !"MAX_VALUE".equals(field)) {
            return null;
        }
        String type =
                switch (owner) {
                    case "Long", "java.lang.Long" -> "long";
                    case "Integer", "java.lang.Integer" -> "int";
                    case "Short", "java.lang.Short" -> "short";
                    case "Byte", "java.lang.Byte" -> "byte";
                    case "Character", "java.lang.Character" -> "char";
                    default -> null;
                };
        if (type == null) {
            return null;
        }
        IntegralRange bounds = type(type);
        return constant("MIN_VALUE".equals(field) ? bounds.min() : bounds.max(), bounds.wide());
    }

    public static IntegralRange constant(long n, boolean wide) {
        long value = wide ? n : (int) n;
        return of(value, value, wide);
    }

    public static IntegralRange of(long low, long high, boolean wide) {
        if (low > high || !wide && (low < Integer.MIN_VALUE || high > Integer.MAX_VALUE)) {
            return full(wide);
        }
        return new IntegralRange(List.of(new Span(low, high)), wide);
    }

    public long min() {
        return parts.getFirst().low();
    }

    public long max() {
        return parts.getLast().high();
    }

    public boolean wide() {
        return wide;
    }

    public boolean single() {
        return min() == max();
    }

    public boolean contains(long value) {
        for (Span part : parts) {
            if (value >= part.low && value <= part.high) {
                return true;
            }
        }
        return false;
    }

    public boolean overlaps(IntegralRange other) {
        for (Span a : parts) {
            for (Span b : other.parts) {
                if (a.low <= b.high && b.low <= a.high) {
                    return true;
                }
            }
        }
        return false;
    }

    private IntegralRange asWidth(boolean width) {
        return wide == width ? this : new IntegralRange(parts, width);
    }

    public IntegralRange union(IntegralRange other) {
        if (equals(other)) {
            return this;
        }
        boolean width = wide || other.wide;
        if (parts.size() == 1 && min() <= other.min() && max() >= other.max()) {
            return asWidth(width);
        }
        if (other.parts.size() == 1 && other.min() <= min() && other.max() >= max()) {
            return other.asWidth(width);
        }
        List<Span> all = new ArrayList<>(parts);
        all.addAll(other.parts);
        all.sort(Comparator.comparingLong(Span::low));
        List<Span> merged = new ArrayList<>();
        Span current = all.getFirst();
        for (int i = 1; i < all.size(); i++) {
            Span next = all.get(i);
            if (current.high == Long.MAX_VALUE || next.low <= current.high + 1) {
                current = new Span(current.low, Math.max(current.high, next.high));
            } else {
                merged.add(current);
                current = next;
            }
        }
        merged.add(current);
        return normalized(merged, width);
    }

    // Пустой результат пересечения означает недостижимую ветку.
    private static IntegralRange normalized(List<Span> sorted, boolean width) {
        if (sorted.isEmpty()) {
            return null;
        }
        if (sorted.size() > MAX_PARTS) {
            return of(sorted.getFirst().low, sorted.getLast().high, width);
        }
        return new IntegralRange(List.copyOf(sorted), width);
    }

    public IntegralRange intersect(IntegralRange other) {
        if (other.parts.size() == 1 && other.min() <= min() && other.max() >= max()) {
            return this;
        }
        if (parts.size() == 1 && min() <= other.min() && max() >= other.max()) {
            return other.asWidth(wide);
        }
        List<Span> result = new ArrayList<>();
        for (Span a : parts) {
            for (Span b : other.parts) {
                long lo = Math.max(a.low, b.low);
                long hi = Math.min(a.high, b.high);
                if (lo <= hi) {
                    result.add(new Span(lo, hi));
                }
            }
        }
        return normalized(result, wide);
    }

    public IntegralRange excluding(long value) {
        if (!contains(value)) {
            return this;
        }
        List<Span> result = new ArrayList<>();
        for (Span span : parts) {
            if (value < span.low || value > span.high) {
                result.add(span);
            } else {
                if (value > span.low) {
                    result.add(new Span(span.low, value - 1));
                }
                if (value < span.high) {
                    result.add(new Span(value + 1, span.high));
                }
            }
        }
        return normalized(result, wide);
    }

    /** Какие значения левого операнда могут удовлетворить сравнению хотя бы с одним правым. */
    public IntegralRange restrict(Operator op, IntegralRange other) {
        return switch (op) {
            case EQUALS -> intersect(other);
            case NOT_EQUALS -> other.single() ? excluding(other.min()) : this;
            case LESS -> other.max() == Long.MIN_VALUE ? null : intersect(of(Long.MIN_VALUE, other.max() - 1, true));
            case LESS_EQUALS -> intersect(of(Long.MIN_VALUE, other.max(), true));
            case GREATER -> other.min() == Long.MAX_VALUE ? null : intersect(of(other.min() + 1, Long.MAX_VALUE, true));
            case GREATER_EQUALS -> intersect(of(other.min(), Long.MAX_VALUE, true));
            default -> this;
        };
    }

    public IntegralRange cast(String type) {
        IntegralRange limit = type(type);
        if (min() >= limit.min() && max() <= limit.max()) {
            return asWidth(limit.wide);
        }
        if (!single()) {
            return limit;
        }
        long value =
                switch (type) {
                    case "byte" -> (byte) min();
                    case "char" -> (char) min();
                    case "short" -> (short) min();
                    default -> (int) min();
                };
        return constant(value, false);
    }

    public IntegralRange widen(IntegralRange next) {
        IntegralRange bounds = full(wide || next.wide);
        if (next.min() < min() || next.max() > max()) {
            return of(
                    next.min() < min() ? bounds.min() : min(), next.max() > max() ? bounds.max() : max(), bounds.wide);
        }
        return next;
    }

    public IntegralRange arithmetic(Operator op, IntegralRange other) {
        boolean shift =
                op == Operator.LEFT_SHIFT || op == Operator.SIGNED_RIGHT_SHIFT || op == Operator.UNSIGNED_RIGHT_SHIFT;
        boolean width = wide || !shift && other.wide;
        IntegralRange result = null;
        for (Span a : parts) {
            for (Span b : other.parts) {
                IntegralRange part = calculate(a, op, b, width);
                result = result == null ? part : result.union(part);
                if (result.equals(full(width))) {
                    return result;
                }
            }
        }
        return result;
    }

    private static IntegralRange calculate(Span a, Operator op, Span b, boolean width) {
        if (a.low == a.high && b.low == b.high) {
            return exact(a.low, op, b.low, width);
        }
        try {
            return switch (op) {
                case PLUS -> of(Math.addExact(a.low, b.low), Math.addExact(a.high, b.high), width);
                case MINUS -> of(Math.subtractExact(a.low, b.high), Math.subtractExact(a.high, b.low), width);
                case MULTIPLY -> extrema(
                        Math.multiplyExact(a.low, b.low),
                        Math.multiplyExact(a.low, b.high),
                        Math.multiplyExact(a.high, b.low),
                        Math.multiplyExact(a.high, b.high),
                        width);
                case DIVIDE -> quotient(a, b, width);
                case REMAINDER -> remainder(a, b, width);
                case LEFT_SHIFT, SIGNED_RIGHT_SHIFT, UNSIGNED_RIGHT_SHIFT -> shifts(a, op, b, width);
                case BINARY_OR -> {
                    if (a.high < 0 || b.high < 0) {
                        yield of(full(width).min(), -1, width);
                    }
                    if (a.low >= 0 && b.low >= 0) {
                        yield of(Math.max(a.low, b.low), full(width).max(), width);
                    }
                    yield a.low > 0 || b.low > 0 ? full(width).excluding(0) : full(width);
                }
                case XOR -> {
                    if (a.low == -1 && a.high == -1) {
                        yield of(~b.high, ~b.low, width);
                    }
                    if (b.low == -1 && b.high == -1) {
                        yield of(~a.high, ~a.low, width);
                    }
                    yield full(width);
                }
                case BINARY_AND -> {
                    if (a.low >= 0 || b.low >= 0) {
                        long bound =
                                Math.min(a.low >= 0 ? a.high : Long.MAX_VALUE, b.low >= 0 ? b.high : Long.MAX_VALUE);
                        yield of(0, bound, width);
                    }
                    yield full(width);
                }
                default -> full(width);
            };
        } catch (ArithmeticException overflow) {
            return full(width);
        }
    }

    /** JVM учитывает только пять или шесть младших битов расстояния в зависимости от левого операнда. */
    public static IntegralRange shifts(Span input, Operator op, Span distances, boolean wide) {
        int mask = wide ? 63 : 31;
        long difference = distances.high - distances.low;
        int last = difference < 0 ? mask : (int) Math.min(mask, difference);
        IntegralRange result = null;
        for (int i = 0; i <= last; i++) {
            int distance = ((int) distances.low + i) & mask;
            IntegralRange part = shift(input, op, distance, wide);
            result = result == null ? part : result.union(part);
            if (result.equals(full(wide))) {
                return result;
            }
        }
        return result;
    }

    public static IntegralRange shift(Span input, Operator op, int distance, boolean wide) {
        if (distance == 0) {
            return of(input.low, input.high, wide);
        }
        if (op == Operator.LEFT_SHIFT) {
            // Левый сдвиг монотонен, пока не меняется отбрасываемый префикс вместе с будущим знаком.
            int prefix = (wide ? 63 : 31) - distance;
            if (input.low >> prefix != input.high >> prefix) {
                return full(wide);
            }
        }
        long low = evaluate(input.low, op, distance, wide);
        long high = evaluate(input.high, op, distance, wide);
        if (op == Operator.UNSIGNED_RIGHT_SHIFT && input.low < 0 && input.high >= 0) {
            return of(0, high, wide).union(of(low, evaluate(-1, op, distance, wide), wide));
        }
        return of(low, high, wide);
    }

    private static IntegralRange extrema(long a, long b, long c, long d, boolean width) {
        return of(Math.min(Math.min(a, b), Math.min(c, d)), Math.max(Math.max(a, b), Math.max(c, d)), width);
    }

    private static IntegralRange quotient(Span a, Span b, boolean width) {
        if (b.low <= 0 && b.high >= 0) {
            return full(width);
        }
        // MIN_VALUE / -1 переполняется даже при делении. Экстремумы на углах тогда недостаточны.
        if (a.low == full(width).min() && b.high == -1) {
            return full(width);
        }
        return extrema(a.low / b.low, a.low / b.high, a.high / b.low, a.high / b.high, width);
    }

    private static IntegralRange remainder(Span a, Span b, boolean width) {
        if (b.low == 0 && b.high == 0) {
            return full(width);
        }
        long bound = b.low == Long.MIN_VALUE ? Long.MAX_VALUE : Math.max(Math.abs(b.low), Math.abs(b.high)) - 1;
        return of(Math.max(Math.min(a.low, 0), -bound), Math.min(Math.max(a.high, 0), bound), width);
    }

    // Для констант намеренно сохраняем переполнение Java и маскирование величины сдвига.
    private static IntegralRange exact(long a, Operator op, long b, boolean width) {
        if ((op == Operator.DIVIDE || op == Operator.REMAINDER) && b == 0) {
            return full(width);
        }
        return switch (op) {
            case PLUS, MINUS, MULTIPLY, DIVIDE, REMAINDER, BINARY_AND, BINARY_OR, XOR,
                    LEFT_SHIFT, SIGNED_RIGHT_SHIFT, UNSIGNED_RIGHT_SHIFT -> constant(evaluate(a, op, b, width), width);
            default -> full(width);
        };
    }

    /** Вычисляет одно целочисленное выражение по правилам JVM, в том числе переполнение и сдвиги. */
    public static long evaluate(long a, Operator op, long b, boolean width) {
        long value;
        switch (op) {
            case PLUS -> value = a + b;
            case MINUS -> value = a - b;
            case MULTIPLY -> value = a * b;
            case DIVIDE -> value = a / b;
            case REMAINDER -> value = a % b;
            case BINARY_AND -> value = a & b;
            case BINARY_OR -> value = a | b;
            case XOR -> value = a ^ b;
            case LEFT_SHIFT -> value = width ? a << b : (int) a << b;
            case SIGNED_RIGHT_SHIFT -> value = width ? a >> b : (int) a >> b;
            case UNSIGNED_RIGHT_SHIFT -> value = width ? a >>> b : (int) a >>> b;
            default -> throw new IllegalArgumentException("Неизвестная целочисленная операция " + op);
        }
        return width ? value : (int) value;
    }

    @Override
    public boolean equals(Object other) {
        return other instanceof IntegralRange r && wide == r.wide && parts.equals(r.parts);
    }

    @Override
    public int hashCode() {
        return 31 * parts.hashCode() + Boolean.hashCode(wide);
    }

    @Override
    public String toString() {
        return parts.stream()
                .map(part -> part.low == part.high ? Long.toString(part.low) : "[" + part.low + ", " + part.high + "]")
                .collect(java.util.stream.Collectors.joining(" или "));
    }
}
