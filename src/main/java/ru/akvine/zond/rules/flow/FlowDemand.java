package ru.akvine.zond.rules.flow;

import static com.github.javaparser.ast.expr.BinaryExpr.Operator.*;
import static ru.akvine.zond.rules.flow.FlowAnalysis.Kind.*;

import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.expr.*;
import java.util.*;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.rules.support.CallGraph;
import ru.akvine.zond.rules.support.RandomDraw;

/** Корни анализа по выбранным правилам. Сводки зависимостей вычисляются при первом обращении. */
record FlowDemand(Set<FlowAnalysis.Kind> kinds) {
    static final FlowDemand ALL = new FlowDemand(Set.of());
    private static final Set<FlowAnalysis.Kind> SUPPORTED = Set.of(
            DIVISION_BY_ZERO,
            INVALID_RANDOM_RANGE,
            INDEX_OUT_OF_BOUNDS,
            USE_AFTER_CLOSE,
            EMPTY_OPTIONAL,
            NULL_STREAM_ELEMENT,
            PARALLEL_NULL_SELECTION,
            QUEUE_NULL,
            QUEUE_EMPTY,
            STACK_EMPTY,
            QUEUE_CAPACITY,
            NULL_OPTIONAL_INPUT,
            NULL_VARARGS_ARRAY,
            NULL_IMMUTABLE_INPUT,
            NULL_COLLECTOR_INPUT,
            NULL_ARGUMENT,
            NON_FINITE_ARITHMETIC,
            NULL_DEREFERENCE,
            POSSIBLE_NULL_DEREFERENCE);

    public static FlowDemand forRules(Set<FlowAnalysis.Kind> requested) {
        return requested.isEmpty() || !SUPPORTED.containsAll(requested) ? ALL : new FlowDemand(Set.copyOf(requested));
    }

    public Set<MethodDeclaration> roots(List<SourceFile> sources, CallGraph graph) {
        Set<MethodDeclaration> selected = Collections.newSetFromMap(new IdentityHashMap<>());
        if (kinds.isEmpty()) {
            return selected;
        }
        Deque<MethodDeclaration> work = new ArrayDeque<>();
        for (SourceFile source : sources) {
            for (MethodDeclaration method : source.nodesOf(MethodDeclaration.class)) {
                if (method.getBody().isPresent() && relevant(method)) {
                    work.add(method);
                }
            }
        }
        // Ошибка может проявляться только на аргументах конкретного вызывающего метода.
        while (!work.isEmpty()) {
            MethodDeclaration next = work.removeFirst();
            if (selected.add(next)) {
                graph.callsTo(next).forEach(call -> work.addLast(call.caller()));
            }
        }
        return selected;
    }

    private boolean relevant(MethodDeclaration method) {
        if (kinds.contains(INVALID_RANDOM_RANGE)
                && method.findFirst(MethodCallExpr.class, call -> RandomDraw.generatorMethod(call.getNameAsString()))
                        .isPresent()) {
            return true;
        }
        if (kinds.contains(USE_AFTER_CLOSE)
                && (method.findFirst(MethodCallExpr.class, call -> ResourceFlow.checksStatus(call)
                                || call.getNameAsString().equals("close")
                                && call.getArguments().isEmpty()).isPresent()
                        || method.findFirst(com.github.javaparser.ast.stmt.TryStmt.class,
                                block -> !block.getResources().isEmpty()).isPresent())) {
            return true;
        }
        if (kinds.contains(NON_FINITE_ARITHMETIC)
                && (method.findFirst(BinaryExpr.class).isPresent()
                        || method.findFirst(AssignExpr.class).isPresent()
                        || method.findFirst(CastExpr.class).isPresent()
                        || method.findFirst(UnaryExpr.class).isPresent())) {
            return true;
        }
        if (kinds.contains(QUEUE_NULL) && method.findFirst(ObjectCreationExpr.class,
                creation -> !creation.getArguments().isEmpty()).isPresent()) {
            return true;
        }
        if ((kinds.contains(QUEUE_EMPTY) || kinds.contains(STACK_EMPTY))
                && method.findFirst(MethodCallExpr.class, call -> QueueOperations.requiresElement(call.getNameAsString())
                        && call.getArguments().isEmpty()).isPresent()) {
            return true;
        }
        if (kinds.contains(NULL_VARARGS_ARRAY) && method.findFirst(MethodCallExpr.class,
                call -> VarargsFactory.of(call) != VarargsFactory.NONE).isPresent()) {
            return true;
        }
        if ((kinds.contains(NULL_ARGUMENT) || kinds.contains(NULL_OPTIONAL_INPUT)
                || kinds.contains(QUEUE_NULL) || kinds.contains(QUEUE_CAPACITY)
                || kinds.contains(NULL_IMMUTABLE_INPUT) || kinds.contains(NULL_COLLECTOR_INPUT))
                && method.findFirst(MethodCallExpr.class, c -> !c.getArguments().isEmpty())
                        .isPresent()) {
            return true;
        }
        if ((kinds.contains(NULL_DEREFERENCE) || kinds.contains(POSSIBLE_NULL_DEREFERENCE))
                && (method.findFirst(MethodCallExpr.class).isPresent()
                        || kinds.contains(NULL_DEREFERENCE) && method.findFirst(NullLiteralExpr.class).isPresent()
                        || method.findFirst(FieldAccessExpr.class).isPresent()
                        || method.findFirst(ArrayAccessExpr.class).isPresent()
                        || method.findFirst(MethodReferenceExpr.class).isPresent()
                        || method.findFirst(com.github.javaparser.ast.stmt.ForEachStmt.class)
                                .isPresent()
                        || method.findFirst(com.github.javaparser.ast.stmt.SynchronizedStmt.class)
                                .isPresent()
                        || method.findFirst(com.github.javaparser.ast.stmt.SwitchStmt.class)
                                .isPresent())) {
            return true;
        }
        if (kinds.contains(DIVISION_BY_ZERO)
                && (method.findFirst(BinaryExpr.class, b -> b.getOperator() == DIVIDE || b.getOperator() == REMAINDER)
                                .isPresent()
                        || method.findFirst(
                                        AssignExpr.class,
                                        a -> a.getOperator() == AssignExpr.Operator.DIVIDE
                                                || a.getOperator() == AssignExpr.Operator.REMAINDER)
                                .isPresent())) {
            return true;
        }
        if (kinds.contains(INDEX_OUT_OF_BOUNDS)
                && method.findFirst(ArrayAccessExpr.class).isPresent()) {
            return true;
        }
        return method.findFirst(
                        MethodCallExpr.class,
                        call -> kinds.contains(INDEX_OUT_OF_BOUNDS)
                                        && (call.getNameAsString().equals("get")
                                        || StringIndexBounds.OPERATIONS.contains(call.getNameAsString())
                                        || ArrayRanges.candidate(call))
                                || (kinds.contains(NULL_STREAM_ELEMENT) || kinds.contains(PARALLEL_NULL_SELECTION))
                                        && StreamReductions.terminal(call)
                                || kinds.contains(EMPTY_OPTIONAL)
                                        && FlowInterpreter.OPTIONAL_ACCESS.contains(call.getNameAsString()))
                .isPresent();
    }
}
