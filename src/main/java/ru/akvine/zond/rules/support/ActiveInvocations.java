package ru.akvine.zond.rules.support;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.expr.LambdaExpr;
import com.github.javaparser.ast.expr.MethodCallExpr;
import ru.akvine.zond.models.SourceFile;

import java.util.ArrayDeque;
import java.util.Deque;
import java.util.List;
import java.util.function.Function;

/** Поиск ограничен глубиной и общим числом переходов, включая разветвления в общих методах DAO. */
public final class ActiveInvocations {
    private static final int MAX_DEPTH = 4;
    private static final int MAX_EDGES = 48;
    private final CallGraph.Invocations entries;
    private final CallGraph graph;

    public ActiveInvocations(List<SourceFile> sources) {
        this.entries = CallGraph.unambiguousInvocations(sources);
        this.graph = CallGraph.of(sources);
    }

    public static boolean active(MethodCallExpr site) {
        if (TestClasses.isInside(site) || ConstantValues.isUnreachable(site, null)
                || LazyPipeline.insideDormantCallback(site)) {
            return false;
        }
        LambdaExpr lambda = site.findAncestor(LambdaExpr.class).orElse(null);
        return lambda == null || !LazyPipeline.unconsumed(lambda, false, 12)
                || !DataCallbacks.applications(lambda, 0).isEmpty();
    }

    public <T> T first(MethodCallExpr site, Function<List<CallGraph.Invocation>, T> visitor) {
        return new Search<>(visitor).resolve(Nodes.invocationOwner(site).orElse(null));
    }

    public InvocationNumbers arguments(MethodCallExpr site, List<CallGraph.Invocation> route) {
        InvocationFrame frame = InvocationFrame.resolve(graph, site, route);
        return frame == null ? null : frame.numbers();
    }

    public final class Search<T> {
        private final Function<List<CallGraph.Invocation>, T> visitor;
        private final Deque<CallGraph.Invocation> route = new ArrayDeque<>();
        private int remaining = MAX_EDGES;

        public Search(Function<List<CallGraph.Invocation>, T> visitor) {
            this.visitor = visitor;
        }

        public T resolve(Node entry) {
            boolean forwarded = false;
            if (entry instanceof MethodDeclaration owner && route.size() < MAX_DEPTH && !owner.getParameters().isEmpty()) {
                for (CallGraph.Invocation invocation : entries.uniqueCallsTo(owner)) {
                    if (--remaining < 0) {
                        break;
                    }
                    MethodCallExpr call = invocation.site();
                    if (call.getArguments().size() != owner.getParameters().size()
                            || invocation.caller() == owner || !active(call)) {
                        continue;
                    }
                    forwarded = true;
                    route.addFirst(invocation);
                    T found = resolve(invocation.caller());
                    route.removeFirst();
                    if (found != null) {
                        return found;
                    }
                }
            }
            return forwarded ? null : visitor.apply(List.copyOf(route));
        }
    }
}
