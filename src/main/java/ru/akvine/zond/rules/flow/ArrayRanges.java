package ru.akvine.zond.rules.flow;

import com.github.javaparser.ast.expr.MethodCallExpr;
import ru.akvine.zond.rules.support.CodeContexts;
import ru.akvine.zond.rules.support.LibrarySymbols;

import java.util.List;
import java.util.Set;

/** Проверка полуинтервалов JDK. Конец диапазона может совпадать с длиной массива. */
public final class ArrayRanges {
    private static final String BOUNDS = "ArrayIndexOutOfBoundsException";
    private static final String ORDER = "IllegalArgumentException";
    private static final Set<String> METHODS = Set.of("arraycopy", "fill", "copyOf", "copyOfRange", "stream",
            "spliterator", "sort", "parallelSort", "parallelPrefix", "binarySearch", "mismatch", "equals",
            "compare", "compareUnsigned");

    private ArrayRanges() {
    }

    public record Failure(String exception, String detail) {
        public boolean handled(MethodCallExpr call) {
            return CodeContexts.handlesRuntimeFailure(call, exception)
                    || exception.equals(BOUNDS) && CodeContexts.handlesRuntimeFailure(call, "IndexOutOfBoundsException");
        }

        public String message(MethodCallExpr call) {
            return "Вызов " + call.getNameAsString() + "() выбросит " + exception + ". " + detail;
        }
    }

    public static boolean candidate(MethodCallExpr call) {
        int arity = call.getArguments().size();
        if (arity < 2 || !METHODS.contains(call.getNameAsString())) {
            return false;
        }
        return switch (call.getNameAsString()) {
            case "arraycopy" -> arity == 5;
            case "copyOf" -> arity == 2 || arity == 3;
            case "copyOfRange", "sort", "parallelSort" -> arity == 3 || arity == 4;
            case "stream", "spliterator" -> arity == 3;
            case "fill", "parallelPrefix" -> arity == 4;
            case "binarySearch" -> arity == 4 || arity == 5;
            default -> arity == 6 || arity == 7;
        };
    }

    public static Failure violation(MethodCallExpr call, List<FlowValue> args) {
        if (!candidate(call) || args.getFirst().isNull()) {
            return null;
        }
        String method = call.getNameAsString();
        if (method.equals("arraycopy")) {
            return !args.get(2).isNull() && LibrarySymbols.on(call, "java.lang.System") ? transfer(args) : null;
        }
        if (!LibrarySymbols.on(call, "java.util.Arrays")) {
            return null;
        }
        if (method.equals("copyOf")) {
            return negative(args.get(1)) ? new Failure("NegativeArraySizeException", "Длина копии отрицательная")
                    : null;
        }
        Failure first = range(args, 0, method);
        if (first != null || args.size() < 6 || args.get(3).isNull()) {
            return first;
        }
        return range(args, 3, method);
    }

    public static Failure range(List<FlowValue> args, int offset, String method) {
        FlowValue from = args.get(offset + 1);
        FlowValue to = args.get(offset + 2);
        long length = args.get(offset).length();
        if (from.numeric() && to.numeric() && from.min() > to.max()) {
            String type = method.equals("stream") || method.equals("spliterator") ? BOUNDS : ORDER;
            return new Failure(type, "Начало диапазона больше его правой границы");
        }
        if (negative(from)) {
            return new Failure(BOUNDS, "Начальный индекс отрицательный");
        }
        if (length == FlowValue.NO_LENGTH) {
            return null;
        }
        if (from.numeric() && from.min() > length) {
            return new Failure(BOUNDS, "Начальный индекс превышает длину массива " + length);
        }
        // copyOfRange дополняет правую часть копии нулями или null.
        if (!method.equals("copyOfRange") && to.numeric() && to.min() > length) {
            return new Failure(BOUNDS, "Правая граница диапазона превышает длину массива " + length);
        }
        return null;
    }

    public static Failure transfer(List<FlowValue> args) {
        FlowValue amount = args.get(4);
        if (negative(amount)) {
            return new Failure(BOUNDS, "Количество копируемых элементов отрицательное");
        }
        Failure source = segment(args.get(0), args.get(1), amount, "исходного массива");
        return source == null ? segment(args.get(2), args.get(3), amount, "массива назначения") : source;
    }

    public static Failure segment(FlowValue array, FlowValue offset, FlowValue count, String role) {
        if (negative(offset)) {
            return new Failure(BOUNDS, "Начальный индекс " + role + " отрицательный");
        }
        long length = array.length();
        if (length == FlowValue.NO_LENGTH) {
            return null;
        }
        // Для успешного вызова и позиция, и количество неотрицательны. Вычитание не переполняет int.
        long minimumStart = offset.numeric() ? Math.max(0, offset.min()) : 0;
        long minimumCount = count.numeric() ? Math.max(0, count.min()) : 0;
        if (minimumCount > length - minimumStart) {
            return new Failure(BOUNDS, "Диапазон выходит за пределы " + role + " длиной " + length);
        }
        return null;
    }

    public static boolean negative(FlowValue value) {
        return value.numeric() && value.max() < 0;
    }
}
