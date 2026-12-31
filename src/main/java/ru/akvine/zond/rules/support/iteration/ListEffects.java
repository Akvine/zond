package ru.akvine.zond.rules.support.iteration;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.LambdaExpr;
import com.github.javaparser.ast.expr.MethodCallExpr;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.rules.support.CallGraph;
import ru.akvine.zond.rules.support.ConstantValues;
import ru.akvine.zond.rules.support.Evidence;
import ru.akvine.zond.rules.support.InvocationNumbers;
import ru.akvine.zond.rules.support.LinearSources;
import ru.akvine.zond.rules.support.LocalDefinitions;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.Nodes;
import ru.akvine.zond.rules.support.iteration.ListMutation.Argument;

import java.util.ArrayList;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;

/** Эффект вызова сохраняет фактический список, включая вид среза и тип реализации в вызывающем методе. */
public final class ListEffects {
    private static final int MAX_DEPTH = 4;
    private static final int MAX_EDGES = 48;
    private final List<SourceFile> sources;
    private final Map<Node, LocalDefinitions> definitions = new IdentityHashMap<>();
    private CallGraph graph;

    public ListEffects(List<SourceFile> sources) {
        this.sources = sources;
    }

    public LocalDefinitions definitions(Node owner) {
        return definitions.computeIfAbsent(owner, LocalDefinitions::new);
    }

    public static boolean callback(MethodCallExpr call) {
        return call.getScope().isPresent() && Evidence.named(call, "run", "call", "accept", "apply", "test", "get")
                && LocalTypes.initialExpression(call.getScope().get()) instanceof LambdaExpr;
    }

    public static boolean potential(MethodCallExpr call) {
        return ListMutation.candidate(call) || !call.getArguments().isEmpty() || callback(call);
    }

    public List<ListMutation> changes(MethodCallExpr call) {
        if (!potential(call) || ConstantValues.isUnreachable(call, null)) {
            return List.of();
        }
        Node owner = Nodes.invocationOwner(call).orElse(call);
        LocalDefinitions local = definitions(owner);
        if (ListMutation.candidate(call)) {
            ListMutation change = ListMutation.find(call, local);
            return change == null ? List.of() : List.of(change);
        }
        boolean action = callback(call);
        if (graph == null) {
            graph = CallGraph.of(sources);
        }
        if (!action && (!graph.isLinked(call) || call.getArguments().stream().noneMatch(ListEffects::collection))) {
            return List.of();
        }
        Search search = new Search(call);
        InvocationNumbers numbers = new InvocationNumbers(graph, owner);
        if (action) {
            LambdaExpr lambda = LocalTypes.initialExpression(call.getScope().orElseThrow()).asLambdaExpr();
            search.body(lambda, local, Map.of(), numbers, 0);
        } else {
            search.enter(call, local, Map.of(), numbers, 0);
        }
        return search.changes;
    }

    public static boolean collection(Expression value) {
        if (value.isNameExpr() || value.isFieldAccessExpr()) {
            return LinearSources.isList(value) || LocalTypes.typeOf(value).filter("Collection"::equals).isPresent();
        }
        return value instanceof MethodCallExpr call && (ListStorage.slice(call) || ListStorage.wrapper(call));
    }

    public final class Search {
        private final MethodCallExpr site;
        private final List<ListMutation> changes = new ArrayList<>();
        private int remaining = MAX_EDGES;

        public Search(MethodCallExpr site) {
            this.site = site;
        }

        public void enter(MethodCallExpr call, LocalDefinitions local, Map<Node, Argument> current,
                          InvocationNumbers numbers, int depth) {
            if (depth >= MAX_DEPTH || call.getArguments().isEmpty() || !graph.isLinked(call)) {
                return;
            }
            List<MethodDeclaration> targets = graph.targetsOf(call);
            if (targets.size() != 1) {
                return;
            }
            MethodDeclaration method = targets.getFirst();
            if (method.getParameters().size() != call.getArguments().size() || method.getBody().isEmpty()) {
                return;
            }
            Map<Node, Argument> actual = new IdentityHashMap<>();
            for (int i = 0; i < call.getArguments().size(); i++) {
                Expression value = call.getArgument(i);
                if (collection(value) && !ConstantValues.isReassigned(method.getParameter(i))) {
                    Argument argument = Argument.bind(value, local, current);
                    actual.put(method.getParameter(i), argument);
                }
            }
            if (!actual.isEmpty()) {
                body(method, definitions(method), actual, numbers.enter(call, method), depth + 1);
            }
        }

        public void body(Node owner, LocalDefinitions local, Map<Node, Argument> actual,
                         InvocationNumbers numbers, int depth) {
            for (MethodCallExpr nested : owner.findAll(MethodCallExpr.class)) {
                if (--remaining < 0) {
                    break;
                }
                if (Nodes.isInNestedScope(nested, owner) || ConstantValues.isUnreachable(nested, null)
                        || !numbers.reachable(nested)) {
                    continue;
                }
                if (ListMutation.candidate(nested)) {
                    ListMutation change = ListMutation.find(site, nested, local, actual);
                    if (change != null && (owner instanceof LambdaExpr
                            || !Nodes.isInside(change.receiver(), owner))) {
                        changes.add(change);
                    }
                } else {
                    enter(nested, local, actual, numbers, depth);
                }
            }
        }
    }
}
