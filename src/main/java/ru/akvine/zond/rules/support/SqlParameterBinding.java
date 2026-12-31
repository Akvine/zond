package ru.akvine.zond.rules.support;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.LambdaExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.NameExpr;
import com.github.javaparser.ast.expr.ObjectCreationExpr;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Связывает позицию SQL-параметра с его значением в каждой точке исполнения запроса. */
public record SqlParameterBinding(String key, int index, int count) {
    private static final Set<String> MUTABLE = Set.of("MapSqlParameterSource", "HashMap", "LinkedHashMap", "TreeMap");
    private static final Set<String> STATEMENTS = Set.of("prepareStatement", "createQuery", "createNativeQuery",
            "createSelectionQuery", "createSQLQuery", "createMutationQuery", "createNativeMutationQuery");

    public static SqlParameterBinding identify(String masked, int parameter) {
        List<QueryParameters.Token> tokens = QueryParameters.fromMasked(masked).tokens();
        for (int i = 0; i < tokens.size(); i++) {
            if (tokens.get(i).offset() == parameter) {
                return at(tokens, i);
            }
        }
        return null;
    }

    public static SqlParameterBinding at(List<QueryParameters.Token> tokens, int index) {
        String marker = tokens.get(index).value();
        if (marker.startsWith(":")) {
            return new SqlParameterBinding(marker.substring(1), -1, tokens.size());
        }
        if (marker.equals("?")) {
            return new SqlParameterBinding("", index, tokens.size());
        }
        if (marker.length() <= 7) {
            int number = Integer.parseInt(marker.substring(1));
            if (number > 0) {
                return new SqlParameterBinding("", number - 1, tokens.size());
            }
        }
        return null;
    }

    public record Use(Expression value, MethodCallExpr execution) {
    }

    public List<Use> values(MethodCallExpr query) {
        if (STATEMENTS.contains(query.getNameAsString())) {
            return new SqlStatementValues(query, this).values();
        }
        if (!SqlSources.jdbc(query)) {
            return List.of();
        }
        if (query.getNameAsString().equals("sql")) {
            return client(query);
        }
        if (query.getArguments().size() < 2) {
            return List.of();
        }
        Expression value = key.isEmpty() ? positional(query) : named(query, query.getArgument(1));
        return value == null ? List.of() : List.of(new Use(value, query));
    }

    public Expression positional(MethodCallExpr query) {
        List<Expression> args = query.getArguments();
        LambdaExpr setter = JdbcTemplateBindings.setter(query).orElse(null);
        if (setter != null) {
            return new SqlStatementValues(query, this).setter(setter);
        }
        int start = 1;
        Expression first = Nodes.unwrap(args.get(start));
        if (first.isClassExpr() || JdbcTemplateBindings.callback(first)
                || JdbcTemplateBindings.type(first).equals("Class")) {
            start++;
        }
        if (start >= args.size()) {
            return null;
        }
        Expression input = LocalTypes.initialExpression(args.get(start));
        if (SqlParameterArray.array(input)) {
            return SqlParameterArray.element(input, this, query);
        }
        if (start == 1 && args.size() == count + 2 && Evidence.named(query, "query", "queryForObject", "queryForStream")) {
            start++;
        }
        return selected(args.subList(start, args.size()));
    }

    public Expression selected(List<Expression> arguments) {
        return index >= 0 && arguments.size() == count && index < arguments.size() ? arguments.get(index) : null;
    }

    public List<Use> client(MethodCallExpr query) {
        Node root = Nodes.enclosingCallable(query).orElse(null);
        if (root == null) {
            return List.of();
        }
        List<Use> uses = new ArrayList<>();
        for (MethodCallExpr call : root.findAll(MethodCallExpr.class)) {
            if (call.getEnd().isEmpty() || query.getEnd().isEmpty() || call.getEnd().get().isBefore(query.getEnd().get())
                    || !JdbcClientCall.result(call.getNameAsString()) && !Evidence.named(call, "query", "update")) {
                continue;
            }
            JdbcClientCall statement = JdbcClientCall.of(call);
            if (statement == null || statement.sql() != query) {
                continue;
            }
            Expression argument = parameter(statement, call);
            if (argument != null) {
                uses.add(new Use(argument, call));
            }
        }
        return uses;
    }

    public Expression parameter(JdbcClientCall statement, MethodCallExpr call) {
        List<MethodCallExpr> settings = JdbcClientSettings.at(statement, call);
        if (settings == null || settings.stream().anyMatch(step -> !Nodes.isInside(step, call)
                && !QueryOptions.dominates(step, call))) {
            return null;
        }
        List<MethodCallExpr> parameters = settings.stream()
                .filter(step -> step.getNameAsString().startsWith("param")).toList();
        if (parameters.size() == 1) {
            MethodCallExpr step = parameters.getFirst();
            List<Expression> args = step.getArguments();
            if (args.size() == 1 && Evidence.named(step, "params", "paramSource")) {
                if (!key.isEmpty()) {
                    return named(step, args.getFirst());
                }
                Expression source = LocalTypes.initialExpression(args.getFirst());
                if (SqlParameterArray.array(source)) {
                    return SqlParameterArray.element(source, this, step);
                }
                if (source instanceof MethodCallExpr list && (list.getNameAsString().equals("of")
                        && LibrarySymbols.on(list, "java.util.List") || list.getNameAsString().equals("asList")
                        && LibrarySymbols.on(list, "java.util.Arrays"))) {
                    return selected(list.getArguments());
                }
            }
        }
        JdbcBindings bindings = JdbcBindings.from(settings);
        if (bindings != null) {
            return key.isEmpty() ? selected(bindings.positional()) : bindings.named().get(key);
        }
        for (MethodCallExpr step : parameters) {
            if (!step.getNameAsString().equals("param") || step.getArguments().size() < 2) {
                return null;
            }
            Boolean matches = new SqlStatementValues(statement.sql(), this).matches(step.getArgument(0));
            if (matches == null) {
                return null;
            }
            if (matches) {
                return step.getArgument(1);
            }
        }
        return null;
    }

    public Expression named(MethodCallExpr query, Expression parameter) {
        Expression source = LocalTypes.initialExpression(parameter);
        if (parameter == source && source instanceof ObjectCreationExpr copy && copy.getArguments().size() == 1
                && copy.getArgument(0) instanceof NameExpr name && MUTABLE.contains(copy.getType().getNameAsString())) {
            return named(query, name);
        }
        Map<String, Expression> initial = new HashMap<>();
        boolean known = JdbcBindings.read(initial, source);
        if (!(parameter instanceof NameExpr) || source instanceof MethodCallExpr call && JdbcBindings.immutableMap(call)) {
            return known ? initial.get(key) : null;
        }
        if (!known && (!(source instanceof ObjectCreationExpr object) || !MUTABLE.contains(object.getType().getNameAsString())
                || !object.getArguments().isEmpty() || object.getAnonymousClassBody().isPresent())) {
            return null;
        }
        Node scope = Nodes.enclosingCallable(query).orElse(null);
        if (scope == null || query.getBegin().isEmpty()) {
            return null;
        }
        Expression selected = initial.get(key);
        for (NameExpr use : scope.findAll(NameExpr.class)) {
            if (use.getBegin().isEmpty() || !use.getBegin().get().isBefore(query.getBegin().get())
                    || LocalTypes.initialExpression(use) != source || Branches.areExclusive(use, query)) {
                continue;
            }
            Node parent = use.getParentNode().orElse(null);
            if (parent instanceof VariableDeclarator alias && !ConstantValues.isReassigned(alias)) {
                continue;
            }
            if (!(parent instanceof MethodCallExpr put)) {
                return null;
            }
            if (put.getArguments().size() > 1 && put.getArgument(1) == use && SqlSources.jdbc(put)) {
                continue;
            }
            if (put.getScope().orElse(null) == use && put.getNameAsString().equals("clear")
                    && QueryOptions.dominates(put, query)) {
                selected = null;
                continue;
            }
            if (put.getScope().orElse(null) != use || !Evidence.named(put, "put", "addValue")
                    || put.getArguments().size() < 2 || !(ConstantValues.evaluate(put.getArgument(0)).orElse(null)
                    instanceof String property) || Nodes.isInNestedScope(put, scope)) {
                return null;
            }
            if (key.equals(property)) {
                if (selected != null && !QueryOptions.dominates(put, query)) {
                    return null;
                }
                selected = put.getArgument(1);
            }
        }
        return selected;
    }
}
