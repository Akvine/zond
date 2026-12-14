package ru.akvine.zond.rules.flow;

import com.github.javaparser.ast.expr.MethodCallExpr;
import java.util.List;
import java.util.Set;

/** Контракты чистых вызовов с известным владельцем. Проектные реализации имеют приоритет. */
final class LibraryContracts {
    public static FlowValue evaluate(MethodCallExpr call, String owner, List<FlowValue> args) {
        String method = call.getNameAsString();
        if (args.isEmpty()) {
            return null;
        }
        FlowValue first = args.getFirst();
        if (Set.of("Objects", "java.util.Objects").contains(owner)) {
            // После нормального возврата индексы проверены, значение результата совпадает с первым аргументом.
            if (first.numeric() && first.min() >= 0 && args.stream().allMatch(FlowValue::numeric)) {
                if (method.equals("checkIndex")
                        && args.size() == 2
                        && first.max() < args.get(1).min()) {
                    return first;
                }
                if (args.size() == 3) {
                    FlowValue second = args.get(1), length = args.get(2);
                    if (method.equals("checkFromToIndex")
                            && first.max() <= second.min()
                            && second.max() <= length.min()) {
                        return first;
                    }
                    if (method.equals("checkFromIndexSize")
                            && second.min() >= 0
                            && length.min() >= 0
                            && first.max() <= length.min() - second.max()) {
                        return first;
                    }
                }
            }
            if (method.equals("requireNonNullElse") && args.size() == 2) {
                if (first.isNotNull()) {
                    return first;
                }
                if (first.isNull() && args.get(1).isNotNull()) {
                    return args.get(1);
                }
                return FlowValue.notNull("Objects.requireNonNullElse", call);
            }
            if (method.equals("toString") && args.size() == 2 && first.isNull()) {
                return args.get(1);
            }
        }
        if (args.size() == 1
                && first.isNull()
                && method.equals("size")
                && Set.of("CollectionUtils", "org.apache.commons.collections4.CollectionUtils")
                        .contains(owner)) {
            return FlowValue.number(0, 0);
        }
        if (args.size() == 1
                && first.isConstant()
                && Set.of("Integer", "java.lang.Integer", "Long", "java.lang.Long")
                        .contains(owner)) {
            boolean wide = owner.endsWith("Long");
            long value = first.min();
            if (method.equals("bitCount")) {
                int count = wide ? Long.bitCount(value) : Integer.bitCount((int) value);
                return FlowValue.number(count, count);
            }
            if (method.equals("highestOneBit") || method.equals("lowestOneBit")) {
                long bit = method.equals("highestOneBit")
                        ? (wide ? Long.highestOneBit(value) : Integer.highestOneBit((int) value))
                        : (wide ? Long.lowestOneBit(value) : Integer.lowestOneBit((int) value));
                return FlowValue.number(IntegralRange.constant(bit, wide));
            }
        }
        if (Set.of("StringUtils", "org.apache.commons.lang3.StringUtils").contains(owner)) {
            if (method.equals("defaultString") && args.size() <= 2) {
                if (first.isNull()) {
                    return args.size() == 1 ? SequenceOps.string("") : args.get(1);
                }
                if (first.isNotNull()) {
                    return first;
                }
            }
            if (method.equals("length") && args.size() == 1) {
                if (first.isNull()) {
                    return FlowValue.number(0, 0);
                }
                if (SequenceOps.text(first) != null) {
                    return FlowValue.number(
                            SequenceOps.text(first).length(),
                            SequenceOps.text(first).length());
                }
            }
        }
        if (Set.of("Strings", "com.google.common.base.Strings").contains(owner) && args.size() == 1) {
            if (method.equals("nullToEmpty")) {
                return first.isNull()
                        ? SequenceOps.string("")
                        : first.isNotNull() ? first : FlowValue.notNull("Strings.nullToEmpty", call);
            }
            if (method.equals("emptyToNull") && (first.isNull() || "".equals(SequenceOps.text(first)))) {
                return FlowValue.nullValue("Strings.emptyToNull", call);
            }
        }
        if (Set.of("Math", "java.lang.Math", "StrictMath", "java.lang.StrictMath")
                        .contains(owner)
                && args.size() == 2
                && first.isConstant()
                && args.get(1).isConstant()) {
            FlowValue second = args.get(1);
            long a = first.min(), b = second.min();
            boolean wide = first.range().wide() || second.range().wide();
            if (method.equals("floorMod") && b != 0) {
                return FlowValue.number(IntegralRange.constant(
                        Math.floorMod(a, b), second.range().wide()));
            }
            if (method.equals("floorDiv") && b != 0) {
                return FlowValue.number(IntegralRange.constant(Math.floorDiv(a, b), wide));
            }
        }
        return null;
    }
}
