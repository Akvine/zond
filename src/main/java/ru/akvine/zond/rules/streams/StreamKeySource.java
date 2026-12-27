package ru.akvine.zond.rules.streams;

import com.github.javaparser.ast.expr.CastExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.LambdaExpr;
import com.github.javaparser.ast.expr.MethodCallExpr;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.MethodCalls;
import ru.akvine.zond.rules.support.Nodes;

import java.util.Optional;
import java.util.Set;

/** Источник непосредственно перед collect. После map и flatMap уникальность исходных ключей не переносится. */
public record StreamKeySource(Expression source, boolean distinct) {
    private static final Set<String> PRESERVING = Set.of("filter", "distinct", "sequential", "parallel", "unordered",
            "limit", "skip", "sorted", "takeWhile", "dropWhile");
    private static final Set<String> SET_TYPES = Set.of("Set", "HashSet", "LinkedHashSet", "ImmutableSet", "EnumSet",
            "CopyOnWriteArraySet", "KeySetView");
    private static final Set<String> MAP_TYPES = Set.of("Map", "HashMap", "LinkedHashMap", "ConcurrentHashMap",
            "ConcurrentMap", "WeakHashMap", "EnumMap", "ImmutableMap");

    public static Optional<StreamKeySource> of(MethodCallExpr collector) {
        if (!(collector.getParentNode().orElse(null) instanceof MethodCallExpr call)
                || !call.getNameAsString().equals("collect") || call.getArguments().size() != 1
                || call.getArgument(0) != collector) {
            return Optional.empty();
        }
        Expression current = call.getScope().map(Nodes::unwrap).orElse(null);
        boolean distinct = false;
        while (current instanceof MethodCallExpr step) {
            String method = step.getNameAsString();
            if ((method.equals("stream") || method.equals("parallelStream")) && step.getArguments().isEmpty()) {
                Expression receiver = step.getScope().map(Nodes::unwrap).orElse(null);
                if (receiver != null) {
                    return Optional.of(new StreamKeySource(receiver, distinct));
                }
            }
            if (!PRESERVING.contains(method)) {
                break;
            }
            distinct |= method.equals("distinct");
            current = step.getScope().map(Nodes::unwrap).orElse(null);
        }
        return distinct && current != null ? Optional.of(new StreamKeySource(current, true)) : Optional.empty();
    }

    public boolean uniqueByConstruction(Expression key) {
        if (identity(key)) {
            return distinct || mapView("keySet") || mapView("entrySet")
                    || LocalTypes.typeOf(source).filter(SET_TYPES::contains).isPresent()
                    || source instanceof MethodCallExpr factory && factory.getNameAsString().equals("of")
                    && MethodCalls.isStaticCallOn(factory, "java.util.Set");
        }
        return mapView("entrySet") && getter(key).filter("getKey"::equals).isPresent();
    }

    private boolean mapView(String operation) {
        if (!(source instanceof MethodCallExpr view) || !operation.equals(view.getNameAsString())
                || !view.getArguments().isEmpty() || view.getScope().isEmpty()) {
            return false;
        }
        Expression map = view.getScope().get();
        return LocalTypes.typeOf(map).filter(MAP_TYPES::contains).isPresent()
                && LocalTypes.findInitializer(map).flatMap(LocalTypes::typeOf)
                .filter("IdentityHashMap"::equals).isEmpty();
    }

    public static boolean identity(Expression key) {
        if (key instanceof MethodCallExpr call && call.getNameAsString().equals("identity")
                && call.getArguments().isEmpty()) {
            return MethodCalls.isStaticCallOn(call, "java.util.function.Function");
        }
        return key instanceof LambdaExpr lambda && lambda.getParameters().size() == 1
                && lambda.getExpressionBody().map(StreamKeySource::reference)
                .filter(body -> parameter(body, lambda)).isPresent();
    }

    public static Optional<String> getter(Expression key) {
        if (key.isMethodReferenceExpr()) {
            return Optional.of(key.asMethodReferenceExpr().getIdentifier());
        }
        if (!(key instanceof LambdaExpr lambda) || lambda.getParameters().size() != 1) {
            return Optional.empty();
        }
        return lambda.getExpressionBody().map(StreamKeySource::reference)
                .filter(Expression::isMethodCallExpr).map(Expression::asMethodCallExpr)
                .filter(body -> body.getArguments().isEmpty()
                        && body.getScope().map(Nodes::unwrap).filter(owner -> parameter(owner, lambda)).isPresent())
                .map(MethodCallExpr::getNameAsString);
    }

    private static Expression reference(Expression expression) {
        Expression body = Nodes.unwrap(expression);
        if (body instanceof CastExpr cast && cast.getType().isReferenceType()) {
            return Nodes.unwrap(cast.getExpression());
        }
        return body;
    }

    private static boolean parameter(Expression body, LambdaExpr lambda) {
        return body.isNameExpr() && body.asNameExpr().getNameAsString().equals(lambda.getParameter(0).getNameAsString());
    }
}
