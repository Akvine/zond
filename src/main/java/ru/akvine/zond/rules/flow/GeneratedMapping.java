package ru.akvine.zond.rules.flow;

import com.github.javaparser.ast.body.ClassOrInterfaceDeclaration;
import com.github.javaparser.ast.body.MethodDeclaration;
import ru.akvine.zond.rules.support.Annotations;
import ru.akvine.zond.rules.support.AnnotationValues;
import ru.akvine.zond.rules.support.ProjectClasses;

import java.util.*;

/** Одноаргументное отображение MapStruct без пользовательских преобразований. */
record GeneratedMapping(String type, Map<String, String> sources) {
    static GeneratedMapping of(ClassOrInterfaceDeclaration mapper, MethodDeclaration method, ProjectClasses classes) {
        if (!Annotations.has(mapper, "Mapper") || method.getBody().isPresent() || method.getParameters().size()!=1
                || !method.getType().isClassOrInterfaceType() || !method.getParameter(0).getType().isClassOrInterfaceType()
                || mapper.getAnnotations().stream().anyMatch(a -> a.isNormalAnnotationExpr()
                && a.asNormalAnnotationExpr().getPairs().stream().anyMatch(p -> !p.getNameAsString().equals("componentModel")))
                || mapper.getMethods().stream().anyMatch(m -> m.getBody().isPresent())) return null;
        String type = method.getType().asClassOrInterfaceType().getNameAsString();
        var target = classes.find(type).orElse(null);
        var source = classes.find(method.getParameter(0).getType().asClassOrInterfaceType().getNameAsString()).orElse(null);
        if (target == null || source == null || !target.getConstructors().isEmpty()) return null;
        Map<String,String> names = new HashMap<>();
        for (var field : target.getFields()) if (!field.isStatic() && !field.isFinal() && (field.isPublic()
                || Annotations.hasAny(target, Set.of("Data","Setter")))) {
            for (var v : field.getVariables()) names.put(v.getNameAsString(),v.getNameAsString());
        }
        for (var annotation : method.getAnnotations()) {
            if (!annotation.getName().getIdentifier().equals("Mapping") || !annotation.isNormalAnnotationExpr()) return null;
            var dest = AnnotationValues.expressions(annotation,Set.of("target"));
            if (dest.size()!=1 || !dest.getFirst().isStringLiteralExpr()) return null;
            String key = dest.getFirst().asStringLiteralExpr().asString();
            var from = AnnotationValues.expressions(annotation,Set.of("source"));
            if (!names.containsKey(key) || from.size()!=1 || !from.getFirst().isStringLiteralExpr()
                    || annotation.asNormalAnnotationExpr().getPairs().size()!=2) names.remove(key);
            else names.put(key,from.getFirst().asStringLiteralExpr().asString());
        }
        names.entrySet().removeIf(e -> source.getFieldByName(e.getValue()).filter(f -> !f.isStatic() && !f.isVolatile()
                && (f.isPublic() || Annotations.hasAny(source, Set.of("Data","Getter","Value")))
                && f.getElementType().equals(target.getFieldByName(e.getKey()).orElseThrow().getElementType())).isEmpty()
                || !source.getMethodsByName(accessor("get",e.getValue())).isEmpty()
                || !target.getMethodsByName(accessor("set",e.getKey())).isEmpty());
        return new GeneratedMapping(type,Map.copyOf(names));
    }

    private static String accessor(String prefix,String name) {
        return name.isEmpty() ? prefix : prefix + Character.toUpperCase(name.charAt(0)) + name.substring(1);
    }
}
