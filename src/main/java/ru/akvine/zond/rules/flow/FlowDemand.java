package ru.akvine.zond.rules.flow;

import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.expr.*;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.rules.support.CallGraph;

import java.util.*;

import static ru.akvine.zond.rules.flow.FlowAnalysis.Kind.*;
import static com.github.javaparser.ast.expr.BinaryExpr.Operator.*;

/** Корни анализа по выбранным правилам. Сводки зависимостей вычисляются при первом обращении. */
record FlowDemand(Set<FlowAnalysis.Kind> kinds) {
    static final FlowDemand ALL = new FlowDemand(Set.of());
    private static final Set<FlowAnalysis.Kind> SUPPORTED = Set.of(DIVISION_BY_ZERO, INDEX_OUT_OF_BOUNDS, EMPTY_OPTIONAL);
    private static final Set<String> INDEX = Set.of("get", "charAt", "substring");

    static FlowDemand forRules(Set<FlowAnalysis.Kind> requested) {
        return requested.isEmpty() || !SUPPORTED.containsAll(requested) ? ALL : new FlowDemand(Set.copyOf(requested));
    }

    Set<MethodDeclaration> roots(List<SourceFile> sources, CallGraph graph) {
        Set<MethodDeclaration> selected = Collections.newSetFromMap(new IdentityHashMap<>());
        if (kinds.isEmpty()) return selected;
        Deque<MethodDeclaration> work = new ArrayDeque<>();
        for (var source : sources) for (var method : source.findAll(MethodDeclaration.class)) {
            if (method.getBody().isPresent() && relevant(method)) work.add(method);
        }
        // Ошибка может проявляться только на аргументах конкретного вызывающего метода.
        while (!work.isEmpty()) {
            var next = work.removeFirst();
            if (selected.add(next)) graph.callsTo(next).forEach(call -> work.addLast(call.caller()));
        }
        return selected;
    }

    private boolean relevant(MethodDeclaration method) {
        if (kinds.contains(DIVISION_BY_ZERO) && (method.findFirst(BinaryExpr.class,
                b -> b.getOperator()==DIVIDE || b.getOperator()==REMAINDER).isPresent()
                || method.findFirst(AssignExpr.class, a -> a.getOperator()==AssignExpr.Operator.DIVIDE
                || a.getOperator()==AssignExpr.Operator.REMAINDER).isPresent())) return true;
        if (kinds.contains(INDEX_OUT_OF_BOUNDS) && method.findFirst(ArrayAccessExpr.class).isPresent()) return true;
        return method.findFirst(MethodCallExpr.class, call ->
                kinds.contains(INDEX_OUT_OF_BOUNDS) && INDEX.contains(call.getNameAsString())
                || kinds.contains(EMPTY_OPTIONAL) && FlowInterpreter.OPTIONAL_ACCESS.contains(call.getNameAsString())).isPresent();
    }
}
