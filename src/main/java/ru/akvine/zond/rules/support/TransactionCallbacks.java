package ru.akvine.zond.rules.support;

import com.github.javaparser.ast.DataKey;
import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.CastExpr;
import com.github.javaparser.ast.expr.EnclosedExpr;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.MethodReferenceExpr;
import com.github.javaparser.ast.expr.NameExpr;
import com.github.javaparser.ast.expr.VariableDeclarationExpr;
import com.github.javaparser.ast.stmt.BlockStmt;
import ru.akvine.zond.models.SourceFile;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/** Рёбра от TransactionTemplate к переданным методам. Они не меняют тип результата самого execute. */
public final class TransactionCallbacks {
    private static final DataKey<Optional<MethodCallExpr>> LOCAL_INVOCATION = new DataKey<>() {};

    public record Binding(MethodDeclaration caller, MethodCallExpr call,
                          MethodReferenceExpr reference, MethodDeclaration target) {
        public boolean leavesTransaction() {
            if (reference.getScope().isThisExpr() || reference.getScope().isSuperExpr()
                    || target.isStatic() || target.isPrivate() || target.isFinal()) {
                return false;
            }
            return TransactionScopes.isAsync(target) || TransactionalAnnotations.findEffective(target)
                    .flatMap(TransactionalAnnotations::findOwnBehaviorPropagation)
                    .filter(mode -> !mode.equals("NESTED")).isPresent();
        }
    }

    private final Map<MethodDeclaration, List<Binding>> incoming = new IdentityHashMap<>();
    private final Map<MethodCallExpr, Binding> invocations = new IdentityHashMap<>();
    private final Set<String> otherReferences = new HashSet<>();

    public TransactionCallbacks(List<SourceFile> sources, CallGraph graph, ProjectClasses classes) {
        for (SourceFile source : sources) {
            for (MethodReferenceExpr reference : source.nodesOf(MethodReferenceExpr.class)) {
                boolean test = ExecutionSources.test(source);
                MethodCallExpr call = invocation(reference).orElse(null);
                if (call == null) {
                    if (!test) {
                        otherReferences.add(reference.getIdentifier());
                    }
                    continue;
                }
                if (!(Nodes.enclosingCallable(call).orElse(null) instanceof MethodDeclaration caller)
                        || test && (graph.operations().simulated(call) || TestDoubles.simulated(reference))) {
                    continue;
                }
                List<MethodDeclaration> targets = MethodReferences.targets(reference, classes).stream()
                        .filter(target -> test || !graph.testMethod(target))
                        .filter(target -> target.getParameters().size() == 1)
                        .toList();
                if (targets.size() != 1) {
                    if (!test) {
                        otherReferences.add(reference.getIdentifier());
                    }
                    continue;
                }
                MethodDeclaration target = targets.getFirst();
                Binding binding = new Binding(caller, call, reference, target);
                invocations.put(call, binding);
                if (!test || graph.testMethod(target)) {
                    incoming.computeIfAbsent(target, ignored -> new ArrayList<>()).add(binding);
                }
            }
        }
        incoming.replaceAll((owner, bindings) -> List.copyOf(bindings));
    }

    public Optional<Binding> at(MethodCallExpr call) {
        return Optional.ofNullable(invocations.get(call));
    }

    public boolean hasIncoming(MethodDeclaration target) {
        return incoming.containsKey(target);
    }

    public boolean coversReferences(MethodDeclaration target, CallGraph graph) {
        if (otherReferences.contains(target.getNameAsString())) {
            return false;
        }
        List<Binding> bindings = incoming.get(target);
        return bindings != null && bindings.stream().allMatch(binding -> !binding.leavesTransaction()
                && graph.contexts().of(binding.caller()).at(binding.reference()).established());
    }

    /** Для локальной переменной точку исполнения можно выбрать только при единственном использовании. */
    public static Optional<MethodCallExpr> invocation(Node callback) {
        Node current = callback;
        while (current.getParentNode().orElse(null) instanceof CastExpr
                || current.getParentNode().orElse(null) instanceof EnclosedExpr) {
            current = current.getParentNode().orElseThrow();
        }
        Node parent = current.getParentNode().orElse(null);
        if (parent instanceof MethodCallExpr call && call.getArguments().size() == 1
                && call.getArgument(0) == current && TransactionScopes.isCallback(call)) {
            return Optional.of(call);
        }
        if (!(parent instanceof VariableDeclarator variable)
                || !(variable.getParentNode().orElse(null) instanceof VariableDeclarationExpr)) {
            return Optional.empty();
        }
        synchronized (variable) {
            if (variable.containsData(LOCAL_INVOCATION)) {
                return variable.getData(LOCAL_INVOCATION);
            }
        }
        Optional<MethodCallExpr> found = singleUse(variable);
        synchronized (variable) {
            variable.setData(LOCAL_INVOCATION, found);
        }
        return found;
    }

    private static Optional<MethodCallExpr> singleUse(VariableDeclarator variable) {
        BlockStmt block = variable.findAncestor(BlockStmt.class).orElse(null);
        if (block == null || ConstantValues.isReassigned(variable)) {
            return Optional.empty();
        }
        String name = variable.getNameAsString();
        List<NameExpr> uses = block.findAll(NameExpr.class, value -> value.getNameAsString().equals(name)
                && LocalTypes.findDeclaration(value).orElse(null) == variable);
        if (uses.size() != 1) {
            return Optional.empty();
        }
        NameExpr use = uses.getFirst();
        if (use.getParentNode().orElse(null) instanceof MethodCallExpr call && call.getArguments().size() == 1
                && call.getArgument(0) == use && TransactionScopes.isCallback(call)) {
            return Optional.of(call);
        }
        return Optional.empty();
    }
}
