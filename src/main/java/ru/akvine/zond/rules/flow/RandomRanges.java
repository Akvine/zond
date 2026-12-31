package ru.akvine.zond.rules.flow;

import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import ru.akvine.zond.rules.support.ConstantValues;
import ru.akvine.zond.rules.support.RandomDraw;
import ru.akvine.zond.rules.support.RandomSampleLoop;

import java.util.List;

/** Численные границы на пути, где генератор успешно вернул значение. */
public final class RandomRanges {
    private RandomRanges() {
    }

    public static String invalid(MethodCallExpr call, List<FlowValue> arguments) {
        String name = call.getNameAsString();
        int count = arguments.size();
        if (count == 0 || !RandomDraw.generatorMethod(name) || call.getScope().filter(RandomSampleLoop::generator).isEmpty()) {
            return null;
        }
        if (RandomDraw.stream(name) && (count == 1 || count == 3)
                && arguments.getFirst().numeric() && arguments.getFirst().max() < 0) {
            return "Число элементов случайного потока отрицательно";
        }
        RandomDraw draw = RandomDraw.generator(call);
        if (draw == null) {
            return null;
        }
        FlowValue upper = arguments.getLast();
        if (draw.origin() == null) {
            return upper.numeric() && upper.max() <= 0 ? "Верхняя граница должна быть положительной" : null;
        }
        FlowValue lower = arguments.get(count - 2);
        if (RandomDraw.same(draw.origin(), draw.bound())
                || lower.numeric() && upper.numeric() && lower.min() >= upper.max()) {
            return "Начало диапазона не меньше его исключённой верхней границы";
        }
        return null;
    }

    public static IntegralRange result(MethodCallExpr call, List<FlowValue> arguments) {
        RandomDraw draw = RandomDraw.value(call);
        if (draw == null) {
            return null;
        }
        boolean direct = draw.source() == call && !arguments.isEmpty();
        long lower = draw.wide() ? Long.MIN_VALUE : Integer.MIN_VALUE;
        long upper = draw.wide() ? Long.MAX_VALUE : Integer.MAX_VALUE;
        if (draw.origin() == null) {
            lower = 0;
        } else if (direct && arguments.getFirst().numeric()) {
            lower = arguments.getFirst().min();
        } else {
            lower = constant(draw.origin(), lower);
        }
        if (direct && arguments.getLast().numeric()) {
            upper = arguments.getLast().max();
        } else {
            upper = constant(draw.bound(), upper);
        }
        if (lower >= upper) {
            return null;
        }
        return IntegralRange.of(lower, upper - 1, draw.wide());
    }

    public static long constant(Expression expression, long fallback) {
        Object value = ConstantValues.evaluate(expression).orElse(null);
        return value instanceof Long number ? number : fallback;
    }
}
