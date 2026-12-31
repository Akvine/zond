package ru.akvine.zond.rules.performance;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.ObjectCreationExpr;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.support.CallChains;
import ru.akvine.zond.rules.support.CallGraph;
import ru.akvine.zond.rules.support.CodeContexts;
import ru.akvine.zond.rules.support.ConstantValues;
import ru.akvine.zond.rules.support.IterationBounds;
import ru.akvine.zond.rules.support.LazyPipeline;
import ru.akvine.zond.rules.support.LibrarySymbols;
import ru.akvine.zond.rules.support.LinearSources;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.Loops;
import ru.akvine.zond.rules.support.Nodes;
import ru.akvine.zond.rules.support.OperationIndex;
import ru.akvine.zond.rules.support.SharedState;
import ru.akvine.zond.rules.support.StreamDemand;

import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.function.Predicate;

public final class FallbackWork {
    private static final Set<String> TERMINALS = Set.of("toList", "toArray", "collect", "reduce", "min", "max",
            "average", "sum", "summaryStatistics", "anyMatch", "allMatch", "noneMatch");
    private static final Set<String> COPIES = Set.of("java.util.List", "java.util.Set", "java.util.Map", "java.util.Arrays");
    private final List<SourceFile> sources;
    private CallGraph graph;

    public FallbackWork(List<SourceFile> sources) {
        this.sources = sources;
    }

    public record Work(Node site, String operation, CallChains.Found path) {
        public Violation explain(Violation finding, String decision, boolean enabled) {
            Violation risk = path == null ? finding : finding.withEvidence(path.evidence(site));
            if (!enabled) {
                return risk;
            }
            int line = site.getBegin().map(position -> position.line).orElse(1);
            return risk.withSteps(List.of(
                    new Violation.Step(risk.file(), line, operation, 0),
                    new Violation.Step(risk.file(), risk.line(), decision, 0)));
        }
    }

    /** Переменную, используемую ещё где-то или подготовленную до всего цикла, не считаем запасным вычислением. */
    public static Expression value(MethodCallExpr call, int position) {
        Expression value = Nodes.unwrap(call.getArgument(position));
        for (int step = 0; step < 8; step++) {
            VariableDeclarator local = LocalTypes.stableLocal(value).orElse(null);
            if (local == null || local.getInitializer().isEmpty() || StreamDemand.singleRead(local) != value
                    || SharedState.execution(local) != SharedState.execution(call)
                    || Loops.enclosingIteration(local).orElse(null) != Loops.enclosingIteration(call).orElse(null)) {
                break;
            }
            value = Nodes.unwrap(local.getInitializer().orElseThrow());
        }
        return value;
    }

    public static boolean active(MethodCallExpr call) {
        return !ConstantValues.isUnreachable(call, null) && !LazyPipeline.insideDormantCallback(call);
    }

    public Work eager(Expression value, Predicate<Node> onlyOnMiss) {
        if (value.isLambdaExpr() || value.isMethodReferenceExpr() || value.isLiteralExpr()) {
            return null;
        }
        for (MethodCallExpr call : value.findAll(MethodCallExpr.class)) {
            if (skip(call, value, onlyOnMiss)) {
                continue;
            }
            Optional<String> cost = operation(call);
            if (cost.isPresent()) {
                return new Work(call, cost.get(), null);
            }
            List<MethodDeclaration> targets = graph().targetsOf(call);
            if (targets.size() == 1) {
                Optional<CallChains.Found> delegated = CallChains.operation(graph(), targets.getFirst(), 3,
                        edge -> false, this::operation, CodeContexts::isDeferred);
                if (delegated.isPresent()) {
                    return new Work(call, delegated.get().operation(), delegated.get());
                }
            }
        }
        for (ObjectCreationExpr creation : value.findAll(ObjectCreationExpr.class)) {
            if (copy(creation) && !skip(creation, value, onlyOnMiss)) {
                return new Work(creation, "копирование данных", null);
            }
        }
        return null;
    }

    public static boolean skip(Node node, Node boundary, Predicate<Node> onlyOnMiss) {
        return node != boundary && Nodes.isInNestedScope(node, boundary)
                || ConstantValues.isUnreachable(node, null) || onlyOnMiss.test(node);
    }

    public CallGraph graph() {
        if (graph == null) {
            graph = CallGraph.of(sources);
        }
        return graph;
    }

    public Optional<String> operation(Node node) {
        if (node instanceof ObjectCreationExpr creation && copy(creation)) {
            return Optional.of("копирование данных");
        }
        if (!(node instanceof MethodCallExpr call)) {
            return Optional.empty();
        }
        String method = call.getNameAsString();
        if (TERMINALS.contains(method) && call.getScope().filter(IterationBounds::isStream)
                .filter(input -> !IterationBounds.isSmallSource(input)).isPresent()) {
            return Optional.of("обход потока");
        }
        if ((method.equals("copyOf") || method.equals("copyOfRange")) && !call.getArguments().isEmpty()
                && COPIES.stream().anyMatch(owner -> LibrarySymbols.on(call, owner))
                && !IterationBounds.isSmallSource(call.getArgument(0))) {
            return Optional.of("копирование данных");
        }
        if (method.equals("compile") && LibrarySymbols.on(call, "java.util.regex.Pattern")) {
            return Optional.of("компиляция регулярного выражения");
        }
        OperationIndex operations = graph().operations();
        if (operations.repositoryAccess(call) || operations.executesSql(call)) {
            return Optional.of("обращение к базе данных");
        }
        if (operations.network(call).isPresent()) {
            return Optional.of("сетевой вызов");
        }
        if (operations.file(call).isPresent()) {
            return Optional.of("файловая операция");
        }
        return Optional.empty();
    }

    public static boolean copy(ObjectCreationExpr creation) {
        if (creation.getArguments().size() != 1 || creation.getAnonymousClassBody().isPresent()) {
            return false;
        }
        Expression source = Nodes.unwrap(creation.getArgument(0));
        if (IterationBounds.isSmallSource(source)) {
            return false;
        }
        return LinearSources.collectionType(creation.getType()) && LinearSources.isCollection(source)
                || LinearSources.mapType(creation.getType()) && LinearSources.isMap(source);
    }
}
