package ru.akvine.zond.rules.performance;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.LambdaExpr;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.MethodReferenceExpr;
import com.github.javaparser.ast.expr.NameExpr;
import ru.akvine.zond.rules.support.ConstantValues;
import ru.akvine.zond.rules.support.IterationBounds;
import ru.akvine.zond.rules.support.LibrarySymbols;
import ru.akvine.zond.rules.support.LinearSources;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.Loops;
import ru.akvine.zond.rules.support.MethodReferences;
import ru.akvine.zond.rules.support.Nodes;
import ru.akvine.zond.rules.support.StreamCountTraversal;

import java.util.ArrayDeque;
import java.util.Deque;
import java.util.Set;

/** Где и сколько раз исполняется поиск. Объявление предиката не считается его вызовом. */
public final class MembershipIterations {
    private static final int MAX_USES = 64;
    private static final Set<String> STAGES = Set.of("stream", "parallelStream", "filter", "peek", "sorted",
            "map", "mapToObj", "mapToInt", "mapToLong", "mapToDouble", "distinct", "skip", "limit",
            "dropWhile", "takeWhile", "sequential", "parallel", "unordered", "boxed");
    private final MembershipBounds bounds;

    public MembershipIterations(MembershipBounds bounds) {
        this.bounds = bounds;
    }

    public Node repeated(Node site, Node input) {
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
                if (StreamCountTraversal.countedBySize(call)) {
                    return null;
                }
                if (shortInput(call)) {
                    return LinearSources.repeatedDeclaration(call, input).orElse(null);
                }
            }
        }
        return LinearSources.repeatedDeclaration(site, input).orElse(null);
    }

    public Node callback(Expression function, Node input) {
        Deque<Expression> pending = new ArrayDeque<>();
        pending.add(function);
        int examined = 0;
        while (!pending.isEmpty() && examined++ < MAX_USES) {
            Expression value = pending.removeFirst();
            Node parent = value.getParentNode().orElse(null);
            if (parent instanceof VariableDeclarator local && !ConstantValues.isReassigned(local)) {
                uses(local, pending);
            } else if (parent instanceof MethodCallExpr operation && !ConstantValues.isUnreachable(operation, null)) {
                if (negation(operation, value)) {
                    pending.add(operation);
                    continue;
                }
                if (MethodReferences.callbackOperation(value).isPresent()
                        && !StreamCountTraversal.countedBySize(operation) && Loops.isDeclaredOutside(operation, input)) {
                    if (!shortInput(operation)) {
                        return operation;
                    }
                    Node outer = LinearSources.repeatedDeclaration(operation, input).orElse(null);
                    if (outer != null) {
                        return outer;
                    }
                }
            }
        }
        return null;
    }

    public static void uses(VariableDeclarator local, Deque<Expression> pending) {
        Node scope = Nodes.enclosingCallable(local).orElse(null);
        if (scope == null) {
            return;
        }
        for (NameExpr use : scope.findAll(NameExpr.class, name -> name.getNameAsString().equals(local.getNameAsString()))) {
            if (pending.size() >= MAX_USES) {
                break;
            }
            if (LocalTypes.findDeclaration(use).orElse(null) == local) {
                pending.add(use);
            }
        }
    }

    public static boolean negation(MethodCallExpr operation, Expression argument) {
        return operation.getNameAsString().equals("negate") && operation.getArguments().isEmpty()
                && operation.getScope().orElse(null) == argument
                || operation.getNameAsString().equals("not") && operation.getArguments().size() == 1
                && operation.getArgument(0) == argument && LibrarySymbols.on(operation, "java.util.function.Predicate");
    }

    public boolean shortInput(MethodCallExpr operation) {
        Expression receiver = operation.getScope().map(Nodes::unwrap).orElse(null);
        if (receiver == null) {
            return false;
        }
        if (IterationBounds.isSmallSource(receiver)) {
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
