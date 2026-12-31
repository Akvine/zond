package ru.akvine.zond.rules.performance;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.LambdaExpr;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.MethodReferenceExpr;
import ru.akvine.zond.rules.support.DataCallbacks;
import ru.akvine.zond.rules.support.DataTraversal;
import ru.akvine.zond.rules.support.GuardedSize;
import ru.akvine.zond.rules.support.IterationBounds;
import ru.akvine.zond.rules.support.IterationUse;
import ru.akvine.zond.rules.support.LinearSources;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.Loops;
import ru.akvine.zond.rules.support.Nodes;
import ru.akvine.zond.rules.support.StreamDemand;

import java.util.Set;

/** Где и сколько раз исполняется поиск. Объявление предиката не считается его вызовом. */
public final class MembershipIterations {
    private static final Set<String> STAGES = Set.of("stream", "parallelStream", "filter", "peek", "sorted",
            "map", "mapToObj", "mapToInt", "mapToLong", "mapToDouble", "distinct", "skip", "limit",
            "dropWhile", "takeWhile", "sequential", "parallel", "unordered", "boxed");
    private final MembershipBounds bounds;
    private final int targetJava;

    public MembershipIterations(MembershipBounds bounds, int targetJava) {
        this.bounds = bounds;
        this.targetJava = targetJava;
    }

    public Node repeated(Node site, Node input) {
        if (!StreamDemand.mayRepeat(site, targetJava) || GuardedSize.small(input, site)) {
            return null;
        }
        if (site instanceof MethodReferenceExpr reference) {
            return callback(reference, input);
        }
        LambdaExpr lambda = site.findAncestor(LambdaExpr.class).orElse(null);
        if (lambda != null) {
            Node loop = Loops.enclosingIteration(site).orElse(null);
            if (loop == null || loop != lambda && Nodes.isInside(lambda, loop)) {
                return callback(lambda, input);
            }
            if (loop == lambda && lambda.getParentNode().orElse(null) instanceof MethodCallExpr call) {
                if (DataCallbacks.collector(call)) {
                    return callback(lambda, input);
                }
                if (call.getScope().isPresent() && shortInput(call, call.getScope().orElseThrow())) {
                    return LinearSources.repeatedDeclaration(call, input).orElse(null);
                }
            }
        }
        return IterationUse.small(site) ? null : LinearSources.repeatedDeclaration(site, input).orElse(null);
    }

    public Node callback(Expression function, Node input) {
        for (DataTraversal traversal : DataCallbacks.executions(function, targetJava)) {
            MethodCallExpr call = traversal.operation();
            if (!Loops.isDeclaredOutside(call, input) || GuardedSize.small(input, call)
                    || MemoizedTraversal.bounded(function, call)) {
                continue;
            }
            if (!traversal.small() && !shortInput(call, traversal.input())
                    && StreamDemand.at(call, targetJava).reason() != StreamDemand.Reason.FIRST_ELEMENT) {
                return call;
            }
            Node outer = LinearSources.repeatedDeclaration(call, input).orElse(null);
            if (outer != null) {
                return outer;
            }
        }
        return null;
    }

    public boolean shortInput(MethodCallExpr operation, Expression input) {
        Expression receiver = Nodes.unwrap(input);
        if (IterationBounds.isSmallSource(receiver) || GuardedSize.smallSource(receiver, operation)) {
            return true;
        }
        for (int step = 0; step < 12 && receiver instanceof MethodCallExpr stage
                && STAGES.contains(stage.getNameAsString()) && stage.getScope().isPresent(); step++) {
            receiver = Nodes.unwrap(stage.getScope().orElseThrow());
        }
        if (receiver instanceof MethodCallExpr slice && slice.getNameAsString().equals("subList")
                && slice.getArguments().size() == 2 && slice.getScope().filter(LinearSources::isList).isPresent()) {
            return MembershipBounds.shortSlice(slice);
        }
        VariableDeclarator local = LocalTypes.stableLocal(receiver).orElse(null);
        return local != null && local.getInitializer()
                .filter(initial -> bounds.smallCopy(local, initial, operation)).isPresent();
    }
}
