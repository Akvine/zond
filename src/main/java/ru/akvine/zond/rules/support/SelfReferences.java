package ru.akvine.zond.rules.support;

import com.github.javaparser.ast.DataKey;
import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.ClassOrInterfaceDeclaration;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.MethodReferenceExpr;
import com.github.javaparser.ast.expr.NameExpr;
import com.github.javaparser.ast.expr.ObjectCreationExpr;
import com.github.javaparser.ast.expr.VariableDeclarationExpr;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;

/** Связывает this::method с местом запуска. Само создание ссылки ещё не вызывает метод. */
public final class SelfReferences {
    private static final DataKey<Index> CACHE = new DataKey<>() {};
    private static final int MAX_ALIASES = 8;
    private static final Set<String> ZERO = Set.of("orElseGet", "orElseThrow", "or", "runAsync", "supplyAsync",
            "submit", "schedule", "scheduleAtFixedRate", "scheduleWithFixedDelay", "startVirtualThread",
            "thenRun", "thenRunAsync");
    private static final Set<String> ONE = Set.of("forEach", "forEachOrdered", "ifPresent", "map", "flatMap",
            "mapToObj", "mapToInt", "mapToDouble", "mapToLong", "filter", "peek", "anyMatch", "allMatch",
            "noneMatch", "replaceAll", "removeIf", "thenApply", "thenApplyAsync", "thenAccept", "thenAcceptAsync");
    private static final Set<String> RUN = Set.of("run", "get", "accept", "apply", "test", "call", "getAsInt",
            "getAsLong", "getAsDouble", "getAsBoolean", "applyAsInt", "applyAsLong", "applyAsDouble");

    private SelfReferences() {
    }

    public record Invocation(Expression site, MethodDeclaration target, boolean deferred) {
    }

    public record Index(ClassOrInterfaceDeclaration owner, MethodDeclaration caller, List<Invocation> calls) {
        public boolean belongsTo(ClassOrInterfaceDeclaration type, MethodDeclaration method) {
            return owner == type && caller == method;
        }
    }

    public static List<Invocation> of(ClassOrInterfaceDeclaration owner, MethodDeclaration caller) {
        synchronized (caller) {
            if (caller.containsData(CACHE) && caller.getData(CACHE).belongsTo(owner, caller)) {
                return caller.getData(CACHE).calls();
            }
        }
        List<Invocation> result = collect(owner, caller);
        synchronized (caller) {
            caller.setData(CACHE, new Index(owner, caller, result));
        }
        return result;
    }

    public static List<Invocation> collect(ClassOrInterfaceDeclaration owner, MethodDeclaration caller) {
        List<Invocation> calls = new ArrayList<>();
        for (MethodReferenceExpr reference : caller.findAll(MethodReferenceExpr.class)) {
            if (Nodes.enclosingCallable(reference).orElse(null) != caller || !boundToThis(reference)
                    || LazyPipeline.insideDormantCallback(reference) || ConstantValues.isUnreachable(reference, caller)) {
                continue;
            }
            List<MethodDeclaration> candidates = SelfDispatch.overloads(owner, reference.getIdentifier(), reference.getScope());
            if (TransactionCallbacks.invocation(reference).isPresent()) {
                register(reference, 1, false, candidates, calls);
            } else if (!candidates.isEmpty()) {
                follow(caller, reference, candidates, calls, 0);
            }
        }
        return List.copyOf(calls);
    }

    public static boolean boundToThis(MethodReferenceExpr reference) {
        Expression scope = Nodes.unwrap(reference.getScope());
        if (scope.isSuperExpr()) {
            return true;
        }
        if (scope.isThisExpr()) {
            return scope.asThisExpr().getTypeName().isEmpty();
        }
        String name = MethodReferences.receiverName(reference);
        if (name.isEmpty() || !(LocalTypes.findDeclaration(reference, name).orElse(null) instanceof VariableDeclarator v)
                || ConstantValues.isReassigned(v) || !(v.getParentNode().orElse(null) instanceof VariableDeclarationExpr)) {
            return false;
        }
        return v.getInitializer().map(LocalTypes::initialExpression).filter(Expression::isThisExpr)
                .filter(value -> value.asThisExpr().getTypeName().isEmpty()).isPresent();
    }

    public static void follow(MethodDeclaration caller, Expression value, List<MethodDeclaration> targets,
                              List<Invocation> calls, int depth) {
        if (depth > MAX_ALIASES) {
            return;
        }
        Expression current = value;
        while (current.getParentNode().orElse(null) instanceof Expression parent
                && (parent.isCastExpr() || parent.isEnclosedExpr())) {
            current = parent;
        }
        Node parent = current.getParentNode().orElse(null);
        if (parent instanceof VariableDeclarator variable
                && variable.getParentNode().orElse(null) instanceof VariableDeclarationExpr
                && !ConstantValues.isReassigned(variable)) {
            for (NameExpr use : uses(caller, variable)) {
                follow(caller, use, targets, calls, depth + 1);
            }
        } else if (parent instanceof ObjectCreationExpr thread && LibraryTypes.compatible(thread.getType(), "java.lang.Thread")) {
            thread(caller, thread, value, targets, calls);
        } else if (parent instanceof MethodCallExpr call) {
            invocation(value, current, call, targets, calls);
        }
    }

    public static List<NameExpr> uses(MethodDeclaration caller, VariableDeclarator variable) {
        return caller.findAll(NameExpr.class, use -> use.getNameAsString().equals(variable.getNameAsString())
                && LocalTypes.findDeclaration(use).orElse(null) == variable
                && Nodes.enclosingCallable(use).orElse(null) == caller && !ConstantValues.isUnreachable(use, caller));
    }

    public static void thread(MethodDeclaration caller, ObjectCreationExpr thread, Expression value,
                              List<MethodDeclaration> targets, List<Invocation> calls) {
        Node parent = thread.getParentNode().orElse(null);
        if (parent instanceof MethodCallExpr call && call.getNameAsString().equals("start")) {
            register(value, 0, true, targets, calls);
        } else if (parent instanceof VariableDeclarator variable && !ConstantValues.isReassigned(variable)) {
            for (NameExpr use : uses(caller, variable)) {
                if (use.getParentNode().orElse(null) instanceof MethodCallExpr call
                        && call.getScope().orElse(null) == use && call.getNameAsString().equals("start")) {
                    register(call, 0, true, targets, calls);
                }
            }
        }
    }

    public static void invocation(Expression value, Expression argument, MethodCallExpr call,
                                  List<MethodDeclaration> targets, List<Invocation> calls) {
        String name = call.getNameAsString();
        if (call.getScope().orElse(null) == argument) {
            if (RUN.contains(name)) {
                register(call, call.getArguments().size(), false, targets, calls);
            }
            return;
        }
        if (call.getArguments().isEmpty() || call.getArgument(0) != argument
                || LazyPipeline.dormant(call) || LazyPipeline.insideDormantCallback(call)) {
            return;
        }
        boolean deferred = CodeContexts.isExecutorCall(call);
        if (ONE.contains(name) || ZERO.contains(name) || deferred) {
            register(value, ONE.contains(name) ? 1 : 0, deferred, targets, calls);
        }
    }

    public static void register(Expression site, int arity, boolean deferred,
                                List<MethodDeclaration> targets, List<Invocation> calls) {
        MethodDeclaration selected = null;
        for (MethodDeclaration target : targets) {
            int size = target.getParameters().size();
            if (target.isStatic() || size != arity && !(size > 0 && target.getParameter(size - 1).isVarArgs()
                    && arity >= size - 1)) {
                continue;
            }
            if (selected != null) {
                return;
            }
            selected = target;
        }
        if (selected != null) {
            calls.add(new Invocation(site, selected, deferred));
        }
    }
}
