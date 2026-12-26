package ru.akvine.zond.rules.support;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.NameExpr;
import com.github.javaparser.ast.expr.ObjectCreationExpr;
import com.github.javaparser.ast.stmt.BlockStmt;
import com.github.javaparser.ast.stmt.ExpressionStmt;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/** Все возможные ключи Map или MapSqlParameterSource до передачи в NamedParameterJdbcTemplate. */
public final class NamedParameterKeys {
    private static final Set<String> EMPTY_MAP_TYPES = Set.of("HashMap", "LinkedHashMap", "TreeMap");
    private final Map<String, Expression> keys = new LinkedHashMap<>();
    private boolean literalNames = true;
    private boolean knownSource = true;
    private BeanProperties properties;
    private final QueryBindingPath path;

    public NamedParameterKeys(QueryBindingPath path) {
        this.path = path;
    }

    public static Optional<Set<String>> of(Expression argument, QueryBindingPath reachable) {
        return inspect(argument, reachable).map(NamedParameterKeys::names);
    }

    public static Optional<NamedParameterKeys> inspect(Expression argument, QueryBindingPath reachable) {
        NamedParameterKeys keys = new NamedParameterKeys(reachable);
        Expression value = Nodes.unwrap(argument);
        boolean known = value instanceof NameExpr name ? keys.local(name) : keys.initial(value, 0);
        return known ? Optional.of(keys) : Optional.empty();
    }

    public Set<String> names() {
        return Set.copyOf(keys.keySet());
    }

    public boolean explicit() {
        return literalNames && properties == null;
    }

    public boolean knownSource() {
        return knownSource;
    }

    public Optional<Expression> writtenKey(String key) {
        return Optional.ofNullable(keys.get(key));
    }

    public boolean supplies(String key) {
        if (keys.containsKey(key)) {
            return true;
        }
        if (properties == null || !key.startsWith(":")) {
            return false;
        }
        return BeanPropertyPath.possible(properties, key.substring(1));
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
        if (Nodes.isInNestedScope(usage, block)) {
            return false;
        }
        Node loop = Nodes.enclosingLoop(usage).filter(node -> Nodes.isInside(node, block)).orElse(null);
        for (NameExpr use : block.findAll(NameExpr.class, name -> name.getNameAsString().equals(usage.getNameAsString()))) {
            if (use == usage) {
                return loop == null || noLaterWrites(loop, usage, variable);
            }
            if (LocalTypes.findDeclaration(use).orElse(null) != variable || !path.test(use)) {
                continue;
            }
            if (Nodes.isInNestedScope(use, block)) {
                return false;
            }
            if (parameterRead(use) || loop == null && Branches.areExclusive(use, usage)) {
                continue;
            }
            // Псевдоним или неизвестная функция могут добавить произвольный ключ.
            if (!update(use, usage)) {
                return false;
            }
        }
        return false;
    }

    private boolean noLaterWrites(Node loop, NameExpr usage, VariableDeclarator variable) {
        for (NameExpr use : loop.findAll(NameExpr.class, name -> name.getNameAsString().equals(usage.getNameAsString()))) {
            if (use != usage && use.getBegin().isPresent() && usage.getBegin().isPresent()
                    && use.getBegin().get().isAfter(usage.getBegin().get())
                    && LocalTypes.findDeclaration(use).orElse(null) == variable && !parameterRead(use)) {
                return false;
            }
        }
        return true;
    }

    private boolean parameterRead(NameExpr use) {
        if (!(use.getParentNode().orElse(null) instanceof MethodCallExpr call)
                || call.getArguments().size() < 2 || call.getArgument(1) != use || !DaoApi.namedExecution(call)) {
            return false;
        }
        knownSource &= call.getScope().filter(JdbcBatches::explicitNamedContract).isPresent();
        return true;
    }

    private boolean update(NameExpr use, NameExpr usage) {
        Expression current = use;
        while (current.getParentNode().orElse(null) instanceof MethodCallExpr call
                && call.getScope().orElse(null) == current) {
            if (!updateKeys(call, usage)) {
                return false;
            }
            current = call;
        }
        return current != use && current.getParentNode().orElse(null) instanceof ExpressionStmt;
    }

    private boolean updateKeys(MethodCallExpr call, NameExpr usage) {
        String method = call.getNameAsString();
        int arity = call.getArguments().size();
        if (method.equals("registerSqlType") || method.equals("registerTypeName")) {
            return arity == 2;
        }
        if (method.equals("clear") && arity == 0 || method.equals("remove") && arity == 1) {
            // Отсутствие ключа доказано только после обязательного удаления.
            if (!Branches.isConditionalBefore(call, usage)) {
                if (method.equals("clear")) {
                    keys.clear();
                } else {
                    path.key(call.getArgument(0)).ifPresent(name -> keys.remove(":" + name));
                }
            }
            return true;
        }
        return add(call, 0);
    }

    public boolean initial(Expression value, int depth) {
        if (depth > 32) {
            return false;
        }
        Expression source = Nodes.unwrap(value);
        if (source instanceof ObjectCreationExpr object && object.getAnonymousClassBody().isEmpty()) {
            String type = object.getType().getNameAsString();
            if (EMPTY_MAP_TYPES.contains(type)) {
                knownSource &= LibraryTypes.isType(object.getType(), "java.util." + type);
                return object.getArguments().isEmpty() && JdbcReceivers.contract(object, type, "java.util." + type);
            }
            if ("BeanPropertySqlParameterSource".equals(type) && object.getArguments().size() == 1) {
                if (!JdbcReceivers.contract(object, type, "org.springframework.jdbc.core.namedparam." + type)) {
                    return false;
                }
                properties = BeanProperties.of(object.getArgument(0)).orElse(null);
                if (properties == null) {
                    return false;
                }
                properties.readable().keySet().forEach(name -> keys.put(":" + name, object));
                return true;
            }
            if ("MapSqlParameterSource".equals(type)
                    && JdbcReceivers.contract(object, type, "org.springframework.jdbc.core.namedparam." + type)) {
                knownSource &= LibraryTypes.isType(object.getType(), "org.springframework.jdbc.core.namedparam." + type);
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
        if (!(scope.getParentNode().orElse(null) instanceof MethodCallExpr call)
                || !MethodCalls.isStaticCallOn(call, "java.util." + expected)) {
            return false;
        }
        String owner = "java.util." + expected;
        knownSource &= LibraryTypes.imported(scope, owner, expected) || Nodes.text(scope).equals(owner);
        return true;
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
        literalNames &= Nodes.unwrap(key).isStringLiteralExpr();
        value.ifPresent(name -> keys.put(":" + name, key));
        return value.isPresent();
    }
}
