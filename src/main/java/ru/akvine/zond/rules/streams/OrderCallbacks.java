package ru.akvine.zond.rules.streams;

import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.LambdaExpr;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.MethodReferenceExpr;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.rules.support.ConstantValues;
import ru.akvine.zond.rules.support.LocalTypes;

import java.util.List;
import java.util.Set;

/** Перестановка меняет результат, если функция запоминает предыдущий элемент или пишет во внешнее состояние. */
public final class OrderCallbacks {
    private static final Set<String> STATE = Set.of("next", "nextInt", "nextLong", "nextDouble", "nextBoolean",
            "nextFloat", "random", "randomUUID", "nanoTime", "currentTimeMillis", "readLine", "readObject");
    private static final Set<String> COMPOSITION = Set.of("and", "or", "negate", "andThen", "compose", "not",
            "comparing", "comparingInt", "comparingLong", "comparingDouble", "reversed", "reverseOrder",
            "thenComparing", "thenComparingLong", "thenComparingInt", "thenComparingDouble", "nullsFirst", "nullsLast");
    private final List<SourceFile> sources;

    public OrderCallbacks(List<SourceFile> sources) {
        this.sources = sources;
    }

    public boolean safe(Expression argument) {
        return safe(argument, 0, new PeekEffects(sources));
    }

    public boolean safe(Expression argument, int depth, PeekEffects effects) {
        if (depth > 8) {
            return false;
        }
        Expression action = LocalTypes.initialExpression(argument);
        if (action instanceof MethodReferenceExpr reference && STATE.contains(reference.getIdentifier())) {
            return false;
        }
        if (action instanceof LambdaExpr lambda && lambda.getBody().findFirst(MethodCallExpr.class,
                call -> STATE.contains(call.getNameAsString())).isPresent()) {
            return false;
        }
        if (action instanceof MethodCallExpr call && COMPOSITION.contains(call.getNameAsString())) {
            if (call.getScope().isPresent() && !safe(call.getScope().get(), depth + 1, effects)) {
                return false;
            }
            for (Expression nested : call.getArguments()) {
                if (!safe(nested, depth + 1, effects)) {
                    return false;
                }
            }
            return true;
        }
        return !action.isObjectCreationExpr() && effects.first(action) == null && !effects.exhausted();
    }

    public static boolean acceptsAll(Expression argument) {
        Expression predicate = LocalTypes.initialExpression(argument);
        return predicate instanceof LambdaExpr lambda && lambda.getExpressionBody()
                .flatMap(ConstantValues::evaluate).filter(Boolean.TRUE::equals).isPresent();
    }
}
