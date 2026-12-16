package ru.akvine.zond.rules.flow;

import com.github.javaparser.ast.Node;

/**
 * Что известно о значении переменной или выражения в конкретной точке метода
 *
 * @param nullness может ли значение быть null
 * @param range    диапазоны целого числа либо null для нечислового значения
 *                 (false и true записываются как 0 и 1)
 * @param param    номер параметра метода, из которого значение пришло без изменений, либо -1
 * @param length   длина массива, если она известна, либо -1
 * @param reason   почему значение считается null либо не null - для текста находки
 * @param origin   место в коде, где это стало известно
 * @param dereferenced ненулевое значение доказано обращением в одной и той же точке на всех путях
 */
public record FlowValue(Nullness nullness, IntegralRange range, int param, long length, String reason, Node origin,
                        FloatingValue fp, boolean dereferenced) {
    public FlowValue(Nullness nullness, IntegralRange range, int param, long length, String reason, Node origin,
                     FloatingValue fp) {
        this(nullness, range, param, length, reason, origin, fp, false);
    }

    public FlowValue(Nullness nullness, IntegralRange range, int param, long length, String reason, Node origin) {
        this(nullness, range, param, length, reason, origin, null);
    }

    public static FlowValue floating(FloatingValue value) {
        return new FlowValue(Nullness.NOT_NULL, null, NO_PARAM, NO_LENGTH, "", null, value);
    }

    public FlowValue(Nullness nullness, boolean numeric, long min, long max, int param, long length, String reason, Node origin) {
        this(nullness, numeric ? IntegralRange.of(min, max, false) : null, param, length, reason, origin);
    }

    public boolean numeric() { return range != null; }
    public long min() { return numeric() ? range.min() : MIN; }
    public long max() { return numeric() ? range.max() : MAX; }

    public static FlowValue number(IntegralRange range) {
        return new FlowValue(Nullness.NOT_NULL, range, NO_PARAM, NO_LENGTH, "", null);
    }

    public static final long MIN = Integer.MIN_VALUE;
    public static final long MAX = Integer.MAX_VALUE;
    public static final int NO_PARAM = -1;
    public static final long NO_LENGTH = -1;

    private static final FlowValue UNKNOWN =
            new FlowValue(Nullness.UNKNOWN, false, MIN, MAX, NO_PARAM, NO_LENGTH, "", null);

    public enum Nullness {
        /** Точно null */
        NULL,
        /** Точно не null */
        NOT_NULL,
        /** Есть путь выполнения, на котором значение равно null */
        MAYBE_NULL,
        /** Ничего не известно: о таком значении находок нет */
        UNKNOWN
    }

    public static FlowValue unknown() {
        return UNKNOWN;
    }

    public static FlowValue parameter(int index) {
        return new FlowValue(Nullness.UNKNOWN, false, MIN, MAX, index, NO_LENGTH, "", null);
    }

    public static FlowValue nullValue(String reason, Node origin) {
        return new FlowValue(Nullness.NULL, false, MIN, MAX, NO_PARAM, NO_LENGTH, reason, origin);
    }

    public static FlowValue maybeNull(String reason, Node origin) {
        return new FlowValue(Nullness.MAYBE_NULL, false, MIN, MAX, NO_PARAM, NO_LENGTH, reason, origin);
    }

    public static FlowValue notNull(String reason, Node origin) {
        return new FlowValue(Nullness.NOT_NULL, false, MIN, MAX, NO_PARAM, NO_LENGTH, reason, origin);
    }

    public static FlowValue array(long length, Node origin) {
        return new FlowValue(Nullness.NOT_NULL, false, MIN, MAX, NO_PARAM, length, "массив создан", origin);
    }

    public static FlowValue number(long min, long max) {
        // Выход за границы int означает переполнение: о результате ничего сказать нельзя
        if (min < MIN || max > MAX || min > max) {
            return anyNumber();
        }
        return new FlowValue(Nullness.NOT_NULL, true, min, max, NO_PARAM, NO_LENGTH, "", null);
    }

    public static FlowValue anyNumber() {
        return new FlowValue(Nullness.NOT_NULL, true, MIN, MAX, NO_PARAM, NO_LENGTH, "", null);
    }

    public static FlowValue bool() {
        return number(0, 1);
    }

    /**
     * @return то же значение, о котором стало известно больше: после проверки или обращения
     */
    public FlowValue withNullness(Nullness refined, String newReason, Node newOrigin) {
        return new FlowValue(refined, range, param, length, newReason, newOrigin, fp);
    }

    public FlowValue afterDereference(Node access) {
        return new FlowValue(Nullness.NOT_NULL, range, param, length, "к значению уже обращались", access, fp, true);
    }

    public FlowValue withNullnessOf(FlowValue source) {
        return new FlowValue(source.nullness, range, param, length, source.reason, source.origin, fp, source.dereferenced);
    }

    public FlowValue withRange(long newMin, long newMax) {
        return withRange(IntegralRange.of(newMin, newMax, numeric() && range.wide()));
    }

    public FlowValue withRange(IntegralRange updated) {
        return new FlowValue(nullness, updated, param, length, reason, origin);
    }

    public FlowValue withReason(String newReason, Node newOrigin) {
        return new FlowValue(nullness, range, param, length, newReason, newOrigin, fp);
    }

    public boolean isNull() {
        return nullness == Nullness.NULL;
    }

    public boolean isNotNull() {
        return nullness == Nullness.NOT_NULL;
    }

    /**
     * @return true, если значение точно или возможно равно null
     */
    public boolean isNullish() {
        return nullness == Nullness.NULL || nullness == Nullness.MAYBE_NULL;
    }

    public boolean isConstant() {
        return numeric() && range.single();
    }

    public boolean isConstant(long value) {
        return isConstant() && min() == value;
    }

    /**
     * @return true, если о числе известно хоть что-то: диапазон уже полного
     */
    public boolean isBounded() {
        return numeric() && !range.equals(IntegralRange.full(range.wide()));
    }

    public int line() {
        return origin == null ? 0 : origin.getBegin().map(position -> position.line).orElse(0);
    }

    /**
     * Значение после слияния двух путей выполнения: известно только то, что верно на обоих
     */
    public FlowValue join(FlowValue other) {
        // Равенство JavaParser структурное. Два x.read() в разных ветвях имеют разные позиции.
        if (this == other || ((!dereferenced || origin == other.origin) && this.equals(other))) {
            return this;
        }
        Nullness joined = join(nullness, other.nullness);
        // Причину берем у той стороны, с которой пришел null: ее и нужно показать в находке
        FlowValue source = other.isNullish() && !isNullish() ? other : this;
        boolean bothNumeric = numeric() && other.numeric();
        return new FlowValue(
                joined,
                bothNumeric ? range.union(other.range) : null,
                param == other.param ? param : NO_PARAM,
                length == other.length ? length : NO_LENGTH,
                source.reason,
                source.origin instanceof com.github.javaparser.ast.expr.StringLiteralExpr
                        && !java.util.Objects.equals(origin, other.origin) ? null : source.origin,
                fp != null && other.fp != null ? fp.join(other.fp) : null,
                dereferenced && other.dereferenced && origin == other.origin);
    }

    private static Nullness join(Nullness first, Nullness second) {
        if (first == second) {
            return first;
        }
        if (first == Nullness.MAYBE_NULL || second == Nullness.MAYBE_NULL
                || first == Nullness.NULL || second == Nullness.NULL) {
            return Nullness.MAYBE_NULL;
        }
        // NOT_NULL и UNKNOWN
        return Nullness.UNKNOWN;
    }
}
