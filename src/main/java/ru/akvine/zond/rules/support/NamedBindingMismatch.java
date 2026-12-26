package ru.akvine.zond.rules.support;

import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;

import java.util.LinkedHashSet;
import java.util.Optional;
import java.util.Set;

/** Факт отсутствия входного параметра отделён от предположения о похожем имени. */
public record NamedBindingMismatch(String message, boolean certain, String missing, Optional<Expression> similarKey) {
    private static final Set<String> HANDLERS = Set.of("RowMapper", "ResultSetExtractor", "RowCallbackHandler",
            "PreparedStatementCallback");

    public static Optional<NamedBindingMismatch> find(MethodCallExpr call, QueryParameters parameters,
                                                       QueryBindingPath path) {
        Set<String> required = new LinkedHashSet<>();
        for (QueryParameters.Token token : parameters.tokens()) {
            if (token.value().startsWith(":")) {
                required.add(token.value());
            }
        }
        if (required.isEmpty()) {
            return Optional.empty();
        }
        boolean callback = callbackOnly(call);
        NamedParameterKeys supplied = new NamedParameterKeys(path);
        if (!callback && call.getArguments().size() > 1) {
            supplied = NamedParameterKeys.inspect(call.getArgument(1), path).orElse(null);
            if (supplied == null) {
                return Optional.empty();
            }
        }
        Set<String> missing = new LinkedHashSet<>(required);
        missing.removeIf(supplied::supplies);
        if (missing.isEmpty()) {
            return Optional.empty();
        }
        String names = String.join(", ", missing);
        Optional<String> similar = missing.size() == 1 && supplied.explicit()
                ? ParameterSpelling.similar(names, required, supplied.names()) : Optional.empty();
        String message = "В NamedParameterJdbcTemplate не переданы параметры запроса " + names + ". ";
        if (callback) {
            message += "В эту перегрузку передан обработчик без источника значений";
        } else if (similar.isPresent()) {
            message += "Передан похожий ключ '" + similar.get().substring(1)
                    + "'. Проверьте написание имени в SQL и при привязке";
        } else {
            message += "Проверьте имена ключей";
        }
        boolean certain = supplied.explicit() && supplied.knownSource() && fixedStatement(call, path);
        return Optional.of(new NamedBindingMismatch(message, certain, names, similar.flatMap(supplied::writtenKey)));
    }

    private static boolean fixedStatement(MethodCallExpr call, QueryBindingPath path) {
        if (path.variant().positive() != 0 || path.variant().negative() != 0) {
            return false;
        }
        Expression scope = call.getScope().orElse(null);
        return scope != null && JdbcBatches.explicitNamedContract(scope)
                && new QueryConstants().resolve(call.getArgument(0)).filter(path.variant().text()::equals).isPresent();
    }

    private static boolean callbackOnly(MethodCallExpr call) {
        if (call.getArguments().size() != 2 || !(call.getNameAsString().equals("query")
                || call.getNameAsString().equals("execute"))) {
            return false;
        }
        Expression value = Nodes.unwrap(call.getArgument(1));
        return value.isLambdaExpr() || value.isMethodReferenceExpr() || LocalTypes.typeOf(value).filter(HANDLERS::contains)
                .filter(name -> JdbcReceivers.contract(value, name, "org.springframework.jdbc.core." + name)).isPresent();
    }
}
