package ru.akvine.zond.rules.logical;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.Parameter;
import com.github.javaparser.ast.expr.MethodCallExpr;
import ru.akvine.zond.rules.support.ArgumentFacts;
import ru.akvine.zond.rules.support.CriteriaPurpose;
import ru.akvine.zond.rules.support.InvocationFrame;
import ru.akvine.zond.rules.support.Nodes;
import ru.akvine.zond.rules.support.SpecificationEffects;

/** Каждая Specification меняет тот же CriteriaQuery. Ветка для COUNT не задаёт порядок выдачи сущностей. */
public final class SpecificationOrder extends SpecificationEffects<SpecificationOrder.Effect> {
    public enum Effect {
        SAME, ORDERED, CLEARED, UNKNOWN;

        public Effect followedBy(Effect next) {
            return next == SAME ? this : next;
        }
    }

    public static boolean sorted(MethodCallExpr query, InvocationFrame frame) {
        return query.getNameAsString().equals("findAll") && query.getArguments().size() == 2
                && new SpecificationOrder().effect(frame.at(query.getArgument(0))) == Effect.ORDERED;
    }

    @Override
    public Effect empty() {
        return Effect.SAME;
    }

    @Override
    public Effect unknown() {
        return Effect.UNKNOWN;
    }

    @Override
    public Effect compose(Effect first, Effect second) {
        return first.followedBy(second);
    }

    @Override
    public Effect alternative(Effect first, Effect second) {
        return first == second ? first : Effect.UNKNOWN;
    }

    @Override
    public Effect apply(Node body, Parameter root, Parameter query, InvocationFrame frame) {
        ArgumentFacts selection = CriteriaPurpose.SELECT.facts(body, query, "", frame);
        Effect effect = Effect.SAME;
        for (MethodCallExpr call : body.findAll(MethodCallExpr.class)) {
            if (!call.getNameAsString().equals("orderBy") || !CriteriaPurpose.onQuery(call, query)
                    || Nodes.isInNestedScope(call, body) || !selection.reachable(call, body)) {
                continue;
            }
            if (CriteriaPurpose.conditional(call, body, selection)) {
                effect = Effect.UNKNOWN;
            } else {
                effect = call.getArguments().isEmpty() || call.getArguments().size() == 1
                        && PageOrder.emptyList(call.getArgument(0)) ? Effect.CLEARED : Effect.ORDERED;
            }
        }
        return effect;
    }
}
