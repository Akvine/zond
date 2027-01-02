package ru.akvine.zond.rules.support;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.Parameter;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.type.ClassOrInterfaceType;
import com.github.javaparser.ast.type.Type;
import com.github.javaparser.ast.type.WildcardType;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

/**
 * Для encode(T, Class<?>) и encode(T, Token<?>) достаточно знать тип второго аргумента.
 * Общие параметры и границы T предварительно сверяет SharedParameterOverloads.
 * Применяем только точное совпадение объявленных типов, без предположений о подтипах.
 */
public final class ReifiableParameters {
    private ReifiableParameters() {
    }

    public static Optional<MethodDeclaration> select(MethodCallExpr site, List<MethodDeclaration> methods,
                                                      List<Integer> positions) {
        List<String> arguments = new ArrayList<>(positions.size());
        for (int position : positions) {
            String name = argumentType(Nodes.unwrap(site.getArgument(position)));
            if (name == null) {
                return Optional.empty();
            }
            arguments.add(name);
        }
        MethodDeclaration selected = null;
        for (MethodDeclaration method : methods) {
            boolean matches = true;
            for (int i = 0; i < positions.size(); i++) {
                Type type = method.getParameter(positions.get(i)).getType();
                if (!(type instanceof ClassOrInterfaceType parameter) || !reifiable(parameter)) {
                    return Optional.empty();
                }
                String name = identity(parameter);
                if (name == null) {
                    return Optional.empty();
                }
                matches &= name.equals(arguments.get(i));
            }
            if (matches) {
                if (selected != null) {
                    return Optional.empty();
                }
                selected = method;
            }
        }
        return Optional.ofNullable(selected);
    }

    private static String argumentType(Expression value) {
        if (value.isClassExpr()) {
            return "java.lang.Class";
        }
        Type type;
        if (value.isCastExpr()) {
            type = value.asCastExpr().getType();
        } else if (value.isNameExpr()) {
            Node declaration = LocalTypes.findDeclaration(value).orElse(null);
            if (declaration instanceof Parameter parameter && parameter.isVarArgs()) {
                return null;
            }
            type = LibraryTypes.declarationType(declaration).orElse(null);
        } else {
            return null;
        }
        return type instanceof ClassOrInterfaceType reference ? identity(reference) : null;
    }

    private static boolean reifiable(ClassOrInterfaceType reference) {
        for (ClassOrInterfaceType enclosing = reference; enclosing != null;
                enclosing = enclosing.getScope().orElse(null)) {
            if (enclosing.getTypeArguments().isPresent()) {
                for (Type argument : enclosing.getTypeArguments().get()) {
                    if (!(argument instanceof WildcardType wildcard) || wildcard.getExtendedType().isPresent()
                            || wildcard.getSuperType().isPresent()) {
                        return false;
                    }
                }
            }
        }
        return true;
    }

    private static String identity(ClassOrInterfaceType type) {
        if (ElementTypes.isTypeVariable(type)) {
            return null;
        }
        String name = LibraryTypes.qualifiedName(type);
        if (name.contains(".")) {
            return name;
        }
        return switch (name) {
            case "Class", "Object", "String" -> LibraryTypes.imported(type, "java.lang." + name, name)
                    ? "java.lang." + name : null;
            default -> null;
        };
    }
}
