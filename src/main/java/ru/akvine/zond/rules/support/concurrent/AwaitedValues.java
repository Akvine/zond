package ru.akvine.zond.rules.support.concurrent;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.Parameter;
import com.github.javaparser.ast.expr.ConditionalExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.SwitchExpr;
import com.github.javaparser.ast.stmt.ReturnStmt;
import ru.akvine.zond.rules.support.BranchConditions;
import ru.akvine.zond.rules.support.BranchConditions.Path;
import ru.akvine.zond.rules.support.CallFrame;
import ru.akvine.zond.rules.support.CallGraph;
import ru.akvine.zond.rules.support.ConstantValues;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.Nodes;
import ru.akvine.zond.rules.support.text.SwitchValues;

import java.util.ArrayDeque;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.BiPredicate;
import java.util.function.Function;
import java.util.function.Predicate;

/** Сопоставляет ожидание и источник работы только на совместимых путях выполнения. */
public final class AwaitedValues {
    private static final int MAX_VALUES = 256;
    private static final Set<String> RESULTS = Set.of("Future", "CompletableFuture", "CompletionStage", "Mono", "Flux");
    private final CallGraph graph;
    private final BranchConditions conditions = new BranchConditions();
    private final Map<Expression, Input> seen = new IdentityHashMap<>();
    private final ArrayDeque<Input> queue = new ArrayDeque<>();
    private int remaining = MAX_VALUES;

    private AwaitedValues(CallGraph graph) {
        this.graph = graph;
    }

    public record Input(Expression value, CallFrame frame, Path path) {
        public MethodCallExpr invocation(MethodCallExpr operation) {
            CallFrame current = frame;
            MethodCallExpr site = operation;
            while (current.outer() != null && current.call() instanceof MethodCallExpr caller) {
                site = caller;
                current = current.outer();
            }
            return site;
        }
    }

    /** Проверяем и саму операцию, и место её вызова в исходном методе. */
    public static Optional<MethodCallExpr> first(MethodCallExpr site, CallGraph graph, Predicate<MethodCallExpr> terminal,
                                                BiPredicate<MethodCallExpr, MethodCallExpr> accepts) {
        return first(site, graph, terminal, accepts, WaitDependencies::sources);
    }

    public static Optional<MethodCallExpr> first(MethodCallExpr site, CallGraph graph, Predicate<MethodCallExpr> terminal,
                                                BiPredicate<MethodCallExpr, MethodCallExpr> accepts,
                                                Function<MethodCallExpr, List<Expression>> dependencies) {
        return new AwaitedValues(graph).search(site, terminal, accepts, dependencies);
    }

    public Optional<MethodCallExpr> search(MethodCallExpr site, Predicate<MethodCallExpr> terminal,
                                           BiPredicate<MethodCallExpr, MethodCallExpr> accepts,
                                           Function<MethodCallExpr, List<Expression>> dependencies) {
        CallFrame root = new CallFrame(site);
        Node owner = Nodes.enclosingCallable(site).orElse(null);
        Path path = conditions.returnPath(site, owner, root);
        if (terminal.test(site)) {
            site.getScope().ifPresent(receiver -> enqueue(receiver, root, path));
        } else {
            new DelegatedWaits(graph, terminal, this, conditions).collect(site, root, path);
        }
        while (!queue.isEmpty()) {
            Input input = queue.removeFirst();
            Expression value = input.value();
            if (value instanceof MethodCallExpr call) {
                if (accepts.test(call, input.invocation(call))) {
                    return Optional.of(call);
                }
                List<Expression> sources = dependencies.apply(call);
                if (sources == null) {
                    returned(call, input);
                } else {
                    for (Expression source : sources) {
                        enqueue(source, input.frame(), input.path());
                    }
                }
            } else if (value.isNameExpr()) {
                read(input);
            } else if (value instanceof ConditionalExpr choice) {
                select(choice, input);
            } else if (value instanceof SwitchExpr selection) {
                for (Expression result : SwitchValues.results(selection, input.frame().facts())) {
                    for (Path selected : conditions.selections(selection, result, input.frame())) {
                        enqueue(result, input.frame(), input.path().merge(selected));
                    }
                }
            } else if (value.isCastExpr()) {
                enqueue(value.asCastExpr().getExpression(), input.frame(), input.path());
            }
        }
        return Optional.empty();
    }

    public void enqueue(Expression expression, CallFrame frame, Path path) {
        if (path == null || remaining <= 0) {
            return;
        }
        Expression value = Nodes.unwrap(expression);
        Input previous = seen.get(value);
        if (previous != null && previous.frame() == frame && previous.path().equals(path)) {
            return;
        }
        Input input = new Input(value, frame, path);
        seen.put(value, input);
        queue.add(input);
        remaining--;
    }

    public void select(ConditionalExpr choice, Input input) {
        CallFrame frame = input.frame();
        Optional<Boolean> known = frame.facts().condition(choice.getCondition());
        for (boolean truth : List.of(true, false)) {
            if (known.isPresent() && known.get() != truth) {
                continue;
            }
            Path selected = conditions.assume(choice.getCondition(), truth, frame);
            enqueue(truth ? choice.getThenExpr() : choice.getElseExpr(), frame,
                    BranchConditions.combine(input.path(), selected));
        }
    }

    public void read(Input input) {
        Expression value = input.value();
        CallFrame frame = input.frame();
        Node declared = LocalTypes.findDeclaration(value).orElse(null);
        if (declared instanceof Parameter parameter && frame.outer() != null && !ConstantValues.isReassigned(parameter)) {
            Expression argument = frame.argument(parameter);
            if (argument != null) {
                enqueue(argument, frame.outer(), input.path());
                return;
            }
        }
        List<Expression> alternatives = frame.definitions().alternatives(value);
        for (Expression source : alternatives) {
            Path assignment = alternatives.size() == 1 ? Path.ANY : conditions.assignment(source, value, declared, frame);
            enqueue(source, frame, BranchConditions.combine(input.path(), assignment));
        }
    }

    public void returned(MethodCallExpr call, Input input) {
        MethodDeclaration method = graph.declarationOf(call).orElse(null);
        if (method == null || !CallFrame.fixed(method) || !RESULTS.contains(LocalTypes.typeName(method.getType()))
                || method.getParameters().size() != call.getArguments().size()
                || !DelegatedWaits.canEnter(input.frame(), method)) {
            return;
        }
        CallFrame frame = input.frame().enter(call, method);
        for (ReturnStmt result : method.getBody().get().findAll(ReturnStmt.class)) {
            if (result.getExpression().isPresent() && !Nodes.isInNestedScope(result, method)
                    && frame.facts().reachable(result, method)) {
                Path chosen = conditions.returnPath(result, method, frame);
                enqueue(result.getExpression().get(), frame, BranchConditions.combine(input.path(), chosen));
            }
        }
    }
}
