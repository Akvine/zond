package ru.akvine.zond.rules.flow;

import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import ru.akvine.zond.rules.support.CodeContexts;
import ru.akvine.zond.rules.support.LibraryTypes;
import ru.akvine.zond.rules.support.LocalTypes;

import java.util.List;
import java.util.Set;

/** Длина строки измеряется до вычисления аргументов. В сводку вызова передаётся только числовой диапазон. */
public final class StringIndexBounds {
    public static final Set<String> OPERATIONS = Set.of(
            "charAt", "codePointAt", "codePointBefore", "substring", "subSequence");
    private static final Set<String> SEQUENCES = Set.of("String", "StringBuffer", "StringBuilder", "CharSequence");

    private StringIndexBounds() {
    }

    public static FlowValue measure(MethodCallExpr call, FlowValue receiver, Sequence variants, FlowState state) {
        if (receiver == null || receiver.isNull() || !OPERATIONS.contains(call.getNameAsString())) {
            return null;
        }
        if (variants != null && variants.kind() == Sequence.Kind.STRINGS) {
            FlowValue length = null;
            for (FlowValue variant : variants.values()) {
                FlowValue next = literalLength(variant);
                if (next == null) {
                    return null;
                }
                length = length == null ? next : length.join(next);
            }
            return length;
        }
        FlowValue length = literalLength(receiver);
        if (length != null || !state.hasFacts()) {
            return length;
        }
        Expression scope = call.getScope().orElseThrow();
        String key = FlowInterpreter.symbol(scope, state);
        if (key == null || !LocalTypes.typeOf(scope).filter("String"::equals).isPresent()) {
            return null;
        }
        FlowValue known = state.fact(key + ".length()");
        return known != null && known.numeric() ? known : null;
    }

    public static FlowValue literalLength(FlowValue value) {
        String text = SequenceOps.text(value);
        return text == null ? null : FlowValue.number(text.length(), text.length());
    }

    public static void copyLength(FlowState state, String source, String destination) {
        FlowValue size = state.fact(source + ".length()");
        if (size != null && size.numeric()) {
            state.learn(destination + ".length()", size, Set.of(destination));
        }
    }

    public static boolean causedByText(FlowAnalysis.Finding finding) {
        FlowAnalysis.Finding last = finding;
        while (last.cause() != null) {
            last = last.cause();
        }
        return last.node() instanceof MethodCallExpr call && OPERATIONS.contains(call.getNameAsString());
    }

    public static boolean supported(MethodCallExpr call) {
        Expression receiver = call.getScope().orElseThrow();
        String type = LocalTypes.typeOf(receiver).orElse("");
        return receiver.isStringLiteralExpr() || receiver.isTextBlockLiteralExpr()
                || SEQUENCES.contains(type) && LibraryTypes.compatible(receiver, type, "java.lang." + type);
    }

    public static boolean caught(MethodCallExpr call) {
        return CodeContexts.handlesRuntimeFailure(call, "IndexOutOfBoundsException")
                || CodeContexts.handlesRuntimeFailure(call, "StringIndexOutOfBoundsException");
    }

    public static String invalid(String method, List<FlowValue> arguments, FlowValue length) {
        if (arguments.isEmpty() || arguments.size() > 2) {
            return null;
        }
        boolean before = method.equals("codePointBefore");
        boolean character = method.equals("charAt") || method.equals("codePointAt");
        long high = length == null ? Integer.MAX_VALUE : Math.min(Integer.MAX_VALUE, length.max());
        long first = before ? 1 : 0;
        long last = character ? high - 1 : high;
        FlowValue start = arguments.getFirst();
        if (first > last || outside(start, first, last)) {
            return before && start.numeric() && start.max() <= 0
                    ? "codePointBefore требует индекс больше нуля."
                    : "Для " + method + " индекс выходит за допустимые границы строки" + detail(length);
        }
        if (arguments.size() == 2) {
            FlowValue end = arguments.getLast();
            if (start.numeric() && end.numeric() && start.min() > end.max()) {
                return "Начальная позиция " + method + " всегда больше конечной.";
            }
            if (outside(end, 0, high)) {
                return "Конечная позиция " + method + " выходит за границы строки" + detail(length);
            }
        }
        return null;
    }

    public static boolean outside(FlowValue index, long first, long last) {
        if (!index.numeric()) {
            return false;
        }
        for (IntegralRange.Span span : index.range().spans()) {
            if (span.low() <= last && span.high() >= first) {
                return false;
            }
        }
        return true;
    }

    public static String detail(FlowValue length) {
        return length == null ? "." : ". Длина в единицах UTF-16 равна " + length.range() + ".";
    }
}
