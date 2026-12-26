package ru.akvine.zond.rules.support;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.NameExpr;
import com.github.javaparser.ast.expr.ObjectCreationExpr;
import com.github.javaparser.ast.stmt.BlockStmt;
import com.github.javaparser.ast.stmt.ExpressionStmt;

import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/** Значения и регистрации типов, достигающие одного вызова NamedParameterJdbcTemplate. */
public final class JdbcNamedRow {
    private static final Set<String> EMPTY_MAPS = Set.of("HashMap", "LinkedHashMap", "TreeMap");
    private static final int MAX_STEPS = 32;
    private final MethodCallExpr batch;
    private final Map<String, Expression> values = new LinkedHashMap<>();
    private final Map<String, JdbcParameterType> types = new HashMap<>();
    private final Set<String> typeNames = new HashSet<>();
    private boolean complete;
    private boolean map;
    private int remaining = MAX_STEPS;

    public JdbcNamedRow(Expression row, MethodCallExpr batch) {
        this.batch = batch;
        complete = read(row);
    }

    public boolean complete() {
        return complete;
    }

    public boolean map() {
        return map;
    }

    public Set<String> keys() {
        return values.keySet();
    }

    public Expression value(String name) {
        return values.get(name);
    }

    public JdbcParameterType type(String key) {
        JdbcParameterType type = types.getOrDefault(key, JdbcParameterType.UNKNOWN);
        return type == JdbcParameterType.OTHER && typeNames.contains(key) ? JdbcParameterType.EXPLICIT : type;
    }

    private boolean read(Expression expression) {
        if (--remaining < 0) {
            return false;
        }
        Expression current = Nodes.unwrap(expression);
        if (current instanceof NameExpr name) {
            return local(name);
        }
        if (current instanceof ObjectCreationExpr object && object.getAnonymousClassBody().isEmpty()) {
            return construct(object);
        }
        if (!(current instanceof MethodCallExpr call)) {
            return false;
        }
        if (JdbcBatchRows.singleMap(call)) {
            map = true;
            return factory(call);
        }
        if (MethodCalls.isStaticCallOn(call, "java.util.Collections")) {
            map = true;
            return switch (call.getNameAsString()) {
                case "emptyMap" -> true;
                case "singletonMap" -> call.getArguments().size() == 2 && put(call.getArgument(0), call.getArgument(1));
                default -> false;
            };
        }
        return call.getScope().filter(this::read).isPresent() && change(call);
    }

    private boolean construct(ObjectCreationExpr object) {
        String type = object.getType().getNameAsString();
        if (EMPTY_MAPS.contains(type)) {
            map = true;
            return object.getArguments().isEmpty() && JdbcReceivers.contract(object, type, "java.util." + type);
        }
        if (!type.equals("MapSqlParameterSource")
                || !JdbcReceivers.contract(object, type, "org.springframework.jdbc.core.namedparam." + type)) {
            return false;
        }
        map = true;
        return switch (object.getArguments().size()) {
            case 0 -> true;
            case 1 -> read(object.getArgument(0));
            case 2 -> put(object.getArgument(0), object.getArgument(1));
            default -> false;
        };
    }

    private boolean factory(MethodCallExpr call) {
        int count = call.getArguments().size();
        if (call.getNameAsString().equals("of") && count % 2 == 0) {
            for (int index = 0; index < count; index += 2) {
                if (!put(call.getArgument(index), call.getArgument(index + 1))) {
                    return false;
                }
            }
            return true;
        }
        if (call.getNameAsString().equals("ofEntries")) {
            for (Expression item : call.getArguments()) {
                if (!(item instanceof MethodCallExpr entry) || !entry.getNameAsString().equals("entry")
                        || !MethodCalls.isStaticCallOn(entry, "java.util.Map") || entry.getArguments().size() != 2
                        || !put(entry.getArgument(0), entry.getArgument(1))) {
                    return false;
                }
            }
            return true;
        }
        return false;
    }

    private boolean local(NameExpr name) {
        VariableDeclarator local = LocalTypes.stableLocal(name).orElse(null);
        if (local == null || local.getInitializer().isEmpty() || !read(local.getInitializer().get())) {
            return false;
        }
        BlockStmt block = local.findAncestor(BlockStmt.class).orElse(null);
        if (block == null || !Nodes.isInside(batch, block) || Nodes.isInNestedScope(name, block)) {
            return false;
        }
        for (NameExpr use : block.findAll(NameExpr.class, other -> other.getNameAsString().equals(name.getNameAsString()))) {
            if (use == name || !Evidence.before(use, batch) || LocalTypes.findDeclaration(use).orElse(null) != local) {
                continue;
            }
            // batchUpdate читает строку, оставляя регистрации для повторного использования.
            if (use.findAncestor(MethodCallExpr.class).filter(JdbcBatches::isBatchUpdate).isPresent()) {
                continue;
            }
            if (!applyMutation(use)) {
                return false;
            }
        }
        return true;
    }

    private boolean applyMutation(NameExpr use) {
        Node node = use;
        while (node.getParentNode().orElse(null) instanceof MethodCallExpr call
                && call.getScope().orElse(null) == node) {
            if (!change(call)) {
                return false;
            }
            node = call;
        }
        return node != use && node.getParentNode().orElse(null) instanceof ExpressionStmt statement
                && statement.getParentNode().orElse(null) instanceof BlockStmt block && block.isAncestorOf(batch);
    }

    private boolean change(MethodCallExpr call) {
        String operation = call.getNameAsString();
        int count = call.getArguments().size();
        if (count == 1 && (operation.equals("addValues") || operation.equals("putAll"))) {
            return read(call.getArgument(0));
        }
        if (count < 2) {
            return false;
        }
        Optional<String> key = new QueryConstants().resolve(call.getArgument(0));
        if (key.isEmpty()) {
            return false;
        }
        String name = key.get();
        switch (operation) {
            case "put", "addValue" -> {
                put(name, call.getArgument(1));
                if (count >= 3) {
                    types.put(name, JdbcParameterType.of(call.getArgument(2)));
                }
                if (count == 4) {
                    typeName(name, call.getArgument(3));
                }
            }
            case "registerSqlType" -> types.put(name, JdbcParameterType.of(call.getArgument(1)));
            case "registerTypeName" -> typeName(name, call.getArgument(1));
            default -> {
                return false;
            }
        }
        return true;
    }

    private void typeName(String name, Expression typeName) {
        if (JdbcParameterType.definitelyNonNull(typeName)) {
            typeNames.add(name);
        } else {
            typeNames.remove(name);
        }
    }

    private boolean put(Expression key, Expression value) {
        Optional<String> name = new QueryConstants().resolve(key);
        name.ifPresent(text -> put(text, value));
        return name.isPresent();
    }

    private void put(String name, Expression value) {
        values.put(name, value);
        JdbcParameterType.wrapper(value).ifPresent(wrapper ->
                types.put(name, JdbcParameterType.of(wrapper.getArgument(0))));
    }
}
