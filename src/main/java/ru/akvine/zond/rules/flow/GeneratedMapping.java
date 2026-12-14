package ru.akvine.zond.rules.flow;

import com.github.javaparser.ast.body.ClassOrInterfaceDeclaration;
import com.github.javaparser.ast.body.FieldDeclaration;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.AnnotationExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.type.Type;
import java.util.*;
import ru.akvine.zond.rules.support.AnnotationValues;
import ru.akvine.zond.rules.support.Annotations;
import ru.akvine.zond.rules.support.ProjectClasses;

/** Одноаргументное отображение MapStruct без пользовательских преобразований. */
record GeneratedMapping(String type, Map<String, String> sources) {
    public static GeneratedMapping of(
            ClassOrInterfaceDeclaration mapper, MethodDeclaration method, ProjectClasses classes) {
        if (!Annotations.has(mapper, "Mapper")
                || method.getBody().isPresent()
                || method.getParameters().size() != 1
                || !method.getType().isClassOrInterfaceType()
                || !method.getParameter(0).getType().isClassOrInterfaceType()
                || mapper.getAnnotations().stream()
                        .anyMatch(a -> a.isNormalAnnotationExpr()
                                && a.asNormalAnnotationExpr().getPairs().stream()
                                        .anyMatch(p -> !p.getNameAsString().equals("componentModel")))
                || mapper.getMethods().stream().anyMatch(m -> m.getBody().isPresent())) {
            return null;
        }
        String type = method.getType().asClassOrInterfaceType().getNameAsString();
        ClassOrInterfaceDeclaration target =
                classes.resolve(method.getType().asClassOrInterfaceType()).orElse(null);
        ClassOrInterfaceDeclaration source = classes.resolve(
                        method.getParameter(0).getType().asClassOrInterfaceType())
                .orElse(null);
        if (target == null || source == null || !target.getConstructors().isEmpty()) {
            return null;
        }
        Map<String, String> names = new HashMap<>();
        for (FieldDeclaration field : target.getFields()) {
            if (!field.isStatic()
                    && !field.isFinal()
                    && (field.isPublic() || Annotations.hasAny(target, Set.of("Data", "Setter")))) {
                for (VariableDeclarator v : field.getVariables()) {
                    names.put(v.getNameAsString(), v.getNameAsString());
                }
            }
        }
        for (AnnotationExpr annotation : method.getAnnotations()) {
            if (!annotation.getName().getIdentifier().equals("Mapping") || !annotation.isNormalAnnotationExpr()) {
                return null;
            }
            List<Expression> dest = AnnotationValues.expressions(annotation, Set.of("target"));
            if (dest.size() != 1 || !dest.getFirst().isStringLiteralExpr()) {
                return null;
            }
            String key = dest.getFirst().asStringLiteralExpr().asString();
            List<Expression> from = AnnotationValues.expressions(annotation, Set.of("source"));
            if (!names.containsKey(key)
                    || from.size() != 1
                    || !from.getFirst().isStringLiteralExpr()
                    || annotation.asNormalAnnotationExpr().getPairs().size() != 2) {
                names.remove(key);
            } else {
                String path = from.getFirst().asStringLiteralExpr().asString();
                String prefix = method.getParameter(0).getNameAsString() + ".";
                names.put(key, path.startsWith(prefix) ? path.substring(prefix.length()) : path);
            }
        }
        names.entrySet()
                .removeIf(e -> !readable(
                                source,
                                e.getValue(),
                                classes,
                                target.getFieldByName(e.getKey()).orElseThrow().getElementType())
                        || !target.getMethodsByName(accessor("set", e.getKey())).isEmpty());
        return new GeneratedMapping(type, Map.copyOf(names));
    }

    private static boolean readable(
            ClassOrInterfaceDeclaration owner,
            String path,
            ProjectClasses classes,
            com.github.javaparser.ast.type.Type target) {
        String[] parts = path.split("\\.", -1);
        if (parts.length > 10) {
            return false;
        }
        for (int i = 0; i < parts.length; i++) {
            String name = parts[i];
            if (owner == null
                    || name.isEmpty()
                    || !owner.getMethodsByName(accessor("get", name)).isEmpty()
                    || !owner.getMethodsByName(accessor("is", name)).isEmpty()
                    || Annotations.has(owner, "Accessors")) {
                return false;
            }
            FieldDeclaration field = owner.getFieldByName(name).orElse(null);
            if (field == null
                    || field.isStatic()
                    || field.isVolatile()
                    || !field.isPublic()
                            && !Annotations.hasAny(owner, Set.of("Data", "Value", "Getter"))
                            && !Annotations.has(field, "Getter")) {
                return false;
            }
            Type type = field.getVariables().stream()
                    .filter(v -> v.getNameAsString().equals(name))
                    .findFirst()
                    .orElseThrow()
                    .getType();
            if (i == parts.length - 1) {
                return type.equals(target);
            }
            owner = type.isClassOrInterfaceType()
                    ? classes.resolve(type.asClassOrInterfaceType()).orElse(null)
                    : null;
        }
        return false;
    }

    private static String accessor(String prefix, String name) {
        return name.isEmpty() ? prefix : prefix + Character.toUpperCase(name.charAt(0)) + name.substring(1);
    }
}
