package ru.akvine.zond.rules.performance;

import com.github.javaparser.ast.DataKey;
import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.Parameter;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.NameExpr;
import com.github.javaparser.ast.expr.VariableDeclarationExpr;
import com.github.javaparser.ast.type.Type;
import ru.akvine.zond.rules.support.ConstantValues;
import ru.akvine.zond.rules.support.LibraryTypes;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.Nodes;
import ru.akvine.zond.rules.support.ReachingDefinitions;

import java.util.Optional;
import java.util.Set;

/** Для неизменяемого скаляра сохраняется версия при передаче, даже если локальная переменная позже изменилась. */
public final class ReadSnapshot {
    private static final DataKey<ReachingDefinitions> VERSIONS = new DataKey<>() {};
    private static final Set<String> SCALARS = Set.of("Byte", "Short", "Integer", "Long", "Float", "Double",
            "String", "Character", "Boolean");

    private ReadSnapshot() {
    }

    public static Optional<ReadValue> capture(Expression value, MethodDeclaration summary) {
        if (summary != null || !value.isNameExpr()) {
            return ReadValue.of(value, summary);
        }
        Expression source = LocalTypes.aliasReference(value);
        Node declaration = LocalTypes.findDeclaration(source).orElse(null);
        if (!(source instanceof NameExpr name) || !localScalar(declaration) || !ConstantValues.isReassigned(declaration)) {
            return ReadValue.of(value, summary);
        }
        Node scope = Nodes.enclosingCallable(name).orElse(null);
        if (scope == null) {
            return Optional.empty();
        }
        Set<Node> definitions = versions(scope).definitionsOf(name).orElse(Set.of());
        if (definitions.size() != 1) {
            return Optional.empty();
        }
        Node origin = definitions.iterator().next();
        return origin.getBegin().map(location -> new ReadValue(name.getNameAsString() + "@snapshot:" + location, ""));
    }

    public static boolean localScalar(Node declaration) {
        if (!(declaration instanceof Parameter || declaration instanceof VariableDeclarator v
                && v.getParentNode().orElse(null) instanceof VariableDeclarationExpr)) {
            return false;
        }
        Type type = LibraryTypes.declarationType(declaration).orElse(null);
        if (type == null || type.isPrimitiveType()) {
            return type != null;
        }
        String name = LocalTypes.typeName(type);
        return SCALARS.contains(name) && LibraryTypes.compatible(type, "java.lang." + name);
    }

    public static ReachingDefinitions versions(Node scope) {
        synchronized (scope) {
            if (scope.containsData(VERSIONS)) {
                return scope.getData(VERSIONS);
            }
        }
        ReachingDefinitions values = ReachingDefinitions.forValueReads(scope);
        synchronized (scope) {
            scope.setData(VERSIONS, values);
        }
        return values;
    }
}
