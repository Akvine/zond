package ru.akvine.zond.rules.support.iteration;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.expr.BinaryExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import ru.akvine.zond.rules.support.Guards;
import ru.akvine.zond.rules.support.Nodes;

import java.util.function.Predicate;

/** Доказательство относится к текущей позиции. Любое продвижение после проверки делает её устаревшей. */
public final class IterationGuards {
    private IterationGuards() {
    }

    public static boolean available(IterationCursor cursor, MethodCallExpr use, Node movement,
                                    Node collectionWrite, boolean first) {
        boolean backwards = use.getNameAsString().equals("previous");
        String check = backwards ? "hasPrevious" : cursor.enumeration() ? "hasMoreElements" : "hasNext";
        IterationView view = cursor.view();
        if (first && view != null && IterationProofs.filled(view, collectionWrite, use)) {
            return true;
        }
        return Guards.guardedByBranch(use, (condition, outcome) -> {
            if (movement != null && !earlier(movement, condition)) {
                return false;
            }
            if (outcome && condition instanceof MethodCallExpr call && call.getNameAsString().equals(check)
                    && call.getArguments().isEmpty() && call.getScope().isPresent()) {
                Expression tested = call.getScope().get();
                if (cursor.same(tested)) {
                    return true;
                }
                if (!backwards && first && sameFreshStart(cursor, tested)
                        && (collectionWrite == null || earlier(collectionWrite, condition))) {
                    return true;
                }
            }
            if (!first || view == null || collectionWrite != null && !earlier(collectionWrite, condition)
                    || !view.origin().unchanged(condition, use)) {
                return false;
            }
            return nonEmpty(condition, outcome, value -> view.same(IterationView.of(value))
                    || IterationProofs.derived(view, value, collectionWrite))
                    || condition instanceof MethodCallExpr call && IterationProofs.predicate(view, call, outcome);
        });
    }

    public static boolean sameFreshStart(IterationCursor cursor, Expression checked) {
        if (cursor.view() == null || !(Nodes.unwrap(checked) instanceof MethodCallExpr)) {
            return false;
        }
        IterationCursor tested = IterationCursor.find(checked);
        return tested != null && tested.view() != null && tested.view().same(cursor.view())
                && Integer.valueOf(0).equals(tested.start());
    }

    public static boolean nonEmpty(Expression condition, boolean outcome, Predicate<Expression> matches) {
        if (condition instanceof MethodCallExpr test) {
            String name = test.getNameAsString();
            if (!(outcome ? name.equals("isNotEmpty") : name.equals("isEmpty"))) {
                return false;
            }
            if (test.getArguments().isEmpty() && test.getScope().isPresent()) {
                return matches.test(test.getScope().get());
            }
            return test.getArguments().size() == 1 && matches.test(test.getArgument(0));
        }
        if (condition instanceof BinaryExpr relation) {
            return size(matches, relation.getLeft(), relation.getRight(), relation.getOperator(), outcome, false)
                    || size(matches, relation.getRight(), relation.getLeft(), relation.getOperator(), outcome, true);
        }
        return false;
    }

    /** Проверяем, может ли нулевой размер попасть в ветку, в том числе для 0 < xs.size(). */
    private static boolean size(Predicate<Expression> matches, Expression count, Expression other,
                                BinaryExpr.Operator operator, boolean outcome, boolean reversed) {
        if (!(Nodes.unwrap(count) instanceof MethodCallExpr call) || !call.getNameAsString().equals("size")
                || !call.getArguments().isEmpty() || call.getScope().isEmpty()
                || !matches.test(call.getScope().get())) {
            return false;
        }
        Integer compared = IterationView.number(other);
        if (compared == null) {
            return false;
        }
        int left = reversed ? compared : 0;
        int right = reversed ? 0 : compared;
        return switch (operator) {
            case EQUALS -> (left == right) != outcome;
            case NOT_EQUALS -> (left != right) != outcome;
            case LESS -> (left < right) != outcome;
            case LESS_EQUALS -> (left <= right) != outcome;
            case GREATER -> (left > right) != outcome;
            case GREATER_EQUALS -> (left >= right) != outcome;
            default -> false;
        };
    }

    public static boolean earlier(Node first, Node second) {
        return first.getEnd().isPresent() && second.getBegin().isPresent()
                && first.getEnd().get().isBefore(second.getBegin().get());
    }
}
