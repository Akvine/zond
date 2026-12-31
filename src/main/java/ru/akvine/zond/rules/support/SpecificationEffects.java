package ru.akvine.zond.rules.support;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.Parameter;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.LambdaExpr;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.MethodReferenceExpr;
import com.github.javaparser.ast.expr.ObjectCreationExpr;

import java.util.List;

/** Порядок применения операций к одному CriteriaQuery и объединение взаимоисключающих реализаций. */
public abstract class SpecificationEffects<T> {
    private static final String SPECIFICATION = "org.springframework.data.jpa.domain.Specification";
    private int remaining = 48;

    public abstract T empty();

    public abstract T unknown();

    public abstract T apply(Node body, Parameter root, Parameter query, InvocationFrame frame);

    public abstract T compose(T first, T second);

    public abstract T alternative(T first, T second);

    public static boolean predicate(MethodDeclaration candidate) {
        return !candidate.isStatic() && candidate.getNameAsString().equals("toPredicate")
                && candidate.getBody().isPresent() && candidate.getParameters().size() == 3
                && LocalTypes.typeName(candidate.getParameter(0).getType()).equals("Root")
                && LocalTypes.typeName(candidate.getParameter(1).getType()).equals("CriteriaQuery")
                && LocalTypes.typeName(candidate.getParameter(2).getType()).equals("CriteriaBuilder");
    }

    public T effect(InvocationFrame.Value value) {
        if (--remaining < 0) {
            return unknown();
        }
        Expression input = value.input();
        if (input.isNullLiteralExpr()) {
            return empty();
        }
        if (input instanceof LambdaExpr lambda && lambda.getParameters().size() == 3) {
            return apply(lambda, lambda.getParameter(0), lambda.getParameter(1), value.frame());
        }
        if (input instanceof ObjectCreationExpr created) {
            List<MethodDeclaration> candidates = created.getAnonymousClassBody()
                    .map(body -> body.stream().filter(MethodDeclaration.class::isInstance)
                            .map(MethodDeclaration.class::cast).toList())
                    .orElseGet(() -> value.frame().graph().classes().resolve(created.getType())
                            .map(owner -> VisibleMethods.of(owner, "toPredicate")).orElse(List.of()));
            List<MethodDeclaration> matching = candidates.stream().filter(SpecificationEffects::predicate).toList();
            if (matching.size() == 1) {
                MethodDeclaration method = matching.getFirst();
                return apply(method, method.getParameter(0), method.getParameter(1), value.frame());
            }
        }
        if (input instanceof MethodReferenceExpr reference) {
            List<MethodDeclaration> targets = MethodReferences.targets(reference, value.frame().graph().classes());
            if (targets.size() == 1 && targets.getFirst().getParameters().size() == 3) {
                MethodDeclaration method = targets.getFirst();
                return apply(method, method.getParameter(0), method.getParameter(1), value.frame());
            }
        }
        if (input instanceof MethodCallExpr call) {
            String name = call.getNameAsString();
            if ((name.equals("and") || name.equals("or")) && call.getArguments().size() == 1 && call.getScope().isPresent()) {
                return compose(effect(value.nested(call.getScope().get())), effect(value.nested(call.getArgument(0))));
            }
            if (Evidence.named(call, "allOf", "anyOf", "where", "not") && LibrarySymbols.on(call, SPECIFICATION)) {
                T current = empty();
                for (Expression argument : call.getArguments()) {
                    Expression item = LocalTypes.initialExpression(argument);
                    if (item instanceof MethodCallExpr list && (name.equals("allOf") || name.equals("anyOf"))
                            && (list.getNameAsString().equals("of") && LibrarySymbols.on(list, "java.util.List")
                            || list.getNameAsString().equals("asList") && LibrarySymbols.on(list, "java.util.Arrays"))) {
                        for (Expression element : list.getArguments()) {
                            current = compose(current, effect(value.nested(element)));
                        }
                    } else {
                        current = compose(current, effect(value.nested(argument)));
                    }
                }
                return current;
            }
        }
        T result = null;
        for (InvocationFrame.Value source : value.sources()) {
            T next = effect(source);
            result = result == null ? next : alternative(result, next);
        }
        return result == null ? unknown() : result;
    }
}
