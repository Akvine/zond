package ru.akvine.zond.rules.streams;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.expr.AssignExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.UnaryExpr;
import ru.akvine.zond.rules.performance.ArgumentWrites;
import ru.akvine.zond.rules.performance.ReadConditions;
import ru.akvine.zond.rules.performance.ReadUse;
import ru.akvine.zond.rules.performance.ReadValue;
import ru.akvine.zond.rules.support.CallGraph;
import ru.akvine.zond.rules.support.ConstantValues;
import ru.akvine.zond.rules.support.LocalDefinitions;
import ru.akvine.zond.rules.support.Nodes;

import java.util.ArrayList;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;

/** Версия входа меняется при записи в список, элемент массива или представление того же контейнера. */
public final class AggregateMutations {
    private static final int MAX_DEPTH = 4;
    private static final int MAX_VISITS = 96;
    private final Map<Node, LocalDefinitions> definitions = new IdentityHashMap<>();
    private final Map<Node, List<Write>> byOwner = new IdentityHashMap<>();
    private final CallGraph graph;
    private final AggregateElements elements;

    public record Write(Node site, String root, ReadConditions guard) {
    }

    public AggregateMutations(CallGraph graph, int targetJava) {
        this.graph = graph;
        this.elements = new AggregateElements(graph, targetJava);
    }

    public LocalDefinitions definitions(Node owner) {
        return definitions.computeIfAbsent(owner, LocalDefinitions::new);
    }

    public static ReadConditions conditions(Node site, Node owner) {
        return ReadConditions.atNode(site, ReadUse.naming(owner instanceof MethodDeclaration method ? method : null));
    }

    public static boolean within(Node write, MethodCallExpr first, MethodCallExpr last) {
        return write.getEnd().isPresent() && (first == null || write.getEnd().get().isAfter(first.getEnd().orElseThrow()))
                && (last == null || write.getEnd().get().isBefore(last.getEnd().orElseThrow()));
    }

    public ReadConditions unchanged(Node owner, AggregateInput input, MethodCallExpr first,
                                    MethodCallExpr last, ReadConditions path) {
        return new Search().unchanged(owner, input, first, last, path, 0);
    }

    public List<Write> index(Node owner) {
        List<Write> writes = new ArrayList<>();
        owner.walk(site -> {
            if (site instanceof MethodCallExpr call) {
                if (Nodes.invocationOwner(call).orElse(null) != owner || ConstantValues.isUnreachable(call, null)) {
                    return;
                }
                Expression target = PeekMethods.destination(call);
                if (target == null && (ArgumentWrites.setter(call) || call.getNameAsString().equals("drainTo"))) {
                    target = call.getScope().orElse(null);
                }
                if (target == null) {
                    target = elements.referenceWrite(call);
                }
                if (target != null) {
                    add(writes, owner, call, target);
                }
                if (!call.getArguments().isEmpty() && graph.isLinked(call)) {
                    writes.add(new Write(call, null, conditions(call, owner)));
                }
            } else if (site instanceof AssignExpr assignment && !assignment.getTarget().isNameExpr()) {
                add(writes, owner, site, ArgumentWrites.root(assignment.getTarget()));
            } else if (site instanceof UnaryExpr update && ArgumentWrites.step(update)) {
                add(writes, owner, site, ArgumentWrites.root(update.getExpression()));
            }
        });
        return List.copyOf(writes);
    }

    public void add(List<Write> writes, Node owner, Node site, Expression target) {
        AggregateInput input = AggregateInput.resolve(elements.container(target), definitions(owner));
        if (input != null && Nodes.invocationOwner(site).orElse(null) == owner) {
            ReadConditions guard = conditions(site, owner);
            writes.add(new Write(site, input.key().root(), guard));
        }
    }

    public final class Search {
        private int remaining = MAX_VISITS;

        public ReadConditions unchanged(Node owner, AggregateInput input, MethodCallExpr first, MethodCallExpr last,
                                        ReadConditions path, int depth) {
            if (depth > MAX_DEPTH || --remaining < 0 || !path.possible()) {
                return ReadConditions.NEVER;
            }
            for (Write write : byOwner.computeIfAbsent(owner, AggregateMutations.this::index)) {
                if (!within(write.site(), first, last) || !path.compatible(write.guard())) {
                    continue;
                }
                if (write.root() != null) {
                    if (write.root().equals(input.key().root())) {
                        path = path.and(write.guard().withoutWrite());
                    }
                } else if (write.site() instanceof MethodCallExpr helper) {
                    path = through(helper, owner, input, path, write.guard(), depth);
                }
                if (!path.possible()) {
                    return path;
                }
            }
            return path;
        }

        public ReadConditions through(MethodCallExpr helper, Node owner, AggregateInput input, ReadConditions path,
                                      ReadConditions guard, int depth) {
            for (int i = 0; i < helper.getArguments().size(); i++) {
                Expression argument = elements.container(helper.getArgument(i));
                AggregateInput actual = AggregateInput.resolve(argument, definitions(owner));
                if (actual == null || !actual.key().root().equals(input.key().root())) {
                    continue;
                }
                for (MethodDeclaration method : graph.targetsOf(helper)) {
                    if (i >= method.getParameters().size() || method.getBody().isEmpty()) {
                        continue;
                    }
                    ReadValue key = ReadValue.local(method.getParameter(i).getNameAsString(), method.getParameter(i));
                    AggregateInput parameter = new AggregateInput(key, actual.root());
                    ReadConditions inner = unchanged(method, parameter, null, null, ReadConditions.ALWAYS, depth + 1);
                    if (inner == ReadConditions.ALWAYS) {
                        continue;
                    }
                    ReadConditions bound = inner.bind(helper, ReadUse.naming(owner instanceof MethodDeclaration caller ? caller : null));
                    path = path.and(guard.withoutWrite().alternative(bound));
                }
            }
            return path;
        }
    }
}
