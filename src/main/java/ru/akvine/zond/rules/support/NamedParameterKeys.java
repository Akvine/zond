package ru.akvine.zond.rules.support;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.NameExpr;
import com.github.javaparser.ast.expr.ObjectCreationExpr;
import com.github.javaparser.ast.stmt.BlockStmt;
import com.github.javaparser.ast.stmt.ExpressionStmt;

import java.util.HashSet;
import java.util.Optional;
import java.util.Set;

/** Все возможные ключи Map или MapSqlParameterSource до передачи в NamedParameterJdbcTemplate. */
public final class NamedParameterKeys {
    private static final Set<String> EMPTY_MAP_TYPES = Set.of("HashMap", "LinkedHashMap", "TreeMap");
    private final Set<String> names = new HashSet<>();
    private final QueryBindingPath path;

    public NamedParameterKeys(QueryBindingPath path) {
        this.path = path;
    }

    public static Optional<Set<String>> of(Expression argument, QueryBindingPath reachable) {
        NamedParameterKeys keys = new NamedParameterKeys(reachable);
        Expression value = Nodes.unwrap(argument);
        boolean known = value instanceof NameExpr name ? keys.local(name) : keys.initial(value, 0);
        return known ? Optional.of(keys.names) : Optional.empty();
    }

    public boolean local(NameExpr usage) {
        VariableDeclarator variable = LocalTypes.stableLocal(usage).orElse(null);
        if (variable == null || variable.getInitializer().isEmpty() || !initial(variable.getInitializer().get(), 0)) {
            return false;
        }
        Node enclosing = variable.getParentNode().flatMap(Node::getParentNode).flatMap(Node::getParentNode)
                .orElse(null);
        if (!(enclosing instanceof BlockStmt block)) {
            return false;
        }
        for (NameExpr use : block.findAll(NameExpr.class, name -> name.getNameAsString().equals(usage.getNameAsString()))) {
            if (use == usage) {
                return true;
            }
            if (LocalTypes.findDeclaration(use).orElse(null) != variable || !path.test(use)) {
                continue;
            }
            // При передаче во вспомогательный метод или присваивании другому имени ключи могут измениться.
            if (Nodes.isInNestedScope(use, block) || !mutations(use)) {
                return false;
            }
        }
        return false;
    }

    public boolean mutations(NameExpr use) {
        Expression current = use;
        while (current.getParentNode().orElse(null) instanceof MethodCallExpr call
                && call.getScope().orElse(null) == current) {
            if (!add(call, 0)) {
                return false;
            }
            current = call;
        }
        return current != use && current.getParentNode().orElse(null) instanceof ExpressionStmt;
    }

    public boolean initial(Expression value, int depth) {
        if (depth > 32) {
            return false;
        }
        Expression source = Nodes.unwrap(value);
        if (source instanceof ObjectCreationExpr object && object.getAnonymousClassBody().isEmpty()) {
            String type = object.getType().getNameAsString();
            if (EMPTY_MAP_TYPES.contains(type)) {
                return object.getArguments().isEmpty();
            }
            if ("BeanPropertySqlParameterSource".equals(type) && object.getArguments().size() == 1) {
                Optional<BeanProperties> properties = BeanProperties.of(object.getArgument(0));
                if (properties.isEmpty()) {
                    return false;
                }
                properties.get().readable().keySet().forEach(name -> names.add(":" + name));
                return true;
            }
            if ("MapSqlParameterSource".equals(type)) {
                return switch (object.getArguments().size()) {
                    case 0 -> true;
                    case 1 -> initial(object.getArgument(0), depth + 1);
                    case 2 -> key(object.getArgument(0));
                    default -> false;
                };
            }
        }
        if (!(source instanceof MethodCallExpr call) || call.getScope().isEmpty()) {
            return false;
        }
        Expression scope = call.getScope().get();
        String method = call.getNameAsString();
        if ("of".equals(method) && staticOwner(scope, "Map") && call.getArguments().size() % 2 == 0) {
            for (int i = 0; i < call.getArguments().size(); i += 2) {
                if (!key(call.getArgument(i))) {
                    return false;
                }
            }
            return true;
        }
        if ("ofEntries".equals(method) && staticOwner(scope, "Map")) {
            for (Expression argument : call.getArguments()) {
                if (!(Nodes.unwrap(argument) instanceof MethodCallExpr entry)
                        || !"entry".equals(entry.getNameAsString()) || entry.getArguments().size() != 2
                        || entry.getScope().filter(owner -> staticOwner(owner, "Map")).isEmpty()
                        || !key(entry.getArgument(0))) {
                    return false;
                }
            }
            return true;
        }
        if ("singletonMap".equals(method) && staticOwner(scope, "Collections")) {
            return call.getArguments().size() == 2 && key(call.getArgument(0));
        }
        if ("emptyMap".equals(method) && staticOwner(scope, "Collections")) {
            return true;
        }
        return add(call, depth) && initial(scope, depth + 1);
    }

    public boolean staticOwner(Expression scope, String expected) {
        return scope instanceof NameExpr name && name.getNameAsString().equals(expected)
                || scope.isFieldAccessExpr() && scope.toString().equals("java.util." + expected);
    }

    public boolean add(MethodCallExpr call, int depth) {
        return switch (call.getNameAsString()) {
            case "put", "addValue" -> call.getArguments().size() >= 2 && key(call.getArgument(0));
            case "putAll", "addValues" -> call.getArguments().size() == 1 && initial(call.getArgument(0), depth + 1);
            default -> false;
        };
    }

    public boolean key(Expression key) {
        Optional<String> value = path.key(key);
        value.ifPresent(name -> names.add(":" + name));
        return value.isPresent();
    }
}
