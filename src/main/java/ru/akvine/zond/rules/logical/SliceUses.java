package ru.akvine.zond.rules.logical;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.AssignExpr;
import com.github.javaparser.ast.expr.BinaryExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.LambdaExpr;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.NameExpr;
import com.github.javaparser.ast.expr.VariableDeclarationExpr;
import ru.akvine.zond.rules.performance.ReadConditions;
import ru.akvine.zond.rules.performance.ReadUse;
import ru.akvine.zond.rules.support.ConstantValues;
import ru.akvine.zond.rules.support.DataCallbacks;
import ru.akvine.zond.rules.support.DataTraversal;
import ru.akvine.zond.rules.support.Evidence;
import ru.akvine.zond.rules.support.LibrarySymbols;
import ru.akvine.zond.rules.support.LocalDefinitions;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.Nodes;
import ru.akvine.zond.rules.support.iteration.ListEffects;
import ru.akvine.zond.rules.support.iteration.ListMutation;
import ru.akvine.zond.rules.support.iteration.ListStorage;

import java.util.ArrayList;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;

/** Запись важна, только если затем на том же пути используют старое окно, включая его локальные алиасы. */
public final class SliceUses {
    private final Node owner;
    private final LocalDefinitions definitions;
    private final List<Write> writes = new ArrayList<>();
    private final Map<MethodCallExpr, List<Read>> reads = new IdentityHashMap<>();
    private final Map<Node, ReadConditions> conditions = new IdentityHashMap<>();

    public record Write(ListMutation mutation, Node execution) {
    }

    public record Read(NameExpr name, Node execution) {
    }

    public record Fault(Write write, Read read) {
    }

    public SliceUses(Node owner, ListEffects effects) {
        this.owner = owner;
        this.definitions = effects.definitions(owner);
        for (MethodCallExpr call : owner.findAll(MethodCallExpr.class)) {
            if (Nodes.invocationOwner(call).orElse(null) != owner) {
                continue;
            }
            for (ListMutation change : effects.changes(call)) {
                for (Node execution : executions(call)) {
                    writes.add(new Write(change, execution));
                }
            }
        }
        if (!writes.isEmpty()) {
            for (NameExpr use : owner.findAll(NameExpr.class)) {
                if (!observes(use) || Nodes.invocationOwner(use).orElse(null) != owner
                        || !(LocalTypes.findDeclaration(use).orElse(null) instanceof VariableDeclarator)) {
                    continue;
                }
                ListStorage view = ListStorage.of(use, definitions);
                if (view.slice() != null && !ConstantValues.isUnreachable(use, null)) {
                    for (Node execution : executions(use)) {
                        reads.computeIfAbsent(view.slice(), ignored -> new ArrayList<>()).add(new Read(use, execution));
                    }
                }
            }
        }
    }

    public Fault check(MethodCallExpr slice) {
        List<Read> observations = reads.get(slice);
        if (observations == null) {
            return null;
        }
        ListStorage observed = ListStorage.of(slice, definitions);
        for (Write write : writes) {
            if (!write.mutation().target().invalidates(observed)) {
                continue;
            }
            for (Read read : observations) {
                if (Evidence.between(slice, write.execution(), read.execution()) && Evidence.before(slice, read.execution())
                        && path(slice).and(path(write.execution())).compatible(path(read.execution()))
                        && path(write.mutation().site()).compatible(path(read.name()))) {
                    return new Fault(write, read);
                }
            }
        }
        return null;
    }

    public ReadConditions path(Node site) {
        return conditions.computeIfAbsent(site, node -> ReadConditions.atNode(node,
                ReadUse.naming(null)));
    }

    public static List<Node> executions(Node site) {
        LambdaExpr action = site.findAncestor(LambdaExpr.class).orElse(null);
        if (action == null) {
            return List.of(site);
        }
        List<Node> result = new ArrayList<>();
        for (DataTraversal traversal : DataCallbacks.applications(action, 0)) {
            if (!ConstantValues.isUnreachable(traversal.operation(), null)) {
                result.add(traversal.operation());
            }
        }
        return result;
    }

    public static boolean observes(NameExpr use) {
        Expression current = use;
        for (int step = 0; step < 8; step++) {
            Node parent = current.getParentNode().orElse(null);
            if (parent instanceof VariableDeclarator local
                    && local.getParentNode().orElse(null) instanceof VariableDeclarationExpr) {
                return false;
            }
            if (parent instanceof AssignExpr assignment) {
                return assignment.getTarget() != current && LocalTypes.stableLocal(assignment.getTarget()).isEmpty();
            }
            if (parent instanceof BinaryExpr test && (test.getOperator() == BinaryExpr.Operator.NOT_EQUALS
                    || test.getOperator() == BinaryExpr.Operator.EQUALS)) {
                return false;
            }
            if (parent instanceof MethodCallExpr call) {
                if (ListStorage.wrapper(call) && call.getArgument(0) == current) {
                    current = call;
                    continue;
                }
                if (Evidence.named(call, "isNull", "nonNull", "requireNonNull")
                        && LibrarySymbols.on(call, "java.util.Objects") || call.getNameAsString().equals("getClass")) {
                    return false;
                }
            }
            return true;
        }
        return false;
    }
}
