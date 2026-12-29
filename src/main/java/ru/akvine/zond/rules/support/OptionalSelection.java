package ru.akvine.zond.rules.support;

import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.LambdaExpr;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.MethodReferenceExpr;
import com.github.javaparser.ast.expr.NameExpr;

import java.util.Set;

/** Доказательства для каждого элемента потока, общие для лямбд и ссылок вида Optional::get. */
public final class OptionalSelection {
    private static final Set<String> SAME_ELEMENTS = Set.of("stream", "parallelStream", "filter", "peek", "sorted",
            "distinct", "limit", "skip", "takeWhile", "dropWhile", "parallel", "sequential", "unordered", "toList");
    private static final Set<String> TERMINALS = Set.of("toList", "toArray", "collect", "findFirst", "findAny", "min",
            "max", "sum", "reduce", "average", "summaryStatistics", "forEach", "forEachOrdered", "anyMatch",
            "noneMatch", "allMatch", "removeIf", "replaceAll");
    private static final Set<String> DERIVED = Set.of("map", "flatMap", "filter");
    private static final Set<String> OPTIONALS = Set.of("Optional", "OptionalInt", "OptionalLong", "OptionalDouble");
    private static final int LIMIT = 24;

    private OptionalSelection() {
    }

    public static boolean unchecked(MethodReferenceExpr reference, OptionalPresence presence) {
        String type = switch (reference.getIdentifier()) {
            case "get" -> "Optional";
            case "getAsInt" -> "OptionalInt";
            case "getAsLong" -> "OptionalLong";
            case "getAsDouble" -> "OptionalDouble";
            default -> "";
        };
        if (type.isEmpty() || !referenceTo(reference, type)) {
            return false;
        }
        MethodCallExpr operation = MethodReferences.elementOperation(reference).orElse(null);
        return operation != null && operation.getScope().isPresent() && consumed(operation)
                && !OptionalFailures.handled(reference)
                && !allPresent(operation.getScope().get(), "", presence);
    }

    public static boolean referenceTo(MethodReferenceExpr reference, String type) {
        Expression scope = reference.getScope();
        String owner = "java.util." + type;
        if (scope.isTypeExpr() && scope.asTypeExpr().getType().isClassOrInterfaceType()) {
            return LibraryTypes.isType(scope.asTypeExpr().getType(), owner)
                    || scope.asTypeExpr().getType().asClassOrInterfaceType().getNameWithScope().equals(type)
                    && LibraryTypes.compatible(scope, type, owner);
        }
        return OptionalTransform.owner(reference, owner);
    }

    public static boolean consumed(MethodCallExpr operation) {
        if (TERMINALS.contains(operation.getNameAsString())) {
            return true;
        }
        for (MethodCallExpr step : StreamChains.callsAfter(operation)) {
            if (zeroLimit(step)) {
                return false;
            }
            if (TERMINALS.contains(step.getNameAsString())) {
                return true;
            }
        }
        return false;
    }

    public static boolean zeroLimit(MethodCallExpr step) {
        return step.getNameAsString().equals("limit") && step.getArguments().size() == 1
                && Long.valueOf(0).equals(ConstantOperations.number(step.getArgument(0)));
    }

    public static boolean selected(Expression scope, OptionalPresence presence) {
        Expression receiver = scope;
        while (receiver instanceof MethodCallExpr getter && getter.getArguments().isEmpty()
                && getter.getScope().isPresent()) {
            receiver = Nodes.unwrap(getter.getScope().get());
        }
        if (!(receiver instanceof NameExpr name)) {
            return false;
        }
        String suffix = scope.toString().substring(name.toString().length());
        return LocalTypes.findDeclaration(receiver).flatMap(ElementTypes::iteratedBy)
                .filter(pipeline -> allPresent(pipeline, suffix, presence)).isPresent();
    }

    public static boolean allPresent(Expression pipeline, String suffix, OptionalPresence presence) {
        Expression current = pipeline;
        for (int step = 0; step < LIMIT; step++) {
            if (!(LocalTypes.initialExpression(current) instanceof MethodCallExpr call)) {
                return false;
            }
            String name = call.getNameAsString();
            if ((name.equals("filter") || name.equals("takeWhile")) && call.getArguments().size() == 1
                    && presenceFilter(call.getArgument(0), suffix) || zeroLimit(call)) {
                return true;
            }
            if (suffix.isEmpty() && name.equals("map") && call.getArguments().size() == 1) {
                return mapped(call.getArgument(0), presence);
            }
            if (suffix.isEmpty() && name.equals("of") && (LibrarySymbols.qualified(call, "java.util.List")
                    || LibrarySymbols.qualified(call, "java.util.stream.Stream"))) {
                return call.getArguments().stream().allMatch(presence::alwaysPresent);
            }
            if (name.equals("empty") && LibrarySymbols.qualified(call, "java.util.stream.Stream")) {
                return true;
            }
            if (!SAME_ELEMENTS.contains(name) || call.getScope().isEmpty()) {
                return false;
            }
            current = Nodes.unwrap(call.getScope().get());
        }
        return false;
    }

    public static boolean mapped(Expression mapper, OptionalPresence presence) {
        if (mapper instanceof MethodReferenceExpr reference && reference.getIdentifier().equals("of")) {
            return OPTIONALS.stream().anyMatch(owner -> referenceTo(reference, owner));
        }
        if (mapper instanceof LambdaExpr lambda) {
            Expression result = OptionalTransform.result(lambda);
            return result != null && presence.alwaysPresent(result);
        }
        return false;
    }

    public static boolean presenceFilter(Expression condition, String suffix) {
        if (condition instanceof MethodReferenceExpr reference) {
            return suffix.isEmpty() && reference.getIdentifier().equals("isPresent")
                    && OPTIONALS.stream().anyMatch(owner -> referenceTo(reference, owner));
        }
        if (!(condition instanceof LambdaExpr lambda) || lambda.getParameters().size() != 1
                || ConstantValues.isReassigned(lambda.getParameter(0))) {
            return false;
        }
        String expected = lambda.getParameter(0).getNameAsString() + suffix;
        Expression result = OptionalTransform.result(lambda);
        return result != null && Guards.implies(result, true, (check, truth) -> proves(check, truth, expected));
    }

    public static boolean proves(Expression check, boolean truth, String expected) {
        Expression tested = OptionalPresence.checked(check, truth);
        while (tested instanceof MethodCallExpr step && DERIVED.contains(step.getNameAsString())
                && step.getScope().isPresent()) {
            tested = Nodes.unwrap(step.getScope().get());
        }
        return tested != null && expected.equals(tested.toString());
    }
}
