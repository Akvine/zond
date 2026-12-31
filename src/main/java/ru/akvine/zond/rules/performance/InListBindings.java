package ru.akvine.zond.rules.performance;

import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.rules.support.QueryParameters;
import ru.akvine.zond.rules.support.SqlParameterBinding;
import ru.akvine.zond.rules.support.SqlSources;
import ru.akvine.zond.rules.support.SqlTokens;

import java.util.ArrayList;
import java.util.IdentityHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Связывает параметры IN с фактическим выполнением JPA или Spring JDBC. */
public final class InListBindings {
    private static final int MAX_BINDINGS = 32;

    private InListBindings() {
    }

    public static Map<MethodCallExpr, List<Expression>> executions(SourceFile source) {
        Map<MethodCallExpr, List<Expression>> inputs = new IdentityHashMap<>();
        for (SqlSources.Query sql : SqlSources.javaQueries(source)) {
            if (!(sql.node().flatMap(node -> node.getParentNode()).orElse(null) instanceof MethodCallExpr call)
                    || call.getNameAsString().equals("prepareStatement")) {
                continue;
            }
            for (SqlParameterBinding parameter : parameters(sql.text())) {
                // JDBC заменяет один именованный параметр множеством позиций. Обычный ? остаётся одной позицией.
                if (parameter.key().isEmpty() && SqlSources.jdbc(call)) {
                    continue;
                }
                for (SqlParameterBinding.Use use : parameter.values(call)) {
                    List<Expression> values = inputs.computeIfAbsent(use.execution(), ignored -> new ArrayList<>());
                    if (values.stream().noneMatch(previous -> previous == use.value())) {
                        values.add(use.value());
                    }
                }
            }
        }
        return inputs;
    }

    public static Set<SqlParameterBinding> parameters(String sql) {
        if (sql.indexOf(':') < 0 && sql.indexOf('?') < 0) {
            return Set.of();
        }
        SqlTokens syntax = SqlTokens.parse(sql);
        if (syntax.size() == 0) {
            return Set.of();
        }
        List<QueryParameters.Token> markers = QueryParameters.parse(sql).tokens();
        Set<SqlParameterBinding> parameters = new LinkedHashSet<>();
        int cursor = 0;
        for (int i = 0; i < markers.size() && parameters.size() < MAX_BINDINGS; i++) {
            QueryParameters.Token marker = markers.get(i);
            if (marker.value().equals("?")) {
                continue;
            }
            while (syntax.has(cursor) && syntax.tokens().get(cursor).start() < marker.offset()) {
                cursor++;
            }
            if (syntax.has(cursor) && syntax.tokens().get(cursor).start() == marker.offset()
                    && member(syntax, cursor)) {
                SqlParameterBinding binding = SqlParameterBinding.at(markers, i);
                if (binding != null) {
                    parameters.add(binding);
                }
            }
        }
        return parameters;
    }

    public static boolean member(SqlTokens syntax, int index) {
        if (syntax.is(index - 1, "in")) {
            return true;
        }
        if (!syntax.is(index - 1, "(") && !syntax.is(index - 1, ",")) {
            return false;
        }
        int depth = syntax.depth(index);
        int start = index - 1;
        while (start >= 0 && index - start < 128 && syntax.depth(start) == depth) {
            if (syntax.is(start, "select") || syntax.is(start, "from")) {
                return false;
            }
            start--;
        }
        return syntax.is(start, "(") && syntax.is(start - 1, "in");
    }
}
