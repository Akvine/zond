package ru.akvine.zond.rules.support;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.FieldDeclaration;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.Parameter;
import com.github.javaparser.ast.body.TypeDeclaration;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.CastExpr;
import com.github.javaparser.ast.expr.EnclosedExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.FieldAccessExpr;
import com.github.javaparser.ast.expr.LambdaExpr;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.MethodReferenceExpr;
import com.github.javaparser.ast.expr.NameExpr;
import com.github.javaparser.ast.expr.VariableDeclarationExpr;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Deque;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Set;

/** От функции через локальные ссылки и обёртки до операции над данными, которая её вызывает. */
public final class DataCallbacks {
    private static final int MAX_USES = 64;
    private static final Set<String> INVOCATIONS = Set.of("apply", "applyAsInt", "applyAsLong", "applyAsDouble",
            "get", "getAsInt", "getAsDouble", "getAsLong", "getAsBoolean", "accept", "test", "run", "call", "compare");
    private static final Set<String> COMPARING = Set.of("comparing", "comparingInt", "comparingLong",
            "comparingDouble", "nullsFirst", "nullsLast");
    private static final Set<String> CHAIN = Set.of("thenComparing", "thenComparingInt", "thenComparingLong",
            "thenComparingDouble", "reversed");
    private static final Set<String> MAPPERS = Set.of("toMap", "toUnmodifiableMap", "toConcurrentMap");
    private static final Set<String> CLASSIFIERS = Set.of("groupingBy", "groupingByConcurrent", "partitioningBy",
            "mapping", "filtering", "flatMapping", "minBy", "maxBy", "summingInt", "summingLong", "summingDouble",
            "averagingInt", "averagingLong", "averagingDouble", "summarizingInt", "summarizingLong", "summarizingDouble");
    private static final Set<String> DOWNSTREAM = Set.of("groupingBy", "groupingByConcurrent", "partitioningBy",
            "mapping", "filtering", "flatMapping", "collectingAndThen", "teeing");

    private DataCallbacks() {
    }

    public record Use(Expression value, boolean collector) {
    }

    public static Expression function(Node site) {
        if (site instanceof MethodReferenceExpr reference) {
            return reference;
        }
        if (site instanceof LambdaExpr lambda) {
            return lambda;
        }
        return site.findAncestor(LambdaExpr.class).orElse(null);
    }

    public static boolean collector(MethodCallExpr operation) {
        String name = operation.getNameAsString();
        return (CLASSIFIERS.contains(name) || MAPPERS.contains(name) || DOWNSTREAM.contains(name)
                || name.equals("reducing")) && LibrarySymbols.on(operation, "java.util.stream.Collectors");
    }

    public static List<DataTraversal> executions(Expression function, int targetJava) {
        return executions(new Use(function, false), targetJava);
    }

    public static List<DataTraversal> collectorUses(MethodCallExpr collector) {
        return executions(new Use(collector, true), 0);
    }

    public static List<DataTraversal> executions(Use first, int targetJava) {
        return executions(first, targetJava, true);
    }

    /** Места вызова функции, в том числе однократного. */
    public static List<DataTraversal> applications(Expression function, int targetJava) {
        return executions(new Use(function, false), targetJava, false);
    }

    public static List<DataTraversal> executions(Use first, int targetJava, boolean requireLoop) {
        List<DataTraversal> result = new ArrayList<>();
        Deque<Use> pending = new ArrayDeque<>();
        Set<Expression> seen = Collections.newSetFromMap(new IdentityHashMap<>());
        pending.add(first);
        while (!pending.isEmpty() && seen.size() < MAX_USES) {
            Use use = pending.removeFirst();
            Expression value = use.value();
            if (!seen.add(value)) {
                continue;
            }
            Node parent = value.getParentNode().orElse(null);
            if (parent instanceof VariableDeclarator local) {
                if (local.getParentNode().orElse(null) instanceof VariableDeclarationExpr && !ConstantValues.isReassigned(local)
                        || local.getParentNode().orElse(null) instanceof FieldDeclaration field && field.isFinal()) {
                    uses(local, use.collector(), pending);
                }
            } else if (!use.collector() && parent instanceof MethodReferenceExpr reference
                    && reference.getScope() == value && INVOCATIONS.contains(reference.getIdentifier())) {
                pending.addLast(new Use(reference, false));
            } else if (parent instanceof EnclosedExpr || parent instanceof CastExpr) {
                pending.addLast(new Use((Expression) parent, use.collector()));
            } else if (parent instanceof MethodCallExpr call && !ConstantValues.isUnreachable(call, null)
                    && !LazyPipeline.insideDormantCallback(call)) {
                accept(use, call, pending, result, targetJava, requireLoop);
            }
        }
        return result;
    }

    public static void accept(Use use, MethodCallExpr operation, Deque<Use> pending,
                              List<DataTraversal> result, int targetJava, boolean requireLoop) {
        Expression value = use.value();
        if (collector(operation)) {
            if (wraps(operation, use)) {
                pending.addLast(new Use(operation, true));
            }
            return;
        }
        if (!use.collector() && adapter(operation, value)) {
            pending.addLast(new Use(operation, false));
            return;
        }
        if (!use.collector() && (requireLoop ? repeatedApplication(operation, value, targetJava) : applied(operation, value))) {
            result.add(new DataTraversal(operation, value, DataTraversal.Kind.ELEMENT));
            return;
        }
        if (operation.getScope().orElse(null) == value) {
            return;
        }
        DataTraversal terminal = DataTraversal.consumer(operation, value, targetJava);
        if (terminal != null) {
            result.add(terminal);
        } else if (!use.collector() && MethodReferences.callbackOperation(value).isPresent()
                && operation.getScope().isPresent() && !StreamDemand.at(operation, targetJava).skipped()) {
            result.add(new DataTraversal(operation, operation.getScope().orElseThrow(), DataTraversal.Kind.ELEMENT));
        }
    }

    /** Вызов сохраненного функционального объекта происходит в месте apply/get, в том числе через псевдоним. */
    public static boolean repeatedApplication(MethodCallExpr operation, Expression value, int targetJava) {
        return applied(operation, value) && CodeContexts.isRepeatedOverData(operation) && !Loops.endsIteration(operation)
                && !CodeContexts.isInScheduledTask(operation) && StreamDemand.mayRepeat(operation, targetJava)
                && IterationUse.of(operation) != IterationUse.ONCE;
    }

    public static boolean applied(MethodCallExpr operation, Expression value) {
        boolean direct = operation.getScope().orElse(null) == value;
        if (direct ? !INVOCATIONS.contains(operation.getNameAsString())
                : !Evidence.named(operation, "orElseGet", "orElseThrow", "ifPresent", "ifPresentOrElse",
                        "runAsync", "supplyAsync", "submit", "computeIfAbsent")
                && !(operation.getNameAsString().equals("execute") && CodeContexts.isExecutorCall(operation))
                && !calledByHelper(operation, value)) {
            return false;
        }
        return direct || !LazyPipeline.dormant(operation);
    }

    /** Синхронный помощник вызывает функцию. Простое сохранение параметра не является выполнением. */
    public static boolean calledByHelper(MethodCallExpr call, Expression value) {
        if (call.getArguments().isEmpty() || call.getScope().filter(scope -> !scope.isThisExpr()).isPresent()
                || !(Nodes.enclosingCallable(call).flatMap(Node::getParentNode).orElse(null) instanceof TypeDeclaration<?> owner)) {
            return false;
        }
        MethodDeclaration target = MethodCalls.findCallee(call, owner).orElse(null);
        if (target == null || target.getBody().isEmpty()) {
            return false;
        }
        for (int i = 0; i < Math.min(call.getArguments().size(), target.getParameters().size()); i++) {
            if (call.getArgument(i) != value) {
                continue;
            }
            Parameter parameter = target.getParameter(i);
            return target.getBody().get().findFirst(MethodCallExpr.class, invocation ->
                    INVOCATIONS.contains(invocation.getNameAsString())
                            && invocation.getScope().flatMap(LocalTypes::aliasRoot).orElse(null) == parameter
                            && !Nodes.isInNestedScope(invocation, target) && !ConstantValues.isUnreachable(invocation, null))
                    .isPresent();
        }
        return false;
    }

    public static boolean wraps(MethodCallExpr operation, Use use) {
        String name = operation.getNameAsString();
        int count = operation.getArguments().size();
        if (count == 0) {
            return false;
        }
        Expression value = use.value();
        if (use.collector()) {
            if (name.equals("collectingAndThen")) {
                return operation.getArgument(0) == value;
            }
            if (name.equals("teeing")) {
                return count == 3 && operation.getArgument(2) != value;
            }
            return DOWNSTREAM.contains(name) && operation.getArgument(count - 1) == value;
        }
        if (MAPPERS.contains(name)) {
            return count >= 2 && (operation.getArgument(0) == value || operation.getArgument(1) == value);
        }
        if (name.equals("reducing")) {
            return count == 1 || count > 1 && operation.getArgument(1) == value
                    || count == 3 && operation.getArgument(2) == value;
        }
        return CLASSIFIERS.contains(name) && operation.getArgument(0) == value;
    }

    public static boolean adapter(MethodCallExpr call, Expression value) {
        String name = call.getNameAsString();
        if (name.equals("negate") || name.equals("reversed")) {
            return call.getArguments().isEmpty() && call.getScope().orElse(null) == value;
        }
        if (name.equals("andThen") || name.equals("compose") || name.equals("and") || name.equals("or")) {
            return call.getArguments().size() == 1 && call.getScope().isPresent()
                    && (call.getScope().get() == value || call.getArgument(0) == value)
                    && functionType(call.getScope().get());
        }
        if (CHAIN.contains(name)) {
            return call.getScope().orElse(null) == value || !call.getArguments().isEmpty() && call.getArgument(0) == value;
        }
        if (name.equals("not")) {
            return LibrarySymbols.on(call, "java.util.function.Predicate");
        }
        if (name.equals("reverseOrder")) {
            return LibrarySymbols.on(call, "java.util.Collections");
        }
        return COMPARING.contains(name) && LibrarySymbols.on(call, "java.util.Comparator");
    }

    public static boolean functionType(Expression receiver) {
        Expression value = Nodes.unwrap(receiver);
        if (value instanceof MethodCallExpr call) {
            return Evidence.named(call, "andThen", "compose", "and", "or", "negate", "identity");
        }
        String type = LocalTypes.typeOf(receiver).orElse("");
        return (type.endsWith("Function") || type.endsWith("Predicate") || type.endsWith("Consumer")
                || type.endsWith("Operator")) && LibraryTypes.compatible(receiver, type, "java.util.function." + type);
    }

    public static void uses(VariableDeclarator local, boolean collector, Deque<Use> pending) {
        boolean field = local.getParentNode().orElse(null) instanceof FieldDeclaration;
        Node scope = field ? local.findAncestor(TypeDeclaration.class).orElse(null)
                : Nodes.localBindingScope(local).orElse(null);
        if (scope == null) {
            return;
        }
        if (field) {
            for (FieldAccessExpr use : scope.findAll(FieldAccessExpr.class)) {
                if (pending.size() >= MAX_USES) {
                    return;
                }
                if (use.getNameAsString().equals(local.getNameAsString())
                        && LocalTypes.findDeclaration(use).orElse(null) == local) {
                    pending.addLast(new Use(use, collector));
                }
            }
        }
        // JavaParser представляет простое имя слева от :: как TypeExpr даже для локальной переменной.
        if (!collector) {
            for (MethodReferenceExpr reference : scope.findAll(MethodReferenceExpr.class)) {
                if (pending.size() >= MAX_USES) {
                    return;
                }
                if (reference.getScope().isTypeExpr() && INVOCATIONS.contains(reference.getIdentifier())
                        && MethodReferences.receiverName(reference).equals(local.getNameAsString())
                        && LocalTypes.findDeclaration(reference, local.getNameAsString()).orElse(null) == local) {
                    pending.addLast(new Use(reference, false));
                }
            }
        }
        for (NameExpr use : scope.findAll(NameExpr.class, name -> name.getNameAsString().equals(local.getNameAsString()))) {
            if (pending.size() >= MAX_USES) {
                break;
            }
            if (LocalTypes.findDeclaration(use).orElse(null) == local) {
                pending.addLast(new Use(use, collector));
            }
        }
    }
}
