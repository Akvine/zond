package ru.akvine.zond.rules.support.modulith;

import com.github.javaparser.ast.expr.AnnotationExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.nodeTypes.NodeWithAnnotations;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.rules.support.AnnotationOrigin;
import ru.akvine.zond.rules.support.AnnotationValues;
import ru.akvine.zond.rules.support.ProjectClasses;

import java.util.LinkedHashSet;
import java.util.Optional;
import java.util.Set;

/** Точка входа, декларации пакета и явные значения атрибутов Spring Modulith. */
public final class ModulithMetadata {
    private static final String MODULITH = "org.springframework.modulith";
    private static final String BOOT = "org.springframework.boot.autoconfigure";

    private ModulithMetadata() {
    }

    public static boolean matches(AnnotationExpr annotation, String name) {
        if (!annotation.getName().getIdentifier().equals(name)) {
            return false;
        }
        String owner = name.equals("SpringBootApplication") ? BOOT : MODULITH;
        if (!AnnotationOrigin.matches(annotation, owner)) {
            return false;
        }
        if (annotation.getName().getQualifier().isPresent()) {
            return true;
        }
        return annotation.findCompilationUnit().stream().flatMap(unit -> unit.getImports().stream())
                .anyMatch(item -> !item.isStatic() && (item.isAsterisk()
                        ? item.getNameAsString().equals(owner)
                        : item.getNameAsString().equals(owner + "." + name)));
    }

    public static Optional<AnnotationExpr> find(NodeWithAnnotations<?> element, String name) {
        return element.getAnnotations().stream().filter(annotation -> matches(annotation, name)).findFirst();
    }

    public static Optional<AnnotationExpr> declaration(SourceFile file, String name) {
        Optional<AnnotationExpr> onPackage = file.unit().getPackageDeclaration()
                .flatMap(element -> find(element, name));
        if (onPackage.isPresent()) {
            return onPackage;
        }
        return file.unit().getTypes().stream()
                .filter(type -> name.equals("ApplicationModule") || find(type, "PackageInfo").isPresent()
                        || find(type, "ApplicationModule").isPresent())
                .flatMap(type -> find(type, name).stream())
                .findFirst();
    }

    public static String namespace(SourceFile file) {
        return file.unit().getPackageDeclaration().map(declaration -> declaration.getNameAsString()).orElse("");
    }

    public static String lastPart(String name) {
        return name.substring(name.lastIndexOf('.') + 1);
    }

    public static boolean present(AnnotationExpr annotation, String name) {
        return annotation.isNormalAnnotationExpr() && annotation.asNormalAnnotationExpr().getPairs().stream()
                .anyMatch(pair -> pair.getNameAsString().equals(name));
    }

    public static boolean enabled(AnnotationExpr annotation, String name, boolean defaultValue) {
        return AnnotationValues.expressions(annotation, Set.of(name)).stream().filter(Expression::isBooleanLiteralExpr)
                .map(value -> value.asBooleanLiteralExpr().getValue()).findFirst().orElse(defaultValue);
    }

    public static Optional<Set<String>> values(AnnotationExpr annotation, ProjectClasses classes, String... names) {
        Set<String> result = new LinkedHashSet<>();
        for (Expression expression : AnnotationValues.expressions(annotation, Set.of(names))) {
            Optional<String> value = AnnotationValues.text(expression, classes);
            if (value.isEmpty()) {
                return Optional.empty();
            }
            result.add(value.get().trim());
        }
        return Optional.of(Set.copyOf(result));
    }

    public static Set<String> interfaces(AnnotationExpr annotation, String pack, ProjectClasses classes) {
        Optional<Set<String>> names = values(annotation, classes, "value", "name");
        if (names.isEmpty()) {
            return Set.of("*");
        }
        return names.get().isEmpty() ? Set.of(lastPart(pack)) : names.get();
    }

    public static boolean open(AnnotationExpr annotation) {
        return AnnotationValues.expressions(annotation, Set.of("type")).stream()
                .map(expression -> lastPart(expression.toString()))
                .anyMatch(type -> type.equals("OPEN"));
    }
}
