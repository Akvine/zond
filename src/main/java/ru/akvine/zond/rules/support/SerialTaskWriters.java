package ru.akvine.zond.rules.support;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.ClassOrInterfaceDeclaration;
import com.github.javaparser.ast.body.ConstructorDeclaration;
import com.github.javaparser.ast.body.FieldDeclaration;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.AssignExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.MethodReferenceExpr;
import com.github.javaparser.ast.expr.UnaryExpr;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.rules.support.concurrent.PoolFactories;

import java.util.ArrayDeque;
import java.util.Collections;
import java.util.Deque;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Set;

/** От всех записей в поле идём к точкам запуска. Любой независимый путь отменяет исключение. */
public final class SerialTaskWriters {
    public enum Execution {
        UNKNOWN, SINGLE_WORKER, NAMED_FACTORY
    }

    private static final Set<String> TASKS = Set.of(
            "execute", "submit", "schedule", "scheduleAtFixedRate", "scheduleWithFixedDelay");
    private static final int MAX_METHODS = 64;

    private final SourceFile file;
    private final ClassOrInterfaceDeclaration owner;
    private final Deque<MethodDeclaration> pending = new ArrayDeque<>();
    private final Set<MethodDeclaration> visited = Collections.newSetFromMap(new IdentityHashMap<>());
    private final Set<String> submissions = new HashSet<>();
    private VariableDeclarator executor;

    private SerialTaskWriters(SourceFile file, ClassOrInterfaceDeclaration owner) {
        this.file = file;
        this.owner = owner;
    }

    public static Execution execution(SourceFile file, VariableDeclarator variable, PoolFactories factories) {
        if (!(variable.getParentNode().orElse(null) instanceof FieldDeclaration field)
                || !field.isPrivate() || field.isStatic() || Annotations.has(field, "Setter")
                || !(field.getParentNode().orElse(null) instanceof ClassOrInterfaceDeclaration type)
                || Annotations.has(type, "Data") || Annotations.has(type, "Setter")) {
            return Execution.UNKNOWN;
        }
        SerialTaskWriters analysis = new SerialTaskWriters(file, type);
        if (!analysis.collectWriters(variable) || !analysis.traceCallers() || analysis.executor == null) {
            return Execution.UNKNOWN;
        }
        return analysis.executorKind(factories);
    }

    private boolean collectWriters(VariableDeclarator field) {
        for (AssignExpr write : file.nodesOf(AssignExpr.class)) {
            if (refersTo(write.getTarget(), field) && !addCaller(write)) {
                return false;
            }
        }
        for (UnaryExpr update : file.nodesOf(UnaryExpr.class)) {
            if (ReachingDefinitions.isUpdate(update) && refersTo(update.getExpression(), field) && !addCaller(update)) {
                return false;
            }
        }
        return !pending.isEmpty();
    }

    private boolean refersTo(Expression usage, VariableDeclarator field) {
        return (usage.isNameExpr() || usage.isFieldAccessExpr())
                && MethodCalls.receiverName(usage).equals(field.getNameAsString())
                && LocalTypes.findDeclaration(usage).orElse(null) == field;
    }

    private boolean addCaller(Node site) {
        if (!(Nodes.enclosingCallable(site).orElse(null) instanceof MethodDeclaration method)
                || method.getParentNode().orElse(null) != owner || !method.isPrivate() || method.isStatic()
                || !method.getAnnotations().isEmpty() || Nodes.isInNestedScope(site, method)) {
            return false;
        }
        if (visited.add(method)) {
            pending.add(method);
        }
        return visited.size() <= MAX_METHODS;
    }

    private boolean traceCallers() {
        while (!pending.isEmpty()) {
            String name = pending.remove().getNameAsString();
            if (owner.getMethodsByName(name).size() != 1) {
                return false;
            }
            boolean reached = false;
            for (MethodCallExpr call : file.nodesOf(MethodCallExpr.class)) {
                if (call.getNameAsString().equals(name)) {
                    if (call.getScope().filter(scope -> !scope.isThisExpr()).isPresent() || !addCaller(call)) {
                        return false;
                    }
                    reached = true;
                }
            }
            for (MethodReferenceExpr reference : file.nodesOf(MethodReferenceExpr.class)) {
                if (reference.getIdentifier().equals(name)) {
                    if (!reference.getScope().isThisExpr() || !sameExecutor(reference)) {
                        return false;
                    }
                    reached = true;
                }
            }
            if (!reached) {
                return false;
            }
        }
        return true;
    }

    private boolean sameExecutor(MethodReferenceExpr reference) {
        if (!(reference.getParentNode().orElse(null) instanceof MethodCallExpr submit)
                || !TASKS.contains(submit.getNameAsString()) || submit.getArguments().isEmpty() || submit.getArgument(0) != reference
                || !(submit.getScope().flatMap(LocalTypes::findDeclaration).orElse(null) instanceof VariableDeclarator pool)
                || !(pool.getParentNode().orElse(null) instanceof FieldDeclaration field) || !field.isPrivate()
                || field.getParentNode().orElse(null) != owner || Annotations.has(field, "Setter")) {
            return false;
        }
        submissions.add(submit.getNameAsString());
        if (executor == null) {
            executor = pool;
        }
        return executor == pool;
    }

    private Execution executorKind(PoolFactories factories) {
        Expression initializer = executor.getInitializer().orElse(null);
        for (AssignExpr write : file.nodesOf(AssignExpr.class)) {
            if (!refersTo(write.getTarget(), executor)) {
                continue;
            }
            if (initializer != null || !duringConstruction(write)) {
                return Execution.UNKNOWN;
            }
            initializer = write.getValue();
        }
        if (!(initializer instanceof MethodCallExpr factory)) {
            return Execution.UNKNOWN;
        }
        String method = factory.getNameAsString();
        boolean single = method.equals("newSingleThreadScheduledExecutor") || method.equals("newSingleThreadExecutor");
        boolean bounded = (method.equals("newScheduledThreadPool") || method.equals("newFixedThreadPool"))
                && !factory.getArguments().isEmpty() && IterationBounds.nonNegative(factory.getArgument(0)) == 1;
        if ((single || bounded) && MethodCalls.isStaticCallOn(factory, "java.util.concurrent.Executors")) {
            return Execution.SINGLE_WORKER;
        }
        if (single && factory.getScope().isEmpty() && factory.findCompilationUnit().stream()
                .flatMap(unit -> unit.getImports().stream()).anyMatch(item -> item.isStatic()
                        && (item.getNameAsString().equals("java.util.concurrent.Executors." + method)
                        || item.isAsterisk() && item.getNameAsString().equals("java.util.concurrent.Executors")))
                && owner.getMethodsByName(method).isEmpty()) {
            return Execution.SINGLE_WORKER;
        }
        if (factories.singleWorker(factory, submissions)) {
            return Execution.SINGLE_WORKER;
        }
        // Название сторонней фабрики само по себе не доказывает размер пула.
        return single ? Execution.NAMED_FACTORY : Execution.UNKNOWN;
    }

    private boolean duringConstruction(AssignExpr write) {
        Node enclosing = Nodes.enclosingCallable(write).orElse(null);
        if (enclosing instanceof ConstructorDeclaration constructor) {
            return !Nodes.isInNestedScope(write, constructor);
        }
        if (!(enclosing instanceof MethodDeclaration init) || !init.isPrivate() || !init.getAnnotations().isEmpty()
                || Nodes.isInNestedScope(write, init)) {
            return false;
        }
        String name = init.getNameAsString();
        List<MethodCallExpr> callers = file.nodesOf(MethodCallExpr.class).stream()
                .filter(call -> call.getNameAsString().equals(name)).toList();
        return !callers.isEmpty() && callers.stream().allMatch(call ->
                Nodes.enclosingCallable(call).orElse(null) instanceof ConstructorDeclaration constructor
                        && !Nodes.isInNestedScope(call, constructor))
                && file.nodesOf(MethodReferenceExpr.class).stream().noneMatch(ref -> ref.getIdentifier().equals(name));
    }
}
