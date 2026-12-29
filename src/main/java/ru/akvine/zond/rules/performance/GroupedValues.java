package ru.akvine.zond.rules.performance;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.LambdaExpr;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.MethodReferenceExpr;
import com.github.javaparser.ast.stmt.BlockStmt;
import com.github.javaparser.ast.stmt.ForEachStmt;
import com.github.javaparser.ast.stmt.ReturnStmt;
import ru.akvine.zond.rules.support.CallGraph;
import ru.akvine.zond.rules.support.CodeContexts;
import ru.akvine.zond.rules.support.DatabasePartitions;
import ru.akvine.zond.rules.support.LibrarySymbols;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.Loops;
import ru.akvine.zond.rules.support.MethodReferences;
import ru.akvine.zond.rules.support.Nodes;

import java.util.List;
import java.util.Set;
import java.util.function.Predicate;

/** Отдельный запрос на каждый ключ groupingBy. Размер группы заранее неизвестен и может оказаться равным единице. */
public final class GroupedValues {
    private static final String COLLECTORS = "java.util.stream.Collectors";
    private static final int MAX_STEPS = 12;
    private static final Set<String> TRAVERSAL = Set.of("stream", "parallelStream", "parallel", "unordered", "sequential");
    private static final Set<String> GROUPING = Set.of("groupingBy", "groupingByConcurrent", "partitioningBy");
    private static final Set<String> RESULTS = Set.of("toList", "toSet", "toUnmodifiableList", "toUnmodifiableSet");

    private GroupedValues() {
    }

    public static Predicate<Expression> sourceOf(Node site, CallGraph graph) {
        if (site instanceof MethodReferenceExpr reference) {
            MethodCallExpr operation = MethodReferences.perElementOperation(reference).orElse(null);
            if (operation != null && !CodeContexts.isRepeatedOverData(operation)) {
                return values(operation.getScope().orElse(null), null, graph);
            }
            return null;
        }
        Node iteration = Loops.enclosingIteration(site).orElse(null);
        if (iteration == null || CodeContexts.isRepeatedOverData(iteration)) {
            return null;
        }
        if (iteration instanceof LambdaExpr lambda
                && lambda.getParentNode().orElse(null) instanceof MethodCallExpr operation) {
            Expression input = operation.getScope().orElse(null);
            if (operation.getNameAsString().equals("forEach") && lambda.getParameters().size() == 2
                    && grouped(input, graph, MAX_STEPS)) {
                return value -> DatabasePartitions.isElement(value, lambda.getParameter(1));
            }
            if (lambda.getParameters().size() == 1) {
                return values(input, lambda.getParameter(0), graph);
            }
        }
        if (iteration instanceof ForEachStmt loop) {
            return values(loop.getIterable(), loop.getVariable().getVariable(0), graph);
        }
        return null;
    }

    public static Predicate<Expression> values(Expression input, Node element, CallGraph graph) {
        Expression current = input;
        for (int step = 0; current != null && step < MAX_STEPS; step++) {
            Expression value = Nodes.unwrap(current);
            if (value.isNameExpr()) {
                current = LocalTypes.stableLocal(value).flatMap(VariableDeclarator::getInitializer).orElse(null);
                continue;
            }
            if (!(value instanceof MethodCallExpr call) || call.getScope().isEmpty() || !call.getArguments().isEmpty()) {
                return null;
            }
            current = call.getScope().get();
            String method = call.getNameAsString();
            if (TRAVERSAL.contains(method)) {
                continue;
            }
            if (method.equals("values") && grouped(current, graph, MAX_STEPS)) {
                return group -> element == null || DatabasePartitions.isElement(group, element);
            }
            if (method.equals("entrySet") && element != null && grouped(current, graph, MAX_STEPS)) {
                return group -> group instanceof MethodCallExpr read && read.getNameAsString().equals("getValue")
                        && read.getArguments().isEmpty() && read.getScope().map(Nodes::unwrap)
                        .filter(receiver -> DatabasePartitions.isElement(receiver, element)).isPresent();
            }
            return null;
        }
        return null;
    }

    public static boolean grouped(Expression input, CallGraph graph, int remaining) {
        if (input == null || remaining <= 0) {
            return false;
        }
        Expression value = Nodes.unwrap(input);
        if (value.isNameExpr()) {
            return LocalTypes.stableLocal(value).flatMap(VariableDeclarator::getInitializer)
                    .filter(initial -> grouped(initial, graph, remaining - 1)).isPresent();
        }
        if (!(value instanceof MethodCallExpr call)) {
            return false;
        }
        if (call.getNameAsString().equals("collect") && call.getArguments().size() == 1) {
            return grouping(call.getArgument(0));
        }
        List<MethodDeclaration> targets = graph.targetsOf(call);
        if (targets.size() != 1) {
            return false;
        }
        BlockStmt body = targets.getFirst().getBody().orElse(null);
        return body != null && body.getStatements().size() == 1 && body.getStatement(0) instanceof ReturnStmt result
                && grouped(result.getExpression().orElse(null), graph, remaining - 1);
    }

    public static boolean grouping(Expression input) {
        if (!(Nodes.unwrap(input) instanceof MethodCallExpr collector) || !GROUPING.contains(collector.getNameAsString())
                || collector.getArguments().isEmpty() || !LibrarySymbols.qualified(collector, COLLECTORS)) {
            return false;
        }
        if (collector.getArguments().size() == 1) {
            return true;
        }
        Expression next = Nodes.unwrap(collector.getArguments().getLast().orElseThrow());
        for (int step = 0; step < MAX_STEPS && next instanceof MethodCallExpr downstream; step++) {
            if (!LibrarySymbols.qualified(downstream, COLLECTORS)) {
                return false;
            }
            if (RESULTS.contains(downstream.getNameAsString())) {
                return downstream.getArguments().isEmpty();
            }
            if (!downstream.getNameAsString().equals("mapping") || downstream.getArguments().size() != 2) {
                return false;
            }
            next = Nodes.unwrap(downstream.getArgument(1));
        }
        return false;
    }
}
