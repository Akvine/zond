package ru.akvine.zond.rules.support;

import com.github.javaparser.ast.body.ClassOrInterfaceDeclaration;
import com.github.javaparser.ast.body.EnumDeclaration;
import com.github.javaparser.ast.body.FieldDeclaration;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.FieldAccessExpr;
import com.github.javaparser.ast.expr.NameExpr;
import ru.akvine.zond.loaders.ProjectDeclarations;

import java.util.Locale;
import java.util.Optional;
import java.util.Set;

/** Поля, значения которых могут различаться у двух экземпляров одного типа. */
public final class EqualityState {
    private static final Set<String> TRACE_FIELDS = Set.of("requestid", "traceid", "spanid", "correlationid");

    private EqualityState() {
    }

    public static Optional<String> firstDifference(ClassOrInterfaceDeclaration owner) {
        for (FieldDeclaration field : owner.getFields()) {
            if (field.isStatic() || field.isTransient()) {
                continue;
            }
            for (VariableDeclarator variable : field.getVariables()) {
                if (!field.isFinal() || !fixed(variable) || hasCustomAccessor(owner, variable)) {
                    return Optional.of(variable.getNameAsString());
                }
            }
        }
        return Optional.empty();
    }

    // Несколько уровней наследования и вычисляемые части equals требуют анализа всей цепочки.
    public static boolean fixedLombokParent(ClassOrInterfaceDeclaration parent, ClassOrInterfaceDeclaration child) {
        if (!parent.getExtendedTypes().isEmpty() || firstDifference(parent).isPresent()) {
            return false;
        }
        for (MethodDeclaration method : parent.getMethods()) {
            if (method.getAnnotations().stream().anyMatch(annotation ->
                    annotation.getNameAsString().endsWith("EqualsAndHashCode.Include"))) {
                return false;
            }
        }
        return parent.getFields().stream().filter(field -> !field.isStatic())
                .flatMap(field -> field.getVariables().stream())
                .noneMatch(variable -> hasCustomAccessor(child, variable));
    }

    /** Идентификатор трассировки создаётся вместе с ответом и обычно не входит в его содержимое. */
    public static boolean onlyGeneratedTrace(ClassOrInterfaceDeclaration parent, ClassOrInterfaceDeclaration child) {
        if (!parent.getExtendedTypes().isEmpty() || LombokAccessors.has(parent, "EqualsAndHashCode")
                || LombokAccessors.has(child, "EqualsAndHashCode")) {
            return false;
        }
        boolean generated = false;
        for (FieldDeclaration field : parent.getFields()) {
            if (field.isStatic() || field.isTransient()) {
                continue;
            }
            for (VariableDeclarator variable : field.getVariables()) {
                if (!field.isFinal() || hasCustomAccessor(parent, variable) || hasCustomAccessor(child, variable)) {
                    return false;
                }
                if (!fixed(variable)) {
                    if (!generatedTrace(variable)) {
                        return false;
                    }
                    generated = true;
                }
            }
        }
        return generated;
    }

    private static boolean generatedTrace(VariableDeclarator variable) {
        if (!TRACE_FIELDS.contains(variable.getNameAsString().toLowerCase(Locale.ROOT))
                || !Set.of("UUID", "String").contains(LocalTypes.typeName(variable.getType()))) {
            return false;
        }
        Expression current = variable.getInitializer().map(Nodes::unwrap).orElse(null);
        while (current != null && current.isMethodCallExpr() && current.asMethodCallExpr().getArguments().isEmpty()) {
            String name = current.asMethodCallExpr().getNameAsString().toLowerCase(Locale.ROOT);
            if (name.contains("uuid") || name.startsWith("generate") || name.startsWith("newid")) {
                return true;
            }
            current = current.asMethodCallExpr().getScope().orElse(null);
        }
        return false;
    }

    private static boolean fixed(VariableDeclarator variable) {
        Expression value = variable.getInitializer().map(Nodes::unwrap).orElse(null);
        if (value == null) {
            return false;
        }
        if (value.isNullLiteralExpr() || value.isClassExpr() || ConstantValues.evaluate(value).isPresent()) {
            return true;
        }
        if (!(value instanceof FieldAccessExpr access) || !(access.getScope() instanceof NameExpr name)
                || LocalTypes.findDeclaration(name).isPresent()) {
            return false;
        }
        return ProjectDeclarations.of(access).find(name.getNameAsString(), access)
                .filter(EnumDeclaration.class::isInstance)
                .map(EnumDeclaration.class::cast)
                .filter(type -> type.getEntries().stream()
                        .anyMatch(entry -> entry.getNameAsString().equals(access.getNameAsString())))
                .isPresent();
    }

    private static boolean hasCustomAccessor(ClassOrInterfaceDeclaration type, VariableDeclarator variable) {
        String name = variable.getNameAsString();
        String capitalized = Character.toUpperCase(name.charAt(0)) + name.substring(1);
        DeclaredMembers members = DeclaredMembers.of(type);
        return !members.methods("get" + capitalized).isEmpty()
                || !members.methods("is" + capitalized).isEmpty()
                || !members.methods(name).isEmpty();
    }
}
