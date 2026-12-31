package ru.akvine.zond.rules.support;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.FieldDeclaration;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.Parameter;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.NameExpr;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/** От поиска по ключу идём к местам вызова, подставляя аргументы в параметры на каждом шаге. */
public final class LookupCallers {
    private static final int RECEIVER = -1;
    private static final Set<String> TERMINALS = Set.of("toList", "toArray", "collect", "count", "reduce",
            "forEach", "forEachOrdered", "min", "max", "anyMatch", "noneMatch", "allMatch");

    private LookupCallers() {
    }

    /** Номера параметров могут меняться у каждой обёртки. Для поля следим за объектом-владельцем. */
    public record Inputs(int source, Set<Integer> keys) {
        public boolean usesField() {
            return source == RECEIVER;
        }

        public Optional<Expression> argument(MethodCallExpr site, MethodDeclaration method) {
            if (!usesField()) {
                return Optional.of(site.getArgument(source));
            }
            return method.isStatic() ? Optional.empty() : site.getScope().map(Nodes::unwrap)
                    .filter(scope -> !scope.isThisExpr());
        }
    }

    public record Summary(MethodDeclaration method, Inputs inputs, KeyLookups.Lookup lookup) {
    }

    public record Repetition(MethodCallExpr site, List<MethodCallExpr> path, String source, boolean freshOwner) {
    }

    public record Step(MethodDeclaration method, Inputs inputs, Step next, MethodCallExpr call, int depth) {
        public Step(MethodDeclaration method, Inputs inputs) {
            this(method, inputs, null, null, 0);
        }

        public List<MethodCallExpr> path() {
            List<MethodCallExpr> calls = new ArrayList<>(depth);
            for (Step step = this; step.call() != null; step = step.next()) {
                calls.add(step.call());
            }
            return List.copyOf(calls);
        }

        /** Разные вызовы одной обёртки могут включать и отключать проход по данным. */
        public boolean reaches(MethodCallExpr site, Node lookup) {
            ArgumentFacts facts = new ArgumentFacts();
            MethodCallExpr invocation = site;
            for (Step step = this; step != null; step = step.next()) {
                facts = facts.invoke(invocation, step.method());
                Node nextSite = step.call() == null ? lookup : step.call();
                if (!facts.reachable(nextSite, step.method())) {
                    return false;
                }
                invocation = step.call();
            }
            return true;
        }

        /** Вызов service.handle(rows, id) может сканировать rows или поле service.registry.items. */
        public String sourceName(Optional<Expression> argument, Summary summary) {
            List<String> parts = new ArrayList<>();
            argument.map(Nodes::receiverLabel).ifPresent(parts::add);
            for (Step step = this; step.next() != null; step = step.next()) {
                if (step.inputs().usesField()) {
                    Step target = step.next();
                    target.inputs().argument(step.call(), target.method()).map(Step::fieldName).ifPresent(parts::add);
                }
            }
            if (summary.inputs().usesField()) {
                parts.add(fieldName(summary.lookup().collection()));
            }
            return String.join(".", parts);
        }

        private static String fieldName(Expression expression) {
            String name = Nodes.receiverLabel(expression);
            return name.startsWith("this.") ? name.substring("this.".length()) : name;
        }
    }

    public static Optional<Summary> summarize(KeyLookups.Lookup lookup) {
        if (!(Nodes.enclosingCallable(lookup.place()).orElse(null) instanceof MethodDeclaration method)
                || Nodes.isInNestedScope(lookup.place(), method) || Loops.isRepeated(lookup.place())) {
            return Optional.empty();
        }
        // Возвращённый Stream ещё не начал обход. Для него нужен анализ потребителя.
        if (lookup.place() instanceof MethodCallExpr call && call.getNameAsString().equals("filter")
                && !lookup.findsOne()
                && StreamChains.callsAfter(call).stream().noneMatch(next -> TERMINALS.contains(next.getNameAsString()))) {
            return Optional.empty();
        }
        return inputs(method, Optional.of(lookup.collection()), lookup.keys())
                .map(binding -> new Summary(method, binding, lookup));
    }

    public static List<Repetition> find(CallGraph.Invocations graph, Summary summary, int depth) {
        return find(graph, summary, depth, 0);
    }

    public static List<Repetition> find(CallGraph.Invocations graph, Summary summary, int depth, int targetJava) {
        List<Repetition> result = new ArrayList<>();
        ArrayDeque<Step> pending = new ArrayDeque<>();
        pending.add(new Step(summary.method(), summary.inputs()));
        // Одна обёртка может передавать параметры в разном порядке. Учитываем это даже при рекурсии.
        Map<Node, Set<Inputs>> visited = new IdentityHashMap<>();
        while (!pending.isEmpty()) {
            Step step = pending.removeFirst();
            // Два вызова одной функции у разных полей (primary.has и archive.has) читают разные списки.
            Node context = step.call() == null ? step.method() : step.call();
            if (step.depth() >= depth
                    || !visited.computeIfAbsent(context, ignored -> new HashSet<>()).add(step.inputs())) {
                continue;
            }
            for (CallGraph.Invocation call : graph.uniqueCallsTo(step.method())) {
                MethodCallExpr site = call.site();
                if (site.getArguments().size() != step.method().getParameters().size()
                        || !LookupRepeat.active(site)) {
                    continue;
                }
                Optional<Expression> source = step.inputs().argument(site, step.method());
                List<Expression> keys = step.inputs().keys().stream().map(site::getArgument).toList();
                Optional<Node> iteration = LookupRepeat.iteration(site, targetJava);
                if (iteration.isPresent()) {
                    if (LookupRepeat.repeated(site, iteration.get(), source, keys)
                            && LookupRepeat.sharedAtCaller(summary.lookup().collection(), source, site, iteration.get())
                            && step.reaches(site, summary.lookup().place())) {
                        result.add(new Repetition(site, step.path(), step.sourceName(source, summary),
                                freshOwner(source, summary)));
                    }
                } else if (step.depth() + 1 < depth && call.caller() instanceof MethodDeclaration caller
                        && !Loops.isRepeated(site) && !Nodes.isInNestedScope(site, caller)) {
                    inputs(caller, source, keys).ifPresent(binding ->
                            pending.addLast(new Step(caller, binding, step, site, step.depth() + 1)));
                }
            }
        }
        return result;
    }

    // У только что созданного владельца поле может быть пустым до первого заполнения.
    private static boolean freshOwner(Optional<Expression> source, Summary summary) {
        return summary.inputs().usesField()
                && source.flatMap(LocalTypes::findInitializer).filter(Expression::isObjectCreationExpr).isPresent()
                && LocalTypes.findInitializer(summary.lookup().collection()).filter(Expression::isObjectCreationExpr)
                        .filter(initializer -> initializer.asObjectCreationExpr().getArguments().isEmpty()).isPresent();
    }

    public static Optional<Inputs> inputs(MethodDeclaration method, Optional<Expression> source, List<Expression> keys) {
        int position = RECEIVER;
        if (source.isPresent()) {
            Node declaration = LookupRepeat.declarationOf(source.get()).orElse(null);
            if (declaration instanceof Parameter parameter && !parameter.isVarArgs()
                    && parameter.getParentNode().orElse(null) == method) {
                position = method.getParameters().indexOf(parameter);
            } else if (declaration == null || !(declaration.getParentNode().orElse(null) instanceof FieldDeclaration)) {
                return Optional.empty();
            }
        }
        Set<Integer> parameters = keyParameters(method, keys);
        return parameters.isEmpty() ? Optional.empty() : Optional.of(new Inputs(position, parameters));
    }

    // long id = order.id() зависит от параметра order, даже если в самом if упоминается лишь id.
    private static Set<Integer> keyParameters(MethodDeclaration method, List<Expression> keys) {
        Set<Integer> parameters = new HashSet<>();
        Set<Node> visited = Collections.newSetFromMap(new IdentityHashMap<>());
        ArrayDeque<Expression> pending = new ArrayDeque<>(keys);
        while (!pending.isEmpty()) {
            Expression key = pending.removeFirst();
            for (NameExpr name : key.findAll(NameExpr.class)) {
                Node declaration = LocalTypes.findDeclaration(name).orElse(null);
                if (declaration == null || !visited.add(declaration) || ConstantValues.isReassigned(declaration)) {
                    continue;
                }
                if (declaration instanceof Parameter parameter && !parameter.isVarArgs()
                        && parameter.getParentNode().orElse(null) == method) {
                    parameters.add(method.getParameters().indexOf(parameter));
                } else if (declaration instanceof VariableDeclarator local && Nodes.isInside(local, method)) {
                    local.getInitializer().ifPresent(pending::addLast);
                }
            }
        }
        return Set.copyOf(parameters);
    }
}
