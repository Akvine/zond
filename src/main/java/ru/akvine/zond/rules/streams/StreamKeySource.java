package ru.akvine.zond.rules.streams;

import com.github.javaparser.ast.expr.CastExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.LambdaExpr;
import com.github.javaparser.ast.expr.MethodCallExpr;
import ru.akvine.zond.rules.support.CollectorEquality;
import ru.akvine.zond.rules.support.Nodes;

import java.util.Optional;
import java.util.Set;

/** Источник непосредственно перед collect. После map и flatMap уникальность исходных ключей не переносится. */
public final class StreamKeySource {
    private static final Set<String> PRESERVING = Set.of("filter", "distinct", "sequential", "parallel", "unordered",
            "limit", "skip", "sorted", "takeWhile", "dropWhile");

    private StreamKeySource() {
    }

    public static Optional<Expression> of(MethodCallExpr collector) {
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
                    return Optional.of(receiver);
                }
            }
            if (!PRESERVING.contains(method)) {
                break;
            }
            distinct |= method.equals("distinct");
            current = step.getScope().map(Nodes::unwrap).orElse(null);
        }
        return distinct && current != null ? Optional.of(current) : Optional.empty();
    }

    public static boolean identity(Expression key) {
        return CollectorEquality.identity(key);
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
