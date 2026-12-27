package ru.akvine.zond.rules.support.concurrent;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.LambdaExpr;
import com.github.javaparser.ast.expr.MethodCallExpr;
import ru.akvine.zond.rules.support.ConstantValues;
import ru.akvine.zond.rules.support.ElementTypes;
import ru.akvine.zond.rules.support.Evidence;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.Nodes;
import ru.akvine.zond.rules.support.Review;
import ru.akvine.zond.rules.support.TaskInterleavings;

import java.util.List;

/** Выделяет участников anyOf до преобразования коллекции в массив и сопоставляет отмену с этой группой. */
public record FutureRace(MethodCallExpr group, Expression collection, List<Expression> members, boolean mapped) {
    public static FutureRace read(MethodCallExpr group) {
        Expression collection = null;
        if (group.getArguments().size() == 1) {
            Expression value = LocalTypes.initialExpression(group.getArgument(0));
            if (value instanceof MethodCallExpr call && Evidence.named(call, "toArray")) {
                collection = call.getScope().orElse(null);
            }
        }
        List<Expression> members = FutureInputs.arguments(group).orElse(List.of());
        if (members.isEmpty() && collection != null) {
            Expression mapping = mappedTask(collection);
            if (mapping != null) {
                return new FutureRace(group, collection, List.of(mapping), true);
            }
        }
        return new FutureRace(group, collection, members, false);
    }

    private static Expression mappedTask(Expression collection) {
        Expression source = LocalTypes.initialExpression(collection);
        if (!(source instanceof MethodCallExpr end) || !Evidence.named(end, "toList", "collect")) {
            return null;
        }
        Expression previous = end.getScope().map(Nodes::unwrap).orElse(null);
        if (!(previous instanceof MethodCallExpr map) || !Evidence.named(map, "map")
                || map.getArguments().size() != 1 || !(Nodes.unwrap(map.getArgument(0)) instanceof LambdaExpr lambda)) {
            return null;
        }
        Expression stream = map.getScope().map(Nodes::unwrap).orElse(null);
        if (stream instanceof MethodCallExpr start && Evidence.named(start, "stream", "parallelStream")
                && start.getScope().flatMap(ref -> FutureInputs.elements(ref, start)).filter(items -> items.size() < 2).isPresent()) {
            return null;
        }
        return TaskInterleavings.composedStage(lambda).map(Nodes::unwrap).orElse(null);
    }

    public static void inspect(Review scan, Observer observer) {
        scan.calls("anyOf").filter(FutureInputs::factory).forEach(group -> {
            Node scope = Nodes.enclosingCallable(group).orElse(null);
            if (scope == null) {
                return;
            }
            FutureRace race = read(group);
            if (!race.mapped() && race.members().size() < 2) {
                return;
            }
            List<MethodCallExpr> cancels = scope.findAll(MethodCallExpr.class, call -> Evidence.named(call, "cancel")
                    && call.getArguments().size() == 1 && call.getScope().isPresent());
            if (cancels.isEmpty()) {
                return;
            }
            for (MethodCallExpr wait : scope.findAll(MethodCallExpr.class, call -> waited(call, group))) {
                for (MethodCallExpr cancel : cancels) {
                    if (Evidence.before(wait, cancel) && !ConstantValues.isUnreachable(cancel, scope)
                            && !ConstantValues.isUnreachable(wait, scope)) {
                        Expression task = cancel.getScope().orElseThrow();
                        Expression member = race.member(task);
                        if (member != null) {
                            observer.matched(race, wait, cancel, member);
                        }
                    }
                }
            }
        });
    }

    private static boolean waited(MethodCallExpr wait, MethodCallExpr group) {
        if (!Evidence.named(wait, "get", "join") || wait.getScope().isEmpty()) {
            return false;
        }
        Expression current = LocalTypes.initialExpression(wait.getScope().get());
        if (current instanceof MethodCallExpr limit && Evidence.named(limit, "orTimeout", "completeOnTimeout")
                && limit.getScope().isPresent()) {
            current = LocalTypes.initialExpression(limit.getScope().get());
        }
        return current == group;
    }

    private Expression member(Expression task) {
        if (collection != null) {
            Expression iterated = LocalTypes.aliasRoot(task).flatMap(ElementTypes::iteratedBy).orElse(null);
            if (iterated != null && FutureTasks.same(iterated, collection)) {
                return members.stream().filter(value -> FutureTasks.started(value) != null)
                        .findFirst().orElse(members.getFirst());
            }
        }
        return members.stream().filter(member -> FutureTasks.same(member, task)).findFirst().orElse(null);
    }

    @FunctionalInterface
    public interface Observer {
        public void matched(FutureRace race, MethodCallExpr wait, MethodCallExpr cancel, Expression member);
    }
}
