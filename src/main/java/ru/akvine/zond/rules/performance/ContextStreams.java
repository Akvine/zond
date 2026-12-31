package ru.akvine.zond.rules.performance;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.Parameter;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.NameExpr;
import ru.akvine.zond.rules.support.CallGraph;
import ru.akvine.zond.rules.support.CollectorEquality;
import ru.akvine.zond.rules.support.ConstantValues;
import ru.akvine.zond.rules.support.Evidence;
import ru.akvine.zond.rules.support.IterationBounds;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.QueryProjection;
import ru.akvine.zond.rules.support.StreamDemand;

import java.util.List;
import java.util.Map;
import java.util.Set;

/** Для курсора JPA считаем количество полученных строк до фильтрации и преобразования. */
public final class ContextStreams {
    private static final Set<String> TERMINALS = Set.of("forEach", "forEachOrdered", "collect", "toList", "toArray",
            "count", "reduce", "min", "max", "toSet", "sum", "summaryStatistics", "average", "anyMatch",
            "allMatch", "noneMatch", "findFirst", "findAny");
    private static final Set<String> FILTERS = Set.of("distinct", "filter", "takeWhile", "dropWhile", "flatMap",
            "flatMapToLong", "flatMapToInt", "flatMapToDouble", "mapMulti", "sorted");
    private final CallGraph graph;
    private final ContextRelease release;

    public ContextStreams(CallGraph graph, ContextRelease release) {
        this.graph = graph;
        this.release = release;
    }

    public MethodCallExpr traversal(Expression start) {
        Expression current = start;
        Map<Node, Node> arguments = Map.of();
        boolean same = true;
        boolean mayScanAll = false;
        long skipped = 0;
        for (int step = 0; step < 32; step++) {
            Expression value = use(current);
            if (value == null || !(value.getParentNode().orElse(null) instanceof MethodCallExpr stage)
                    || ConstantValues.isUnreachable(stage, null)) {
                return null;
            }
            if (stage.getScope().orElse(null) != value) {
                List<MethodDeclaration> targets = graph.targetsOf(stage);
                if (targets.size() != 1 || targets.getFirst().getBody().isEmpty()) {
                    return null;
                }
                MethodDeclaration target = targets.getFirst();
                int position = stage.getArguments().indexOf(value);
                if (position < 0 || target.getParameters().size() <= position) {
                    return null;
                }
                Parameter parameter = target.getParameter(position);
                List<NameExpr> uses = target.getBody().get().findAll(NameExpr.class,
                        name -> LocalTypes.findDeclaration(name).orElse(null) == parameter);
                if (uses.size() != 1) {
                    return null;
                }
                arguments = ContextRelease.bind(target, stage, arguments);
                current = uses.getFirst();
                continue;
            }
            String name = stage.getNameAsString();
            if (same && !mayScanAll && stage.getArguments().size() == 1
                    && Evidence.named(stage, "forEach", "forEachOrdered", "peek")
                    && release.consumer(stage.getArgument(0), arguments)) {
                return null;
            }
            if (name.equals("limit") && stage.getArguments().size() == 1) {
                long limit = IterationBounds.nonNegative(stage.getArgument(0));
                if (limit == 0 || !mayScanAll && IterationBounds.isSmallBound(limit)
                        && skipped <= IterationBounds.SMALL_INPUT - limit) {
                    return null;
                }
            }
            if (name.equals("skip") && stage.getArguments().size() == 1) {
                long amount = IterationBounds.nonNegative(stage.getArgument(0));
                if (IterationBounds.isSmallBound(amount)) {
                    skipped += amount;
                } else {
                    mayScanAll = true;
                }
            }
            if (name.equals("map") && stage.getArguments().size() == 1) {
                same &= CollectorEquality.identity(LocalTypes.initialExpression(stage.getArgument(0)));
            }
            if (TERMINALS.contains(name)) {
                if (Evidence.named(stage, "findFirst", "findAny") && !mayScanAll && skipped < IterationBounds.SMALL_INPUT) {
                    return null;
                }
                return stage;
            }
            mayScanAll |= FILTERS.contains(name) && !(same && QueryProjection.nullCheck(stage));
            current = stage;
        }
        return null;
    }

    public static Expression use(Expression input) {
        Expression current = input;
        for (int step = 0; current != null && step < 16; step++) {
            Node parent = current.getParentNode().orElse(null);
            if (parent instanceof VariableDeclarator local) {
                current = StreamDemand.singleRead(local);
            } else if (parent instanceof Expression wrapper && (wrapper.isEnclosedExpr() || wrapper.isCastExpr())) {
                current = wrapper;
            } else {
                return current;
            }
        }
        return null;
    }
}
