package ru.akvine.zond.rules.logical;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.expr.BinaryExpr;
import com.github.javaparser.ast.expr.ConditionalExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.LambdaExpr;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.stmt.Statement;
import ru.akvine.zond.rules.support.Nodes;

import java.util.ArrayList;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;

/** Одно сообщение на совместно вычисляемые обращения к одной строке, с самой строгой границей. */
public final class TextPositions {
    private static final int MAX_GROUP = 24;
    private final Map<Node, List<Integer>> groups = new IdentityHashMap<>();
    private final List<Problem> problems = new ArrayList<>();

    public void inspect(MethodCallExpr call) {
        Expression receiver = Nodes.unwrap(call.getScope().orElseThrow());
        if (!TextTransform.supported(receiver)) {
            return;
        }
        TextWindow window = TextWindow.forCall(call);
        TextCursor.Requirement loop = TextCursor.required(call);
        if (loop.invalid()) {
            record(new Problem(call, receiver, window, "", loop.problem()));
            return;
        }
        boolean fromLoop = loop.minimum() > window.minimum();
        if (fromLoop) {
            window = window.intersect(new TextWindow(loop.minimum(), Integer.MAX_VALUE));
        }
        if (window.equals(TextWindow.ANY)) {
            return;
        }
        if (window.impossible()) {
            record(new Problem(call, receiver, window, "Нет допустимой длины для заданных индексов."));
            return;
        }
        String fixed = TextTransform.literal(receiver, 8);
        if (fixed != null) {
            if (!window.includes(fixed.length())) {
                String fact = fromLoop ? "" : "Известная длина строки равна " + fixed.length() + ".";
                record(new Problem(call, receiver, window, fact));
            }
            return;
        }
        if (guarded(call, receiver, window)) {
            return;
        }
        record(new Problem(call, receiver, window, ""));
    }

    public static boolean guarded(MethodCallExpr site, Expression receiver, TextWindow window) {
        MinimumLength guard = new MinimumLength(receiver, window.minimum(), false);
        return guard.atMost(site, window.maximum()) && (window.minimum() == 0
                || KnownTextLength.sufficient(receiver, window.minimum()) || guard.proven(site));
    }

    public void record(Problem problem) {
        List<Integer> group = groups.computeIfAbsent(region(problem.call()), ignored -> new ArrayList<>());
        for (int position : group) {
            Problem existing = problems.get(position);
            if (!TextTransform.same(existing.receiver(), problem.receiver())) {
                continue;
            }
            if (existing.confirmed() || existing.window().equals(problem.window()) && !problem.confirmed()) {
                return;
            }
            if (problem.confirmed() || problem.window().minimum() >= existing.window().minimum()
                    && problem.window().maximum() <= existing.window().maximum()) {
                problems.set(position, problem);
                return;
            }
            if (existing.window().minimum() >= problem.window().minimum()
                    && existing.window().maximum() <= problem.window().maximum()) {
                return;
            }
        }
        if (group.size() < MAX_GROUP) {
            group.add(problems.size());
        }
        problems.add(problem);
    }

    public static Node region(MethodCallExpr call) {
        for (Node node = call; node != null; node = node.getParentNode().orElse(null)) {
            Node parent = node.getParentNode().orElse(null);
            if (parent instanceof Statement || parent instanceof LambdaExpr || parent instanceof ConditionalExpr
                    || parent instanceof BinaryExpr binary && (binary.getOperator() == BinaryExpr.Operator.AND
                    || binary.getOperator() == BinaryExpr.Operator.OR)) {
                return node;
            }
        }
        return call;
    }

    public List<Problem> problems() {
        return List.copyOf(problems);
    }

    public record Problem(MethodCallExpr call, Expression receiver, TextWindow window, String fact, TextCursor.Boundary boundary) {
        public Problem(MethodCallExpr call, Expression receiver, TextWindow window, String fact) {
            this(call, receiver, window, fact, TextCursor.Boundary.UNKNOWN);
        }

        public boolean confirmed() {
            return !fact.isEmpty();
        }

        public boolean safeAt(MethodCallExpr site, Expression input) {
            if (confirmed() || boundary != TextCursor.Boundary.UNKNOWN || window.impossible()) {
                return false;
            }
            String text = TextTransform.literal(input, 8);
            return text != null ? window.includes(text.length()) : guarded(site, input, window);
        }

        public String message() {
            String name = call.getNameAsString();
            if (boundary == TextCursor.Boundary.LOWER) {
                return "В цикле индекс " + name + " может оказаться меньше допустимого."
                        + " Проверьте начальное значение счётчика и смещение.";
            }
            if (boundary != TextCursor.Boundary.UNKNOWN) {
                return "Условие цикла допускает выход за верхнюю границу " + name
                        + ". Проверьте индекс с учётом смещения относительно длины строки.";
            }
            if (window.impossible()) {
                return "Границы " + name + " некорректны при любой длине строки. " + fact;
            }
            String required = window.maximum() == Integer.MAX_VALUE ? "не менее " + window.minimum()
                    : "от " + window.minimum() + " до " + window.maximum();
            return "Для " + name + " требуется длина строки " + required + " (в единицах UTF-16). "
                    + (confirmed() ? fact : "За пределами диапазона возможно IndexOutOfBoundsException.");
        }
    }
}
