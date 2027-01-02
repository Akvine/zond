package ru.akvine.zond.rules.support;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.LambdaExpr;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.NameExpr;
import com.github.javaparser.ast.expr.VariableDeclarationExpr;
import ru.akvine.zond.rules.support.CallChains.Step;

import java.util.ArrayDeque;
import java.util.Deque;
import java.util.function.BiPredicate;

/** Фактические аргументы переходят от цикла к операции только после обнаружения потенциального вызова. */
public final class OperationReachability {
    private static final int MAX_ALTERNATIVES = 64;
    private final BiPredicate<Step, Node> allowed;
    private Deque<Step> alternatives;
    private final Node entry;
    private boolean rejected;
    private int added;
    private ReceiverBinding.Selection dispatch;

    public OperationReachability(Node entry) {
        this(entry, (step, node) -> true);
    }

    public OperationReachability(Node entry, BiPredicate<Step, Node> allowed) {
        this.entry = entry;
        this.allowed = allowed;
    }

    public static OperationReachability network(Node entry) {
        return new OperationReachability(entry, (step, node) -> UrlOrigins.reachable(entry, step, node));
    }

    public boolean uncertainResource(Step last, Node operation) {
        return UrlOrigins.uncertainResource(entry, last, operation);
    }

    public boolean permits(CallGraph graph, Step previous, CallGraph.Call edge) {
        if (!ContainerDispatch.permits(graph, entry, previous, edge)) {
            return false;
        }
        if (graph.targetsOf(edge.site()).size() < 2) {
            return true;
        }
        if (dispatch == null || dispatch.caller() != previous || dispatch.site() != edge.site()) {
            dispatch = ReceiverBinding.select(graph, entry, previous, edge.site());
        }
        if (!dispatch.permits(edge.target())) {
            // В другом вызове этого помощника аргумент может иметь другой класс.
            rejected = true;
            return false;
        }
        return true;
    }

    /** Если первый путь выключен флагом, тот же помощник может вызываться с другими аргументами. */
    public boolean acceptsAlternative(Step previous, CallGraph.Call edge) {
        if (added >= MAX_ALTERNATIVES) {
            return false;
        }
        for (Step step = previous; step != null; step = step.previous()) {
            if (step.method() == edge.target()) {
                return false;
            }
        }
        return true;
    }

    public void add(Step alternative) {
        if (alternatives == null) {
            alternatives = new ArrayDeque<>();
        }
        added++;
        alternatives.addLast(alternative);
    }

    public boolean retry() {
        return rejected && alternatives != null && !alternatives.isEmpty();
    }

    public Step next() {
        return alternatives.removeFirst();
    }

    public boolean accepts(Step last, Node operation) {
        if (!allowed.test(last, operation)) {
            rejected = true;
            return false;
        }
        Deque<Step> path = new ArrayDeque<>();
        for (Step step = last; step != null; step = step.previous()) {
            path.addFirst(step);
        }
        ArgumentFacts facts = new ArgumentFacts();
        while (!path.isEmpty()) {
            Step step = path.removeFirst();
            Node caller = step.incoming() == null ? entry : step.incoming();
            if (caller instanceof MethodCallExpr call) {
                facts = facts.invoke(call, step.method());
            }
            Node site = path.isEmpty() ? operation : path.getFirst().incoming();
            if (!facts.reachable(site, step.method()) || unusedCallback(site, step.method(), facts)) {
                rejected = true;
                return false;
            }
        }
        return true;
    }

    public static boolean unusedCallback(Node site, MethodDeclaration method, ArgumentFacts facts) {
        if (LazyPipeline.insideDormantCallback(site)) {
            return true;
        }
        for (Node owner = site; owner != null && owner != method; owner = owner.getParentNode().orElse(null)) {
            if (!(owner instanceof LambdaExpr lambda)) {
                continue;
            }
            Expression value = lambda;
            while (value.getParentNode().orElse(null) instanceof Expression wrapper
                    && (wrapper.isCastExpr() || wrapper.isEnclosedExpr())) {
                value = wrapper;
            }
            if (value.getParentNode().orElse(null) instanceof VariableDeclarator local
                    && local.getParentNode().orElse(null) instanceof VariableDeclarationExpr
                    && method.findFirst(NameExpr.class, use -> use.getNameAsString().equals(local.getNameAsString())
                    && LocalTypes.findDeclaration(use).orElse(null) == local && facts.reachable(use, method)).isEmpty()) {
                return true;
            }
        }
        return false;
    }
}
