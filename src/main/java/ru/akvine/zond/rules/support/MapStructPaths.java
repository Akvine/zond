package ru.akvine.zond.rules.support;

import com.github.javaparser.ast.body.ClassOrInterfaceDeclaration;
import com.github.javaparser.ast.body.FieldDeclaration;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.Parameter;
import com.github.javaparser.ast.body.RecordDeclaration;
import ru.akvine.zond.loaders.ProjectDeclarations;
import com.github.javaparser.ast.expr.AnnotationExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.type.Type;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/** Проверка путей в сигнатуре MapStruct до генерации реализации маппера. */
public final class MapStructPaths {
    private static final String MAPSTRUCT = "org.mapstruct";
    private static final Set<String> AUXILIARY = Set.of("Context", "TargetType", "SourcePropertyName", "TargetPropertyName");

    public record Problem(AnnotationExpr annotation, String detail) {
    }

    private MapStructPaths() {
    }

    public static List<Problem> check(MethodDeclaration method, ProjectClasses classes) {
        if (method.getBody().isPresent() || method.getParameters().isEmpty()) {
            return List.of();
        }
        Map<String, Type> sources = new LinkedHashMap<>();
        Type target = method.getType();
        for (Parameter parameter : method.getParameters()) {
            if (Annotations.find(parameter, "MappingTarget")
                    .filter(annotation -> AnnotationOrigin.matches(annotation, MAPSTRUCT)).isPresent()) {
                target = parameter.getType();
            } else if (Annotations.find(parameter, AUXILIARY)
                    .filter(annotation -> AnnotationOrigin.matches(annotation, MAPSTRUCT)).isEmpty()) {
                sources.put(parameter.getNameAsString(), parameter.getType());
            }
        }
        List<Problem> problems = new ArrayList<>();
        for (AnnotationExpr mapping : mappings(method)) {
            if ("true".equals(Evidence.member(mapping, "ignore"))) {
                continue;
            }
            String sourcePath = literal(mapping, "source");
            String targetPath = literal(mapping, "target");
            Optional<String> issue = checkSource(sources, sourcePath, classes);
            if (issue.isEmpty()) {
                issue = missing(target, targetPath, "target", classes);
            }
            issue.ifPresent(detail -> problems.add(new Problem(mapping, detail)));
        }
        return problems;
    }

    public static List<AnnotationExpr> mappings(MethodDeclaration method) {
        List<AnnotationExpr> result = new ArrayList<>();
        for (AnnotationExpr annotation : method.getAnnotations()) {
            if (!AnnotationOrigin.matches(annotation, MAPSTRUCT)) {
                continue;
            }
            if (annotation.getName().getIdentifier().equals("Mapping")) {
                result.add(annotation);
            } else if (annotation.getName().getIdentifier().equals("Mappings")) {
                for (Expression element : AnnotationValues.expressions(annotation, Set.of("value"))) {
                    if (element instanceof AnnotationExpr nested && nested.getName().getIdentifier().equals("Mapping")
                            && AnnotationOrigin.matches(nested, MAPSTRUCT)) {
                        result.add(nested);
                    }
                }
            }
        }
        return result;
    }

    public static String literal(AnnotationExpr mapping, String key) {
        return Queries.member(mapping, key)
                .filter(Expression::isStringLiteralExpr)
                .map(value -> value.asStringLiteralExpr().asString())
                .orElse("");
    }

    public static Optional<String> checkSource(Map<String, Type> sources, String path, ProjectClasses classes) {
        if (path.isBlank() || sources.containsKey(path)) {
            return Optional.empty();
        }
        int separator = path.indexOf('.');
        if (separator > 0) {
            Type source = sources.get(path.substring(0, separator));
            if (source != null) {
                return missing(source, path.substring(separator + 1), "source", classes);
            }
        }
        if (sources.size() != 1) {
            return Optional.empty();
        }
        return missing(sources.values().iterator().next(), path, "source", classes);
    }

    public static Optional<String> missing(Type root, String path, String direction, ProjectClasses classes) {
        if (path.isBlank() || path.equals(".")) {
            return Optional.empty();
        }
        Type current = root;
        for (String name : path.split("\\.")) {
            if (name.isEmpty() || !current.isClassOrInterfaceType()) {
                return Optional.empty();
            }
            ClassOrInterfaceDeclaration owner = classes.resolve(current.asClassOrInterfaceType()).orElse(null);
            if (owner == null && ProjectDeclarations.of(current).find(
                    current.asClassOrInterfaceType().getNameWithScope(), current).orElse(null) instanceof RecordDeclaration record) {
                Parameter component = record.getParameters().stream()
                        .filter(parameter -> parameter.getNameAsString().equals(name)).findFirst().orElse(null);
                if (component == null) {
                    if (!record.getImplementedTypes().isEmpty() || !record.getMethods().isEmpty()
                            || Annotations.hasAny(record, Set.of("Builder", "Accessors"))) {
                        return Optional.empty();
                    }
                    return Optional.of("В " + record.getNameAsString() + " нет свойства " + name
                            + " для " + direction + "=" + path);
                }
                current = component.getType();
                continue;
            }
            if (owner == null || owner.isInterface() || !owner.getImplementedTypes().isEmpty()) {
                return Optional.empty();
            }
            String suffix = Character.toUpperCase(name.charAt(0)) + name.substring(1);
            owner = declaringType(owner, name, suffix, classes);
            if (owner == null) {
                return Optional.empty();
            }
            FieldDeclaration field = owner.getFieldByName(name).orElse(null);
            if (field != null) {
                current = field.getElementType();
                continue;
            }

            List<MethodDeclaration> getters = owner.getMethods().stream()
                    .filter(m -> !m.isStatic() && !m.getType().isVoidType() && m.getParameters().isEmpty())
                    .filter(m -> m.getNameAsString().equals("get" + suffix)
                            || m.getNameAsString().equals("is" + suffix) || m.getNameAsString().equals(name))
                    .toList();
            if (getters.size() > 1) {
                return Optional.empty();
            }
            if (getters.size() == 1) {
                current = getters.getFirst().getType();
                continue;
            }
            LombokAccessors accessors = LombokAccessors.of(owner);
            Optional<Type> generated = accessors.getter("get" + suffix)
                    .or(() -> accessors.getter("is" + suffix))
                    .or(() -> accessors.getter(name));
            if (generated.isPresent()) {
                current = generated.get();
                continue;
            }
            if (direction.equals("target")) {
                List<MethodDeclaration> setters = owner.getMethodsByName("set" + suffix).stream()
                        .filter(m -> !m.isStatic() && m.getParameters().size() == 1).toList();
                if (setters.size() > 1) {
                    return Optional.empty();
                }
                if (!setters.isEmpty()) {
                    current = setters.getFirst().getParameter(0).getType();
                    continue;
                }
            }
            if (Annotations.hasAny(owner, Set.of("Builder", "SuperBuilder", "Accessors", "Delegate"))) {
                return Optional.empty();
            }
            return Optional.of("В " + owner.getNameAsString() + " нет свойства " + name
                    + " для " + direction + "=" + path);
        }
        return Optional.empty();
    }

    public static ClassOrInterfaceDeclaration declaringType(ClassOrInterfaceDeclaration owner, String name,
                                                            String suffix, ProjectClasses classes) {
        ClassOrInterfaceDeclaration current = owner;
        for (int depth = 0; depth < 16; depth++) {
            if (current == null || !current.getImplementedTypes().isEmpty()) {
                return null;
            }
            if (current.getExtendedTypes().isEmpty() || current.getFieldByName(name).isPresent()
                    || !current.getMethodsByName("get" + suffix).isEmpty()
                    || !current.getMethodsByName("is" + suffix).isEmpty()
                    || !current.getMethodsByName("set" + suffix).isEmpty()
                    || !current.getMethodsByName(name).isEmpty()) {
                return current;
            }
            if (Annotations.hasAny(current, Set.of("SuperBuilder", "Delegate", "Accessors"))) {
                return null;
            }
            current = classes.resolve(current.getExtendedTypes().getFirst().orElseThrow()).orElse(null);
        }
        return null;
    }
}
