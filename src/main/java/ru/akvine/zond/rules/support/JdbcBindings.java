package ru.akvine.zond.rules.support;

import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.ObjectCreationExpr;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Значение по имени заменяет предыдущее. Очередность позиционных аргументов сохраняется. */
public record JdbcBindings(Map<String, Expression> named, List<Expression> positional, Expression limit) {
    private static final String PARAMS = "org.springframework.jdbc.core.namedparam.MapSqlParameterSource";

    public static JdbcBindings at(JdbcClientCall command, MethodCallExpr terminal) {
        List<MethodCallExpr> settings = JdbcClientSettings.at(command, terminal);
        if (settings == null || settings.stream().anyMatch(setting -> !Nodes.isInside(setting, terminal)
                && !QueryOptions.dominates(setting, terminal))) {
            return null;
        }
        return from(settings);
    }

    public static JdbcBindings from(List<MethodCallExpr> settings) {
        Map<String, Expression> named = new LinkedHashMap<>();
        List<Expression> positional = new ArrayList<>();
        Expression limit = null;
        for (MethodCallExpr setting : settings.reversed()) {
            List<Expression> arguments = setting.getArguments();
            switch (setting.getNameAsString()) {
                case "withMaxRows" -> {
                    if (arguments.size() != 1) {
                        return null;
                    }
                    limit = setting.getArgument(0);
                }
                case "param" -> {
                    if (arguments.size() == 1) {
                        positional.add(setting.getArgument(0));
                    } else if (arguments.size() != 2 || !put(named, arguments.get(0), arguments.get(1))) {
                        return null;
                    }
                }
                case "params" -> {
                    if (arguments.size() != 1 || !read(named, setting.getArgument(0))) {
                        positional.addAll(arguments);
                    }
                }
                case "paramSource" -> {
                    if (arguments.size() != 1 || !read(named, setting.getArgument(0))) {
                        return null;
                    }
                }
                default -> {
                    return null;
                }
            }
        }
        return new JdbcBindings(Map.copyOf(named), List.copyOf(positional), limit);
    }

    public static boolean put(Map<String, Expression> parameters, Expression key, Expression value) {
        if (ConstantValues.evaluate(key).orElse(null) instanceof String name) {
            parameters.put(name, value);
            return true;
        }
        return false;
    }

    public static boolean read(Map<String, Expression> parameters, Expression bindings) {
        Map<String, Expression> initial = new LinkedHashMap<>();
        Map<String, Expression> changes = new LinkedHashMap<>();
        if (!unpack(initial, changes, bindings)) {
            return false;
        }
        parameters.putAll(initial);
        parameters.putAll(changes);
        return true;
    }

    public static boolean unpack(Map<String, Expression> parameters, Map<String, Expression> changes, Expression bindings) {
        Expression value = Nodes.unwrap(bindings);
        if (value.isNameExpr()) {
            Expression initial = LocalTypes.initialExpression(value);
            if (initial instanceof MethodCallExpr call && immutableMap(call)) {
                value = initial;
            }
        }
        for (int step = 0; step < 32; step++) {
            if (value instanceof ObjectCreationExpr source && source.getAnonymousClassBody().isEmpty()
                    && LibraryTypes.compatible(source.getType(), PARAMS)) {
                if (source.getArguments().isEmpty()) {
                    return true;
                }
                if (source.getArguments().size() == 1) {
                    value = Nodes.unwrap(source.getArgument(0));
                    continue;
                }
                return source.getArguments().size() == 2 && put(parameters, source.getArgument(0), source.getArgument(1));
            }
            if (!(value instanceof MethodCallExpr call)) {
                return false;
            }
            if (immutableMap(call) && call.getArguments().size() % 2 == 0) {
                for (int i = 0; i < call.getArguments().size(); i += 2) {
                    if (!put(parameters, call.getArgument(i), call.getArgument(i + 1))) {
                        return false;
                    }
                }
                return true;
            }
            if (!call.getNameAsString().equals("addValue") || call.getArguments().size() != 2
                    || call.getScope().isEmpty()
                    || !(ConstantValues.evaluate(call.getArgument(0)).orElse(null) instanceof String name)) {
                return false;
            }
            changes.putIfAbsent(name, call.getArgument(1));
            value = Nodes.unwrap(call.getScope().get());
        }
        return false;
    }

    public static boolean immutableMap(MethodCallExpr call) {
        return call.getNameAsString().equals("of") && LibrarySymbols.on(call, "java.util.Map")
                || call.getNameAsString().equals("singletonMap") && LibrarySymbols.on(call, "java.util.Collections");
    }
}
