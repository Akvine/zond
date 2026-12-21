package ru.akvine.zond.rules.exceptions;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.NameExpr;
import ru.akvine.zond.rules.support.ConstantValues;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.Nodes;

import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.Set;

public final class CriteriaProjections {
    private static final Set<String> AGGREGATES = Set.of(
            "count", "countDistinct", "sum", "sumAsLong", "sumAsDouble", "avg", "max", "min", "greatest", "least");
    private static final Set<String> PAGINATION = Set.of("setFirstResult", "setMaxResults");
    private static final Set<String> GROUPING = Set.of("groupBy", "having", "select", "multiselect");
    private static final Set<String> MODIFIERS = Set.of("where", "orderBy", "distinct");
    private static final Set<String> SELECTIONS = Set.of("select", "multiselect");
    private static final int MAX_DEPTH = 12;

    private CriteriaProjections() {
    }

    public static boolean paged(NameExpr query, MethodCallExpr use) {
        return LocalTypes.findDeclaration(query).map(declaration ->
                modified(Set.of(declaration), PAGINATION, use, null)).orElse(true);
    }

    public static boolean aggregate(Expression query, MethodCallExpr use) {
        if (!(query instanceof NameExpr || query instanceof MethodCallExpr)) {
            return false;
        }
        Set<Node> aliases = Collections.newSetFromMap(new IdentityHashMap<>());
        MethodCallExpr select = selection(query, aliases, 0);
        if (select == null || select.getArguments().isEmpty() || select.getScope().isEmpty()) {
            return false;
        }
        Expression base = Nodes.unwrap(select.getScope().get());
        if (!LocalTypes.typeOf(base).filter("CriteriaQuery"::equals).isPresent()
                || LocalTypes.findDeclaration(base).filter(aliases::add).isEmpty()) {
            return false;
        }
        return !modified(aliases, GROUPING, use, select)
                && select.getArguments().stream().allMatch(item -> aggregateValue(item, 0));
    }

    private static MethodCallExpr selection(Expression value, Set<Node> aliases, int depth) {
        if (depth > MAX_DEPTH) {
            return null;
        }
        Expression current = Nodes.unwrap(value);
        if (current instanceof NameExpr name && LocalTypes.findDeclaration(name).orElse(null)
                instanceof VariableDeclarator variable && LocalTypes.typeName(variable.getType()).equals("CriteriaQuery")
                && !ConstantValues.isReassigned(variable) && aliases.add(variable)) {
            return variable.getInitializer().map(init -> selection(init, aliases, depth + 1)).orElse(null);
        }
        if (current instanceof MethodCallExpr call) {
            if (SELECTIONS.contains(call.getNameAsString())) {
                return call;
            }
            if (MODIFIERS.contains(call.getNameAsString()) && call.getScope().isPresent()) {
                return selection(call.getScope().get(), aliases, depth + 1);
            }
        }
        return null;
    }

    private static boolean aggregateValue(Expression input, int depth) {
        if (depth > MAX_DEPTH) {
            return false;
        }
        Expression value = Nodes.unwrap(input);
        if (value instanceof NameExpr name && LocalTypes.findDeclaration(name).orElse(null)
                instanceof VariableDeclarator variable && !ConstantValues.isReassigned(variable)) {
            return variable.getInitializer().filter(init -> aggregateValue(init, depth + 1)).isPresent();
        }
        if (!(value instanceof MethodCallExpr call)
                || call.getScope().flatMap(LocalTypes::typeOf).filter("CriteriaBuilder"::equals).isEmpty()) {
            return false;
        }
        if (AGGREGATES.contains(call.getNameAsString())) {
            // sum(x, y) — арифметика отдельных строк.
            return call.getArguments().size() == 1;
        }
        int first = switch (call.getNameAsString()) {
            case "construct" -> 1;
            case "tuple", "array" -> 0;
            default -> -1;
        };
        return first >= 0 && call.getArguments().size() > first
                && call.getArguments().stream().skip(first).allMatch(item -> aggregateValue(item, depth + 1));
    }

    private static boolean modified(Set<Node> aliases, Set<String> operations, MethodCallExpr use, MethodCallExpr allowed) {
        Node method = Nodes.enclosingCallable(use).orElse(null);
        if (method == null) {
            return true;
        }
        for (MethodCallExpr call : method.findAll(MethodCallExpr.class)) {
            if (call == allowed || !operations.contains(call.getNameAsString())
                    || call.getBegin().flatMap(begin -> use.getBegin().map(begin::isAfter)).orElse(false)) {
                continue;
            }
            Expression scope = call.getScope().orElse(null);
            while (scope instanceof MethodCallExpr chain) {
                scope = chain.getScope().orElse(null);
            }
            if (scope != null && LocalTypes.findDeclaration(scope).filter(aliases::contains).isPresent()) {
                return true;
            }
        }
        return false;
    }
}
