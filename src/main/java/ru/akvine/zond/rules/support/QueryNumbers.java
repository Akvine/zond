package ru.akvine.zond.rules.support;

import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;

import java.util.HashMap;
import java.util.Map;
import java.util.Set;

/** Символьные числовые фрагменты запроса сохраняют ссылку на исходное выражение, включая аргументы формата %d. */
public final class QueryNumbers {
    private static final int CAPACITY = 64;
    private static final Set<String> TYPES = Set.of("byte", "short", "int", "long", "Byte", "Short", "Integer", "Long");
    private final Map<String, Expression> expressions = new HashMap<>();

    public Expression expression(String token) {
        return expressions.get(token);
    }

    public QueryFragments substitute(Expression input) {
        if (input.isLiteralExpr() || input.isObjectCreationExpr() || expressions.size() >= CAPACITY) {
            return null;
        }
        Expression source = input;
        if (input instanceof MethodCallExpr call && call.getArguments().size() == 1
                && (call.getNameAsString().equals("toString") && (JavaApiTypes.staticOwner(call, "java.lang.Integer")
                || JavaApiTypes.staticOwner(call, "java.lang.Long"))
                || call.getNameAsString().equals("valueOf") && JavaApiTypes.staticOwner(call, "java.lang.String"))) {
            source = Nodes.unwrap(call.getArgument(0));
        }
        if (LocalTypes.typeOf(source).filter(TYPES::contains).isEmpty()) {
            return null;
        }
        String placeholder = "__zond_number_" + expressions.size();
        expressions.put(placeholder, source);
        return QueryFragments.text(placeholder);
    }
}
