package ru.akvine.zond.rules.support;

import com.github.javaparser.ast.DataKey;
import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/** В шаблоне LIKE неизвестное значение сохраняется как неизвестный фрагмент.
 * За счёт этого начальный знак % или _ можно доказать независимо от динамической части. */
public final class JdbcLikePatterns {
    private static final DataKey<Map<SqlParameterBinding, Optional<Expression>>> BINDINGS = new DataKey<>() {};
    private static final String UNKNOWN = "\uFFFC";

    private JdbcLikePatterns() {
    }

    public static Optional<Expression> leading(Node sql, String masked, int parameter) {
        SqlParameterBinding selector = SqlParameterBinding.identify(masked, parameter);
        if (selector == null || !(sql.getParentNode().orElse(null) instanceof MethodCallExpr call)
                || call.getArguments().isEmpty() || call.getArgument(0) != sql) {
            return Optional.empty();
        }
        synchronized (sql) {
            if (sql.containsData(BINDINGS) && sql.getData(BINDINGS).containsKey(selector)) {
                return sql.getData(BINDINGS).get(selector);
            }
        }
        Optional<Expression> result = selector.values(call).stream().map(SqlParameterBinding.Use::value)
                .filter(JdbcLikePatterns::startsWithWildcard).findFirst();
        synchronized (sql) {
            if (!sql.containsData(BINDINGS)) {
                sql.setData(BINDINGS, new HashMap<>());
            }
            sql.getData(BINDINGS).put(selector, result);
        }
        return result;
    }

    public static boolean startsWithWildcard(Expression expression) {
        Expression current = Nodes.unwrap(expression);
        for (int step = 0; step < 8; step++) {
            current = LocalTypes.initialExpression(current);
            if (!(current instanceof MethodCallExpr call) || call.getScope().isEmpty()
                    || !Evidence.named(call, "toLowerCase", "toUpperCase") || call.getArguments().size() > 1) {
                break;
            }
            current = Nodes.unwrap(call.getScope().get());
        }
        QueryVariants engine = new QueryVariants(ignored -> QueryFragments.text(UNKNOWN));
        QueryFragments fragments = engine.evaluate(current);
        if (!fragments.complete() || fragments.symbolic()) {
            return false;
        }
        List<String> options = fragments.texts();
        return !options.isEmpty() && options.stream().allMatch(text -> text.startsWith("%") || text.startsWith("_"));
    }
}
