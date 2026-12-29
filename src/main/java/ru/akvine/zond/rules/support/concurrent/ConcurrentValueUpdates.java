package ru.akvine.zond.rules.support.concurrent;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.ClassOrInterfaceDeclaration;
import com.github.javaparser.ast.body.FieldDeclaration;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.LambdaExpr;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.MethodReferenceExpr;
import com.github.javaparser.ast.expr.VariableDeclarationExpr;
import com.github.javaparser.ast.stmt.ReturnStmt;
import com.github.javaparser.ast.stmt.SynchronizedStmt;
import com.github.javaparser.ast.type.Type;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.rules.support.BeanLocks;
import ru.akvine.zond.rules.support.Branches;
import ru.akvine.zond.rules.support.CodeContexts;
import ru.akvine.zond.rules.support.CollectionKinds;
import ru.akvine.zond.rules.support.ConstantValues;
import ru.akvine.zond.rules.support.LazyPipeline;
import ru.akvine.zond.rules.support.LibraryTypes;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.Nodes;
import ru.akvine.zond.rules.support.ParallelPipelines;
import ru.akvine.zond.rules.support.SharedCollections;
import ru.akvine.zond.rules.support.TaskLocks;

import java.util.ArrayList;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Атомарна установка значения в карту. Последующее изменение полученного объекта требует своей защиты. */
public final class ConcurrentValueUpdates {
    private static final Set<String> MUTABLE = Set.of(
            "ArrayList", "LinkedList", "HashMap", "LinkedHashMap", "HashSet", "LinkedHashSet",
            "TreeMap", "TreeSet", "ArrayDeque", "PriorityQueue", "StringBuilder", "StringJoiner");
    private static final Set<String> CHANGE = Set.of(
            "append", "insert", "delete", "deleteCharAt", "setCharAt", "setLength", "reverse");
    private static final Set<String> MAPS = Set.of(
            "ConcurrentMap", "ConcurrentHashMap", "ConcurrentSkipListMap", "ConcurrentNavigableMap");
    private final SourceFile file;
    private final Map<ClassOrInterfaceDeclaration, BeanLocks> instanceGuards = new IdentityHashMap<>();
    private final Map<ClassOrInterfaceDeclaration, BeanLocks> staticGuards = new IdentityHashMap<>();

    public ConcurrentValueUpdates(SourceFile file) {
        this.file = file;
    }

    public record Factory(MethodCallExpr create, Node map, boolean local, boolean staticMap) {
    }

    public record Update(Factory factory, MethodCallExpr use, Set<String> guards) {
    }

    public List<Update> unsafe() {
        Map<MethodDeclaration, List<Factory>> methods = new IdentityHashMap<>();
        List<MethodDeclaration> order = new ArrayList<>();
        for (MethodCallExpr call : file.nodesOf(MethodCallExpr.class)) {
            if (!call.getNameAsString().equals("computeIfAbsent") || call.getArguments().size() != 2
                    || call.getScope().isEmpty() || !mutableFactory(call.getArgument(1))) {
                continue;
            }
            if (!(Nodes.enclosingCallable(call).orElse(null) instanceof MethodDeclaration method)) {
                continue;
            }
            Node map = SharedCollections.root(call.getScope().get());
            if (!concurrent(map) || ConstantValues.isUnreachable(call, method)) {
                continue;
            }
            boolean local = map instanceof VariableDeclarator variable
                    && variable.getParentNode().orElse(null) instanceof VariableDeclarationExpr
                    && variable.getInitializer().map(Nodes::unwrap).filter(Expression::isObjectCreationExpr).isPresent();
            boolean staticMap = map.getParentNode().orElse(null) instanceof FieldDeclaration field && field.isStatic();
            if (!methods.containsKey(method)) {
                order.add(method);
            }
            methods.computeIfAbsent(method, ignored -> new ArrayList<>()).add(new Factory(call, map, local, staticMap));
        }
        List<Update> result = new ArrayList<>();
        Map<Node, List<Update>> guarded = new IdentityHashMap<>();
        for (MethodDeclaration method : order) {
            for (Update update : updates(method, methods.get(method))) {
                if (!TaskLocks.excludeEachOther(update.guards(), update.guards())) {
                    result.add(update);
                } else {
                    guarded.computeIfAbsent(update.factory().map(), ignored -> new ArrayList<>()).add(update);
                }
            }
        }
        for (List<Update> writes : guarded.values()) {
            for (Update update : writes) {
                if (writes.stream().anyMatch(other -> !separate(update.factory(), other.factory())
                        && !TaskLocks.excludeEachOther(update.guards(), other.guards()))) {
                    result.add(update);
                }
            }
        }
        return result;
    }

    public List<Update> updates(MethodDeclaration method, List<Factory> factories) {
        if (!(method.getParentNode().orElse(null) instanceof ClassOrInterfaceDeclaration owner)) {
            return List.of();
        }
        List<Update> updates = new ArrayList<>();
        List<MethodCallExpr> calls = method.findAll(MethodCallExpr.class);
        ParallelPipelines streams = ParallelPipelines.of(file);
        for (MethodCallExpr call : calls) {
            String name = call.getNameAsString();
            boolean algorithm = SharedCollections.algorithm(call);
            if ((!SharedCollections.writes(name) && !CHANGE.contains(name) && !algorithm)
                    || Nodes.enclosingCallable(call).orElse(null) != method || ConstantValues.isUnreachable(call, method)
                    || streams.skipped(call) || LazyPipeline.insideDormantCallback(call)) {
                continue;
            }
            Expression value = algorithm ? call.getArgument(0) : call.getScope().orElse(null);
            if (value == null || !(LocalTypes.initialExpression(value) instanceof MethodCallExpr access)) {
                continue;
            }
            Factory actual = from(access, factories, calls);
            if (actual == null || actual.local() && !shared(actual, call, streams)) {
                continue;
            }
            Map<ClassOrInterfaceDeclaration, BeanLocks> policies = actual.staticMap() ? staticGuards : instanceGuards;
            BeanLocks guards = policies.computeIfAbsent(owner, type -> new BeanLocks(type, streams, actual.staticMap()));
            Set<String> held = guards.access(method, call, true).held();
            if (locksValue(call, method, access)) {
                held = Set.of("monitor:value");
            }
            updates.add(new Update(actual, call, held));
        }
        return updates;
    }

    public static boolean concurrent(Node declared) {
        if (declared == null || CollectionKinds.implementation(declared).filter(MAPS::contains).isEmpty()) {
            return false;
        }
        Type written = CollectionKinds.initializer(declared).filter(Expression::isObjectCreationExpr)
                .map(value -> (Type) value.asObjectCreationExpr().getType())
                .orElseGet(() -> declared instanceof VariableDeclarator variable ? variable.getType() : null);
        return written == null || LibraryTypes.compatible(written, "java.util.concurrent." + LocalTypes.typeName(written));
    }

    public static boolean shared(Factory factory, MethodCallExpr use, ParallelPipelines streams) {
        ParallelPipelines.Callback parallel = streams.enclosing(use).orElse(null);
        if (parallel != null) {
            return parallel.concurrent() && !Nodes.isInside(factory.map(), parallel.action());
        }
        return CodeContexts.isDeferred(use) && use.findAncestor(LambdaExpr.class)
                .filter(lambda -> !Nodes.isInside(factory.map(), lambda)).isPresent();
    }

    public static boolean mutableFactory(Expression argument) {
        Expression function = LocalTypes.initialExpression(argument);
        if (function instanceof MethodReferenceExpr reference) {
            if (!reference.getIdentifier().equals("new") || !reference.getScope().isTypeExpr()) {
                return false;
            }
            return mutable(reference.getScope().asTypeExpr().getType());
        }
        if (!(function instanceof LambdaExpr lambda)) {
            return false;
        }
        if (lambda.getExpressionBody().isPresent()) {
            return mutableResult(lambda.getExpressionBody().get(), 0);
        }
        return lambda.getBody().findAll(ReturnStmt.class).stream()
                .filter(exit -> exit.findAncestor(LambdaExpr.class).orElse(null) == lambda)
                .filter(exit -> !ConstantValues.isUnreachable(exit, lambda))
                .flatMap(exit -> exit.getExpression().stream()).anyMatch(value -> mutableResult(value, 0));
    }

    public static boolean mutableResult(Expression value, int depth) {
        if (depth > 8) {
            return false;
        }
        Expression actual = LocalTypes.initialExpression(value);
        if (actual.isConditionalExpr()) {
            Expression test = actual.asConditionalExpr().getCondition();
            Object condition = ConstantValues.evaluate(test).orElse(null);
            return !Boolean.FALSE.equals(condition) && mutableResult(actual.asConditionalExpr().getThenExpr(), depth + 1)
                    || !Boolean.TRUE.equals(condition) && mutableResult(actual.asConditionalExpr().getElseExpr(), depth + 1);
        }
        return actual.isObjectCreationExpr() && mutable(actual.asObjectCreationExpr().getType());
    }

    public static boolean mutable(Type type) {
        String name = LocalTypes.typeName(type);
        String namespace = name.equals("StringBuilder") ? "java.lang." : "java.util.";
        return MUTABLE.contains(name) && LibraryTypes.compatible(type, namespace + name);
    }

    public static boolean locksValue(MethodCallExpr use, MethodDeclaration method, MethodCallExpr access) {
        for (Node node = use; node != null && node != method; node = node.getParentNode().orElse(null)) {
            if (node instanceof SynchronizedStmt guard && LocalTypes.initialExpression(guard.getExpression()) == access
                    && !CodeContexts.isDeferred(use, guard)) {
                return true;
            }
        }
        return false;
    }

    public static Factory from(MethodCallExpr access, List<Factory> factories, List<MethodCallExpr> calls) {
        for (Factory factory : factories) {
            if (factory.create() == access) {
                return factory;
            }
        }
        if (!access.getNameAsString().equals("get") || access.getArguments().size() != 1
                || access.getScope().isEmpty()) {
            return null;
        }
        Node declared = SharedCollections.root(access.getScope().get());
        for (Factory factory : factories) {
            MethodCallExpr made = factory.create();
            if (declared != factory.map() || !before(made, access)
                    || !sameKey(made.getArgument(0), access.getArgument(0))
                    || Branches.areExclusive(made, access) || Branches.isConditionalBefore(made, access)) {
                continue;
            }
            boolean replaced = calls.stream().anyMatch(change -> SharedCollections.writes(change.getNameAsString())
                    && before(made, change) && before(change, access)
                    && change.getScope().map(SharedCollections::root).orElse(null) == declared
                    && !Branches.areExclusive(change, access));
            if (!replaced) {
                return factory;
            }
        }
        return null;
    }

    public static boolean before(Node first, Node last) {
        return first.getEnd().isPresent() && last.getBegin().isPresent()
                && first.getEnd().get().isBefore(last.getBegin().get());
    }

    public static boolean sameKey(Expression first, Expression second) {
        Expression left = LocalTypes.initialExpression(first);
        Expression right = LocalTypes.initialExpression(second);
        if (left.isLiteralExpr()) {
            return left.equals(right);
        }
        Node declared = LocalTypes.findDeclaration(left).orElse(null);
        return declared != null && LocalTypes.findDeclaration(right).orElse(null) == declared
                && !ConstantValues.isReassigned(declared);
    }

    public static boolean separate(Factory first, Factory second) {
        Expression left = first.create().getArgument(0);
        Expression right = second.create().getArgument(0);
        return left.isLiteralExpr() && right.isLiteralExpr()
                && ConstantValues.evaluate(left).filter(a -> ConstantValues.evaluate(right)
                        .filter(b -> !a.equals(b)).isPresent()).isPresent();
    }
}
