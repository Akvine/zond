package ru.akvine.zond.rules.support;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.expr.MethodCallExpr;
import ru.akvine.zond.enums.Confidence;
import lombok.experimental.UtilityClass;
import ru.akvine.zond.models.AnalysisCoverage;
import ru.akvine.zond.models.FindingEvidence;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.function.Function;
import java.util.function.Predicate;

/**
 * Поиск операции не в самом методе, а в тех, что он вызывает: напрямую или через несколько вызовов
 */
@UtilityClass
public class CallChains {
    private static final String ARROW = " -> ";

    /**
     * @param operation что нашли: описание операции (restTemplate.getForObject)
     * @param path      через какие методы до нее дошли, от первого вызванного к тому, где она стоит
     * @param conditional путь к операции проходит через условие или вложенный обработчик
     * @param exact     все вызовы внутри цепочки найдены по типам
     */
    public record Found(String operation, List<String> path, boolean exact,
                        List<FindingEvidence.Origin> origins, boolean conditional, boolean unboundInitializer,
                        boolean uncertainResource) {
        public Found(String operation, List<String> path, boolean exact,
                     List<FindingEvidence.Origin> origins, boolean conditional, boolean unboundInitializer) {
            this(operation, path, exact, origins, conditional, unboundInitializer, false);
        }

        public Found(String operation, List<String> path, boolean exact,
                     List<FindingEvidence.Origin> origins, boolean conditional) {
            this(operation, path, exact, origins, conditional, false);
        }

        public Found(String operation, List<String> path, boolean exact) {
            this(operation, path, exact, List.of(), false);
        }

        public FindingEvidence evidence(Node site) {
            return FindingEvidence.at(site, FindingEvidence.Kind.CALL_CHAIN, origins);
        }

        /**
         * @return уверенность находки по этой цепочке: если каждый вызов в ней найден по типам, путь установлен
         * точно; если хоть один угадан по именам - только вероятен
         * @param firstCallExact найден ли по типам вызов, с которого цепочка начинается
         */
        public Confidence confidence(boolean firstCallExact) {
            if (unboundInitializer || uncertainResource) {
                return Confidence.SUSPICION;
            }
            return exact && firstCallExact ? Confidence.CONFIRMED : Confidence.PROBABLE;
        }

        // load -> fetch
        public String chain() {
            return String.join(ARROW, path);
        }
    }

    /**
     * @param method    метод, в теле которого ищем операцию и вызовы дальше
     * @param depth     сколько вызовов можно пройти вглубь, считая сам метод: 1 - только его тело
     * @param skip      методы, в которые заходить не нужно: о них правило сообщает отдельно
     * @param operation распознает операцию в узле дерева
     */
    public Optional<Found> find(
            CallGraph graph,
            MethodDeclaration method,
            int depth,
            Predicate<MethodDeclaration> skip,
            Function<Node, Optional<String>> operation) {
        return find(graph, method, depth, skip, operation, node -> false);
    }

    /**
     * То же, но с кодом, который в счет не идет: операция и вызов в нем пропускаются
     *
     * @param outside распознает узел, который выполняется не вместе с методом, - например тело задачи, которую
     *                метод только ставит в расписание
     */
    public Optional<Found> find(
            CallGraph graph,
            MethodDeclaration method,
            int depth,
            Predicate<MethodDeclaration> skip,
            Function<Node, Optional<String>> operation,
            Predicate<Node> outside) {
        return skip.test(method) ? Optional.empty()
                : search(graph, method, depth, call -> skip.test(call.target()), operation, outside, false, null);
    }

    /** Решение о переходе зависит от места вызова: например, this.save() обходит прокси. */
    public Optional<Found> findFrom(
            CallGraph graph,
            CallGraph.Call first,
            int depth,
            Predicate<CallGraph.Call> skip,
            Function<Node, Optional<String>> operation,
            Predicate<Node> outside) {
        return depth <= 0 || outside.test(first.site()) || skip.test(first) ? Optional.empty()
                : search(graph, first.target(), depth, skip, operation, outside, false, null);
    }

    /** Для правил, у которых операция всегда является вызовом метода или конструктора. */
    public Optional<Found> operation(
            CallGraph graph,
            MethodDeclaration method,
            int depth,
            Predicate<CallGraph.Call> skip,
            Function<Node, Optional<String>> operation,
            Predicate<Node> outside) {
        return search(graph, method, depth, skip, operation, outside, true, null);
    }

    public Optional<Found> operationFrom(
            CallGraph graph,
            OperationReachability paths,
            MethodDeclaration method,
            int depth,
            Predicate<CallGraph.Call> skip,
            Function<Node, Optional<String>> operation,
            Predicate<Node> outside) {
        return search(graph, method, depth, skip, operation, outside, true, paths);
    }

    public Optional<Found> callbackOperation(CallGraph graph, MethodCallExpr call, int depth,
                                              Predicate<CallGraph.Call> skip, Function<Node, Optional<String>> operation) {
        return callbackOperation(graph, call, depth, skip, operation, OperationReachability::new);
    }

    public Optional<Found> callbackOperation(CallGraph graph, MethodCallExpr call, int depth,
                                              Predicate<CallGraph.Call> skip, Function<Node, Optional<String>> operation,
                                              Function<Node, OperationReachability> paths) {
        if (call.getArguments().size() == 1 && (call.getArgument(0).isMethodReferenceExpr()
                || call.getArgument(0).isNameExpr() || call.getArgument(0).isCastExpr()
                || call.getArgument(0).isEnclosedExpr()) && TransactionScopes.isCallback(call)) {
            Optional<TransactionCallbacks.Binding> callback = graph.templateCallbacks().at(call);
            if (callback.isPresent()) {
                return operationFrom(graph, paths.apply(callback.get().reference()), callback.get().target(),
                        depth, skip, operation, CodeContexts::isDeferred);
            }
        }
        return ReturnedCallbacks.invoked(call, graph).flatMap(invocation ->
                operationFrom(graph, paths.apply(invocation.creation()), invocation.factory(), depth,
                        skip, operation, invocation::excludes));
    }

    public record Step(MethodDeclaration method, Step previous, int depth, boolean exact, Node incoming) {
        public boolean conditional(Node last) {
            Node site = last;
            for (Step step = this; step != null; step = step.previous()) {
                if (Branches.isConditionalWithin(site, step.method())) {
                    return true;
                }
                site = step.incoming();
            }
            return false;
        }

        /** Тип bean в коде контейнера может выбираться только при запуске. */
        public boolean unboundInitializer(CallGraph graph) {
            for (Step step = this; step.previous() != null; step = step.previous()) {
                if (step.method().getNameAsString().equals("afterPropertiesSet")
                        && step.previous().method().getNameAsString().equals("invokeInitMethods")
                        && step.incoming() instanceof MethodCallExpr call
                        && graph.targetsOf(call).size() > 1) {
                    return true;
                }
            }
            return false;
        }

        public List<FindingEvidence.Origin> origins(Node last) {
            List<FindingEvidence.Origin> sites = new ArrayList<>();
            AnalysisCoverage.origin(last).ifPresent(sites::add);
            for (Step step = this; step.incoming() != null; step = step.previous()) {
                AnalysisCoverage.origin(step.incoming()).ifPresent(sites::add);
            }
            Collections.reverse(sites);
            return List.copyOf(sites);
        }
        public List<String> path() {
            List<String> names = new ArrayList<>();
            for (Step step = this; step != null; step = step.previous()) {
                names.add(step.method().getNameAsString());
            }
            Collections.reverse(names);
            return names;
        }
    }

    public Optional<Found> search(
            CallGraph graph,
            MethodDeclaration method,
            int depth,
            Predicate<CallGraph.Call> skip,
            Function<Node, Optional<String>> operation,
            Predicate<Node> outside,
            boolean indexed,
            OperationReachability paths) {
        if (depth <= 0 || method.getBody().isEmpty()) {
            return Optional.empty();
        }
        // Обход в ширину: к общему методу двух веток сначала приходим кратчайшим путем.
        // Иначе длинная ветка может исчерпать глубину и пометить метод пройденным для короткой.
        Set<MethodDeclaration> visited = Collections.newSetFromMap(new IdentityHashMap<>());
        ArrayDeque<Step> queue = new ArrayDeque<>();
        visited.add(method);
        queue.add(new Step(method, null, 1, true, null));
        while (!queue.isEmpty() || paths != null && paths.retry()) {
            Step step = queue.isEmpty() ? paths.next() : queue.removeFirst();
            List<Node> sites = indexed ? graph.operations().sitesOf(step.method())
                    : step.method().getBody().orElseThrow().findAll(Node.class);
            for (Node node : sites) {
                Optional<String> found = operation.apply(node);
                if (found.isPresent() && !outside.test(node)
                        && Nodes.enclosingCallable(node).orElse(null) == step.method()
                        && (paths == null || paths.accepts(step, node))) {
                    return Optional.of(new Found(found.get(), step.path(), step.exact(), step.origins(node),
                            step.conditional(node), step.unboundInitializer(graph),
                            paths != null && paths.uncertainResource(step, node)));
                }
            }
            if (step.depth() == depth) {
                continue;
            }
            if (paths != null) {
                for (Node node : sites) {
                    if (node instanceof MethodCallExpr lookup && BeanAcquisition.lookup(lookup)
                            && !outside.test(lookup)) {
                        BeanAcquisition.Binding binding = graph.acquisition(lookup).orElse(null);
                        if (binding == null) {
                            continue;
                        }
                        for (MethodDeclaration init : binding.repeated()) {
                            if (visited.add(init)) {
                                queue.addLast(new Step(init, step, step.depth() + 1, false, lookup));
                            }
                        }
                    }
                }
            }
            for (CallGraph.Call call : graph.callsFrom(step.method())) {
                boolean alternative = visited.contains(call.target());
                if (alternative && (paths == null || !paths.acceptsAlternative(step, call))
                        || call.target().getBody().isEmpty()
                        || outside.test(call.site()) || skip.test(call)
                        || paths != null && !paths.permits(graph, step, call)) {
                    continue;
                }
                Step next = new Step(call.target(), step, step.depth() + 1,
                        step.exact() && graph.isExact(call.site()), call.site());
                if (alternative) {
                    paths.add(next);
                } else {
                    visited.add(call.target());
                    queue.addLast(next);
                }
            }
        }
        return Optional.empty();
    }
}
