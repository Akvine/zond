package ru.akvine.zond.rules.streams;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.ConstructorDeclaration;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.TypeDeclaration;
import com.github.javaparser.ast.expr.AssignExpr;
import com.github.javaparser.ast.expr.ConditionalExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.LambdaExpr;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.MethodReferenceExpr;
import com.github.javaparser.ast.expr.ObjectCreationExpr;
import com.github.javaparser.ast.expr.UnaryExpr;
import com.github.javaparser.ast.stmt.ReturnStmt;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.rules.support.ArgumentFacts;
import ru.akvine.zond.rules.support.CallGraph;
import ru.akvine.zond.rules.support.IterationBounds;
import ru.akvine.zond.rules.support.LazyPipeline;
import ru.akvine.zond.rules.support.LibrarySymbols;
import ru.akvine.zond.rules.support.LibraryTypes;
import ru.akvine.zond.rules.support.MethodReferences;
import ru.akvine.zond.rules.support.Nodes;
import ru.akvine.zond.rules.support.ReachingDefinitions;

import java.util.ArrayDeque;
import java.util.Collections;
import java.util.Deque;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Set;

/** Ищет наблюдаемую запись в действии peek. Создание ещё одной лямбды не означает её выполнение. */
public final class PeekEffects {
    private static final Set<String> INVOKE = Set.of("accept", "run", "apply", "applyAsInt", "applyAsLong", "applyAsDouble",
            "get", "getAsInt", "getAsLong", "getAsDouble", "getAsBoolean", "call", "test");
    private static final Set<String> STREAM_CALLBACKS = Set.of("map", "flatMap", "filter", "peek", "mapToInt",
            "mapToLong", "mapToDouble", "mapToObj", "takeWhile", "dropWhile", "anyMatch", "allMatch", "noneMatch");
    private static final Set<String> ITERATE = Set.of("forEach", "forEachOrdered", "ifPresent");
    private static final int MAX_DEPTH = 6;
    private static final int MAX_NODES = 1024;
    private final Set<Node> active = Collections.newSetFromMap(new IdentityHashMap<>());
    private final CallGraph graph;
    private final PeekTargets special;
    private int remaining = MAX_NODES;

    public PeekEffects(List<SourceFile> sources) {
        this.graph = CallGraph.of(sources);
        this.special = new PeekTargets(graph.classes());
    }

    public boolean exhausted() {
        return remaining <= 0;
    }

    public Node first(Expression action) {
        return callback(action, new PeekScope(action, graph, new ArgumentFacts(), false), 0, false);
    }

    public Node callback(Expression action, PeekScope outer, int depth, boolean localInput) {
        if (depth >= MAX_DEPTH || --remaining < 0) {
            return null;
        }
        Expression current = outer.callback(action);
        if (current.isCastExpr()) {
            return callback(current.asCastExpr().getExpression(), outer, depth + 1, localInput);
        }
        if (current instanceof LambdaExpr lambda) {
            return inspect(lambda.getBody(), outer.nested(lambda, localInput), depth);
        }
        if (current instanceof MethodReferenceExpr reference) {
            return reference(reference, outer, depth, localInput);
        }
        if (current instanceof MethodCallExpr call && call.getNameAsString().equals("andThen")
                && call.getScope().isPresent() && call.getArguments().size() == 1) {
            Node earlier = callback(call.getScope().orElseThrow(), outer, depth + 1, localInput);
            return earlier != null ? earlier : callback(call.getArgument(0), outer, depth + 1, localInput);
        }
        if (current instanceof ConditionalExpr choice) {
            Boolean result = outer.facts.condition(choice.getCondition()).orElse(null);
            Node left = Boolean.FALSE.equals(result) ? null : callback(choice.getThenExpr(), outer, depth + 1, localInput);
            return left != null || Boolean.TRUE.equals(result) ? left
                    : callback(choice.getElseExpr(), outer, depth + 1, localInput);
        }
        if (current instanceof MethodCallExpr call) {
            return returnedAction(call, outer, depth, localInput);
        }
        return null;
    }

    public Node returnedAction(MethodCallExpr factory, PeekScope outer, int depth, boolean localInput) {
        List<MethodDeclaration> targets = graph.targetsOf(factory);
        if (targets.size() != 1 || graph.operations().simulated(factory)) {
            return null;
        }
        MethodDeclaration method = targets.getFirst();
        PeekScope invocation = outer.invoke(factory, method);
        for (ReturnStmt exit : method.findAll(ReturnStmt.class)) {
            if (--remaining < 0) {
                break;
            }
            if (Nodes.isInNestedScope(exit, method) || !invocation.facts.reachable(exit, method)
                    || exit.getExpression().isEmpty()) {
                continue;
            }
            Node write = callback(exit.getExpression().orElseThrow(), invocation, depth + 1, localInput);
            if (write != null) {
                return write;
            }
        }
        return null;
    }

    public Node reference(MethodReferenceExpr reference, PeekScope outer, int depth, boolean localInput) {
        String type = MethodReferences.scopeType(reference).orElse("");
        if (reference.getIdentifier().equals("new")) {
            ConstructorDeclaration selected = special.referenceConstructor(reference);
            if (selected == null) {
                return null;
            }
            PeekScope scope = outer.create(selected, List.of());
            scope.allowLocalElement(selected.getParameters(), localInput);
            return inspect(selected.getBody(), scope, depth + 1);
        }
        List<MethodDeclaration> targets = special.referenceMethods(reference);
        boolean local = outer.localReference(reference);
        if (targets.size() == 1 && targets.getFirst().getBody().isPresent()) {
            MethodDeclaration method = targets.getFirst();
            boolean elementReceiver = !method.isStatic() && method.getParameters().isEmpty()
                    && reference.getScope().isTypeExpr() && MethodReferences.receiverName(reference).isEmpty();
            PeekScope scope = new PeekScope(method, graph, new ArgumentFacts(), local || elementReceiver && localInput);
            scope.allowLocalElement(method.getParameters(), localInput);
            return inspect(method.getBody().orElseThrow(), scope, depth + 1);
        }
        return !local && PeekMethods.writes(reference.getIdentifier(), type) ? reference : null;
    }

    public Node inspect(Node body, PeekScope scope, int depth) {
        if (depth >= MAX_DEPTH || !active.add(scope.owner)) {
            return null;
        }
        try {
            Deque<Node> pending = new ArrayDeque<>();
            pending.push(body);
            while (!pending.isEmpty() && --remaining >= 0) {
                Node node = pending.pop();
                if (node instanceof LambdaExpr || node instanceof MethodReferenceExpr
                        || node instanceof MethodDeclaration || node instanceof TypeDeclaration<?>) {
                    continue;
                }
                if ((node instanceof MethodCallExpr || node instanceof AssignExpr || node instanceof UnaryExpr
                        || node instanceof ObjectCreationExpr)
                        && scope.facts.reachable(node, scope.owner)) {
                    Node write = mutation(node, scope, depth);
                    if (write != null) {
                        return write;
                    }
                }
                List<Node> children = node.getChildNodes();
                for (int i = children.size() - 1; i >= 0 && pending.size() < MAX_NODES; i--) {
                    pending.push(children.get(i));
                }
            }
            return null;
        } finally {
            active.remove(scope.owner);
        }
    }

    public Node mutation(Node node, PeekScope scope, int depth) {
        if (node instanceof AssignExpr assignment && scope.writesOutside(assignment.getTarget())) {
            return assignment;
        }
        if (node instanceof UnaryExpr unary && ReachingDefinitions.isUpdate(unary)
                && scope.writesOutside(unary.getExpression())) {
            return unary;
        }
        if (node instanceof ObjectCreationExpr creation) {
            ConstructorDeclaration target = special.constructor(creation);
            return target == null ? null : inspect(target.getBody(), scope.create(target, creation.getArguments()), depth + 1);
        }
        if (!(node instanceof MethodCallExpr call)) {
            return null;
        }
        String method = call.getNameAsString();
        Expression receiver = call.getScope().orElse(null);
        Expression destination = PeekMethods.destination(call);
        if (destination != null) {
            return scope.local(destination) ? null : call;
        }
        List<MethodDeclaration> targets = graph.targetsOf(call);
        if (targets.isEmpty() && scope.owner instanceof ConstructorDeclaration constructor) {
            targets = special.constructorTargets(constructor, call, receiver);
        }
        if (targets.size() == 1 && targets.getFirst().getBody().isPresent()) {
            MethodDeclaration target = targets.getFirst();
            return inspect(target.getBody().orElseThrow(), scope.invoke(call, target), depth + 1);
        }
        if (receiver != null && PeekMethods.writes(method, PeekMethods.receiverType(receiver))
                && !scope.local(receiver)) {
            return call;
        }
        return receiver == null ? null : functionalCall(call, receiver, scope, depth);
    }

    public Node functionalCall(MethodCallExpr call, Expression receiver, PeekScope scope, int depth) {
        String method = call.getNameAsString();
        if (INVOKE.contains(method)) {
            boolean local = call.getArguments().size() == 1 && scope.local(call.getArgument(0));
            Expression action = scope.callback(receiver);
            if (action instanceof ObjectCreationExpr instance) {
                MethodDeclaration methodBody = special.anonymous(call, instance);
                if (methodBody != null && methodBody.getBody().isPresent()) {
                    return inspect(methodBody.getBody().orElseThrow(), scope.invoke(call, methodBody), depth + 1);
                }
            }
            return callback(action, scope, depth + 1, local);
        }
        if (call.getArguments().size() == 1 && (ITERATE.contains(method)
                || STREAM_CALLBACKS.contains(method) && traversed(call, receiver))) {
            if (IterationBounds.upperBound(receiver, 8) == 0 || receiver instanceof MethodCallExpr source
                    && LazyPipeline.optionalSkipsCallback(source, method)) {
                return null;
            }
            return callback(call.getArgument(0), scope, depth + 1, scope.localElement(receiver));
        }
        return null;
    }

    public static boolean traversed(MethodCallExpr call, Expression receiver) {
        if (IterationBounds.isStream(receiver)) {
            return !LazyPipeline.dormant(call);
        }
        if (receiver instanceof MethodCallExpr factory && LibrarySymbols.on(factory, "java.util.Optional")) {
            return true;
        }
        return LibraryTypes.isType(receiver, "java.util.Optional");
    }
}
