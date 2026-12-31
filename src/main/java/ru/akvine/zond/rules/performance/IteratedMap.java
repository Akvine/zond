package ru.akvine.zond.rules.performance;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.MethodReferenceExpr;
import com.github.javaparser.ast.expr.NameExpr;
import ru.akvine.zond.rules.support.ConstantValues;
import ru.akvine.zond.rules.support.LinearSources;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.MapAccess;
import ru.akvine.zond.rules.support.MethodReferences;
import ru.akvine.zond.rules.support.Nodes;
import ru.akvine.zond.rules.support.TraversalSource;

import java.util.Set;

/** Связывает элемент представления keySet или entrySet с конкретным экземпляром исходной карты. */
public record IteratedMap(MethodCallExpr view, Expression owner, boolean entries) {
    private static final Set<String> VIEWS = Set.of("keySet", "entrySet", "navigableKeySet", "descendingKeySet");

    public static IteratedMap of(Expression expression) {
        Expression initial = LocalTypes.initialExpression(expression);
        if (!(initial instanceof MethodCallExpr call) || !VIEWS.contains(call.getNameAsString())
                || !call.getArguments().isEmpty() || call.getScope().isEmpty()) {
            return null;
        }
        return create(call, call.getNameAsString().equals("entrySet"));
    }

    public static IteratedMap create(MethodCallExpr view, boolean entries) {
        Expression map = view.getScope().map(TraversalSource::mapOwner).orElse(null);
        if (map == null || !LinearSources.isMap(map) || LocalTypes.findDeclaration(map)
                .filter(ConstantValues::isReassigned).isPresent()) {
            return null;
        }
        return new IteratedMap(view, map, entries);
    }

    public boolean same(Expression candidate) {
        return new MapAccess(view).same(owner, TraversalSource.mapOwner(candidate));
    }

    public boolean boundTo(MethodReferenceExpr reference) {
        Expression receiver = Nodes.unwrap(reference.getScope());
        if (!receiver.isTypeExpr()) {
            return same(receiver);
        }
        String name = MethodReferences.receiverName(reference);
        Node declaration = name.isEmpty() ? null : LocalTypes.findDeclaration(reference, name).orElse(null);
        if (declaration instanceof VariableDeclarator variable && !ConstantValues.isReassigned(variable)
                && variable.getInitializer().isPresent()) {
            Expression initial = variable.getInitializer().orElseThrow();
            declaration = LocalTypes.aliasRoot(initial).orElse(declaration);
        }
        return declaration != null && LocalTypes.aliasRoot(owner).orElse(null) == declaration;
    }

    public boolean key(Node element, Expression expression) {
        Expression value = LocalTypes.initialExpression(expression);
        if (entries) {
            if (!(value instanceof MethodCallExpr getter) || !getter.getNameAsString().equals("getKey")
                    || !getter.getArguments().isEmpty() || getter.getScope().isEmpty()) {
                return false;
            }
            value = LocalTypes.initialExpression(getter.getScope().orElseThrow());
        }
        return value instanceof NameExpr name && LocalTypes.findDeclaration(name).orElse(null) == element;
    }

    public IteratedMap keys() {
        return entries ? new IteratedMap(view, owner, false) : this;
    }
}
