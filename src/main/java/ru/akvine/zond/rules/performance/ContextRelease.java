package ru.akvine.zond.rules.performance;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.BinaryExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.LambdaExpr;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.MethodReferenceExpr;
import com.github.javaparser.ast.expr.UnaryExpr;
import com.github.javaparser.ast.stmt.ForEachStmt;
import com.github.javaparser.ast.stmt.IfStmt;
import ru.akvine.zond.rules.support.Branches;
import ru.akvine.zond.rules.support.CallGraph;
import ru.akvine.zond.rules.support.ConstantValues;
import ru.akvine.zond.rules.support.Evidence;
import ru.akvine.zond.rules.support.IterationBounds;
import ru.akvine.zond.rules.support.IterationIndex;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.MethodReferences;
import ru.akvine.zond.rules.support.Nodes;

import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Связывает clear с контекстом чтения, а detach/evict с элементом конкретного результата. */
public final class ContextRelease {
    private static final Set<String> RELEASE = Set.of("clear", "detach", "evict");
    private final CallGraph graph;
    private final ContextReads.Read read;
    private final Node manager;
    private int remaining = 128;
    private boolean conditional;

    public ContextRelease(CallGraph graph, ContextReads.Read read) {
        this.graph = graph;
        this.read = read;
        manager = read.manager() == null ? null : source(read.manager(), Map.of());
    }

    public boolean conditional() {
        return conditional;
    }

    public boolean page() {
        return within(read.loop(), null, Map.of(), 0);
    }

    public boolean result(Expression input, Map<Node, Node> arguments) {
        Node origin = source(input, arguments);
        if (!(origin instanceof Expression value)) {
            return false;
        }
        if (ContextCursor.result(value, read.call())) {
            return true;
        }
        for (MethodCallExpr returned : read.returned()) {
            if (ContextCursor.result(value, returned)) {
                return true;
            }
        }
        return false;
    }

    public boolean consumer(Expression function, Map<Node, Node> arguments) {
        Expression value = LocalTypes.initialExpression(function);
        if (value instanceof LambdaExpr lambda && lambda.getParameters().size() == 1) {
            return within(lambda.getBody(), lambda.getParameter(0), arguments, 0);
        }
        if (value instanceof MethodReferenceExpr reference && Set.of("detach", "evict").contains(reference.getIdentifier())) {
            Node binding = LocalTypes.findDeclaration(reference, MethodReferences.receiverName(reference)).orElse(null);
            if (binding == null || LocalTypes.declaredType(binding)
                    .filter(Set.of("EntityManager", "Session")::contains).isEmpty()) {
                return false;
            }
            if (binding instanceof VariableDeclarator local && local.getInitializer().isPresent()) {
                binding = source(local.getInitializer().get(), arguments);
            }
            return matches(arguments.getOrDefault(binding, binding));
        }
        return false;
    }

    public boolean within(Node scope, Node row, Map<Node, Node> arguments, int depth) {
        if (depth > 4 || remaining <= 0) {
            return false;
        }
        if (row == null) {
            for (ForEachStmt each : scope.findAll(ForEachStmt.class)) {
                if (each != scope && result(each.getIterable(), arguments) && active(each, scope)
                        && within(each.getBody(), each.getVariable().getVariable(0), arguments, depth)) {
                    return true;
                }
            }
        }
        for (MethodCallExpr call : scope.findAll(MethodCallExpr.class)) {
            if (Nodes.isInNestedScope(call, scope) || ConstantValues.isUnreachable(call, null)) {
                continue;
            }
            boolean releases = false;
            if (RELEASE.contains(call.getNameAsString()) && call.getScope().isPresent()) {
                Expression receiver = call.getScope().get();
                if (WriteCommands.manager(receiver) && matches(source(receiver, arguments))) {
                    releases = call.getNameAsString().equals("clear") && call.getArguments().isEmpty()
                            || row != null && call.getArguments().size() == 1 && source(call.getArgument(0), arguments) == row;
                }
            } else if (row == null && Evidence.named(call, "forEach", "forEachOrdered")
                    && call.getArguments().size() == 1
                    && call.getScope().filter(receiver -> result(receiver, arguments)).isPresent()) {
                releases = consumer(call.getArgument(0), arguments);
            } else if (remaining > 0) {
                List<MethodDeclaration> targets = graph.targetsOf(call);
                if (targets.size() == 1 && targets.getFirst().getBody().isPresent()) {
                    MethodDeclaration target = targets.getFirst();
                    remaining--;
                    if (!ContextDelegates.separate(call, target)) {
                        releases = within(target.getBody().get(), row, bind(target, call, arguments), depth + 1);
                    }
                }
            }
            if (releases && active(call, scope)) {
                return true;
            }
        }
        return false;
    }

    public static Map<Node, Node> bind(MethodDeclaration target, MethodCallExpr call, Map<Node, Node> arguments) {
        Map<Node, Node> result = new IdentityHashMap<>();
        for (int i = 0; i < Math.min(call.getArguments().size(), target.getParameters().size()); i++) {
            Node origin = source(call.getArgument(i), arguments);
            if (origin != null) {
                result.put(target.getParameter(i), origin);
            }
        }
        return result;
    }

    public static Node source(Expression value, Map<Node, Node> arguments) {
        Expression current = LocalTypes.initialExpression(value);
        for (int i = 0; i < 4 && current instanceof MethodCallExpr call && call.getScope().isPresent()
                && Evidence.named(call, "unwrap", "getDelegate"); i++) {
            current = LocalTypes.initialExpression(call.getScope().get());
        }
        Node declared = LocalTypes.findDeclaration(current).orElse(current);
        return arguments.getOrDefault(declared, declared);
    }

    public boolean matches(Node binding) {
        if (manager != null) {
            return manager == binding;
        }
        // У отдельного менеджера, созданного через фабрику, свой контекст.
        return !(binding instanceof MethodCallExpr factory && Evidence.named(factory, "createEntityManager", "openSession"));
    }

    public boolean active(Node call, Node scope) {
        if (Nodes.isInNestedScope(call, scope) || ConstantValues.isUnreachable(call, null)) {
            return false;
        }
        if (call == scope || !Branches.isConditionalWithin(call, scope)) {
            return true;
        }
        Node child = call;
        boolean periodic = false;
        for (Node node = call.getParentNode().orElse(null); node != null && node != scope;
             child = node, node = node.getParentNode().orElse(null)) {
            if (node instanceof IfStmt branch) {
                if (child != branch.getThenStmt() || !periodic(branch.getCondition())) {
                    conditional = true;
                    return false;
                }
                periodic = true;
            }
            if (node instanceof LambdaExpr || Nodes.isLoop(node)) {
                return false;
            }
        }
        return periodic;
    }

    public boolean periodic(Expression test) {
        if (ConstantValues.condition(test).orElse(false)) {
            return true;
        }
        if (!(Nodes.unwrap(test) instanceof BinaryExpr comparison)) {
            return false;
        }
        IterationIndex index = IterationIndex.of(read.loop());
        Expression left = Nodes.unwrap(comparison.getLeft());
        long bound = IterationBounds.nonNegative(comparison.getRight());
        if (index != null && index.isCounter(left) && index.ascending() && index.start() >= 0
                && comparison.getOperator() == BinaryExpr.Operator.GREATER_EQUALS && bound == 0) {
            return true;
        }
        if (comparison.getOperator() != BinaryExpr.Operator.EQUALS || !(left instanceof BinaryExpr mod)
                || mod.getOperator() != BinaryExpr.Operator.REMAINDER) {
            return false;
        }
        Expression counter = Nodes.unwrap(mod.getLeft());
        long width = IterationBounds.nonNegative(mod.getRight());
        return width > 0 && bound >= 0 && bound < width && (index != null && index.isCounter(counter)
                || counter instanceof UnaryExpr update && IterationIndex.changes(update.getOperator()));
    }
}
