package ru.akvine.zond.rules.performance;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.LambdaExpr;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.stmt.ForEachStmt;
import com.github.javaparser.ast.stmt.ForStmt;
import ru.akvine.zond.rules.support.ConstantValues;
import ru.akvine.zond.rules.support.IterationBounds;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.Loops;
import ru.akvine.zond.rules.support.Nodes;

import java.util.Set;

/** Стоимость одной точки поиска. Считаем операции над элементами без стоимости пользовательского equals. */
public record TraversalCost(long visits, long width, boolean sameInput, int callers, boolean nested) {
    private static final Set<String> STAGES = Set.of("stream", "parallelStream", "parallel", "sequential",
            "unordered", "filter", "peek", "sorted", "map", "distinct", "skip", "limit", "takeWhile", "dropWhile");

    public static TraversalCost of(MembershipSources.Repeated search) {
        Node loop = search.loop();
        Node input = search.origin().declaration();
        Expression source = source(loop);
        long visits = source != null ? IterationBounds.upperBound(source, 16)
                : loop instanceof ForStmt counter ? IterationBounds.counterBound(counter) : -1;
        long width = -1;
        if (input instanceof VariableDeclarator variable && !ConstantValues.isReassigned(input)
                && variable.getInitializer().isPresent() && !search.origin().access().writes()) {
            width = IterationBounds.upperBound(variable.getInitializer().get(), 16);
        }
        boolean sameInput = source != null && !search.origin().mapValues() && initial(source) == input;
        return new TraversalCost(visits, width, sameInput, search.path().size(), Loops.isRepeated(loop));
    }

    public static Expression source(Node loop) {
        if (loop instanceof ForEachStmt each) {
            return each.getIterable();
        }
        if (loop instanceof LambdaExpr lambda && lambda.getParentNode().orElse(null) instanceof MethodCallExpr call) {
            return IterationBounds.invocationSource(call).orElse(null);
        }
        if (loop instanceof MethodCallExpr call) {
            return IterationBounds.invocationSource(call).orElse(null);
        }
        return null;
    }

    public static Node initial(Expression expression) {
        Expression value = Nodes.unwrap(expression);
        for (int step = 0; step < 16 && value instanceof MethodCallExpr call
                && STAGES.contains(call.getNameAsString()) && call.getScope().isPresent(); step++) {
            value = Nodes.unwrap(call.getScope().get());
        }
        return LocalTypes.aliasRoot(value).orElse(null);
    }

    public String estimate() {
        if (visits >= 0 && width > 0 && visits <= Long.MAX_VALUE / width) {
            return "До " + visits * width + " проверок элементов за проход (" + visits + " × " + width + ").";
        }
        if (visits >= 0) {
            return "За проход до " + visits + " поисков по M элементам, O(" + visits + "×M).";
        }
        if (width >= 0) {
            return "За N поисков до N × " + width + " проверок элементов.";
        }
        return sameInput ? "Повторный поиск по тому же источнику даёт до O(N²) проверок."
                : "В худшем случае это O(N×M).";
    }

    public String reason() {
        String cost = sameInput ? "Длина обхода и область поиска зависят от одного входа."
                : "Число вызовов и длина поиска учитываются раздельно.";
        if (callers > 0) {
            cost += " Переходов по вызовам с привязкой аргументов · " + callers + ".";
        }
        if (nested) {
            cost += " Оценка дана за один проход внутреннего цикла.";
        }
        return cost;
    }
}
