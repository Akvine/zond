package ru.akvine.zond.rules.support;

import com.github.javaparser.ast.DataKey;
import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.FieldDeclaration;
import com.github.javaparser.ast.body.TypeDeclaration;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.NameExpr;
import com.github.javaparser.ast.expr.ObjectCreationExpr;
import com.github.javaparser.ast.expr.SimpleName;
import com.github.javaparser.resolution.types.ResolvedType;

import java.util.HashMap;
import java.util.Map;

/** Подтверждённые JavaParser типы собственных полей. Наследники и внутренние классы разрешаются отдельно. */
public final class FieldBindings {
    private static final DataKey<Fields> TYPES = new DataKey<>() {};

    public record Fields(TypeDeclaration<?> owner, Map<String, Binding> bindings) {
    }

    public record Binding(VariableDeclarator field, ResolvedType type) {
    }

    private FieldBindings() {
    }

    public static TypeDeclaration<?> ownerOf(NameExpr usage) {
        for (Node node = usage; node != null; node = node.getParentNode().orElse(null)) {
            if (node instanceof ObjectCreationExpr creation && creation.getAnonymousClassBody().isPresent()) {
                return null;
            }
            if (node instanceof TypeDeclaration<?> type) {
                return type;
            }
        }
        return null;
    }

    public static ResolvedType lookup(NameExpr usage) {
        TypeDeclaration<?> owner = ownerOf(usage);
        if (owner == null) {
            return null;
        }
        SimpleName key = owner.getName();
        Binding binding;
        synchronized (key) {
            if (!key.containsData(TYPES) || key.getData(TYPES).owner() != owner) {
                return null;
            }
            binding = key.getData(TYPES).bindings().get(usage.getNameAsString());
        }
        if (binding == null || LocalTypes.findDeclaration(usage).orElse(null) != binding.field()) {
            return null;
        }
        return binding.type();
    }

    public static void remember(NameExpr usage, VariableDeclarator field, ResolvedType type) {
        if (!(field.getParentNode().orElse(null) instanceof FieldDeclaration declaration)
                || !(declaration.getParentNode().orElse(null) instanceof TypeDeclaration<?> owner)
                || ownerOf(usage) != owner || !field.getNameAsString().equals(usage.getNameAsString())) {
            return;
        }
        SimpleName key = owner.getName();
        synchronized (key) {
            if (!key.containsData(TYPES) || key.getData(TYPES).owner() != owner) {
                key.setData(TYPES, new Fields(owner, new HashMap<>(4)));
            }
            key.getData(TYPES).bindings().put(usage.getNameAsString(), new Binding(field, type));
        }
    }
}
