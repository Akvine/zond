package ru.akvine.zond.rules.support.routes;

import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.Parameter;
import com.github.javaparser.ast.expr.AnnotationExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.type.Type;
import ru.akvine.zond.rules.support.AnnotationOrigin;
import ru.akvine.zond.rules.support.AnnotationValues;
import ru.akvine.zond.rules.support.Annotations;
import ru.akvine.zond.rules.support.ConstantValues;
import ru.akvine.zond.rules.support.LibraryTypes;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.Mappings;
import ru.akvine.zond.rules.support.ProjectClasses;
import ru.akvine.zond.rules.support.Queries;

import java.util.List;
import java.util.Optional;
import java.util.Set;

/** Разделяет именованные значения Spring MVC и захват всей карты параметров. */
public final class RouteParameter {
    private static final Set<String> REQUEST_VALUES = Set.of("RequestParam", "RequestHeader", "CookieValue",
            "PathVariable", "MatrixVariable", "RequestAttribute", "SessionAttribute", "RequestPart", "RequestBody");
    private static final Set<String> MAPS = Set.of("Map", "HashMap", "LinkedHashMap", "TreeMap", "SortedMap");

    private RouteParameter() {
    }

    public static boolean spring(AnnotationExpr annotation) {
        return AnnotationOrigin.matches(annotation, "org.springframework.web.bind.annotation");
    }

    public static boolean frameworkOptional(Parameter parameter) {
        return Annotations.find(parameter, REQUEST_VALUES).filter(RouteParameter::spring).isPresent()
                && parameter.getParentNode().filter(MethodDeclaration.class::isInstance)
                .map(MethodDeclaration.class::cast).flatMap(Mappings::find).isPresent();
    }

    public static boolean optional(Parameter parameter, AnnotationExpr annotation) {
        return Annotations.has(parameter, "Nullable")
                || parameter.getType().getAnnotations().stream()
                .anyMatch(item -> item.getName().getIdentifier().equals("Nullable"))
                || javaUtil(parameter.getType(), "Optional")
                || Queries.member(annotation, "required").flatMap(ConstantValues::condition)
                .filter(Boolean.FALSE::equals).isPresent();
    }

    public static boolean required(Parameter parameter, AnnotationExpr annotation) {
        Optional<Expression> flag = Queries.member(annotation, "required");
        return !optional(parameter, annotation)
                && (flag.isEmpty() || ConstantValues.condition(flag.get()).orElse(false));
    }

    public static Optional<String> name(Parameter parameter, AnnotationExpr annotation, ProjectClasses classes) {
        List<Expression> names = AnnotationValues.expressions(annotation, Set.of("name", "value"));
        String explicit = "";
        for (Expression expression : names) {
            Optional<String> text = Mappings.literal(expression, classes);
            if (text.isEmpty() || Mappings.dynamic(text.get())) {
                return Optional.empty();
            }
            if (!text.get().isEmpty()) {
                if (!explicit.isEmpty() && !explicit.equals(text.get())) {
                    return Optional.empty();
                }
                explicit = text.get();
            }
        }
        if (!explicit.isEmpty()) {
            return Optional.of(explicit);
        }
        Type type = parameter.getType();
        String simple = LocalTypes.typeName(type);
        if (MAPS.contains(simple) && javaUtil(type, simple)) {
            return Optional.empty();
        }
        return Optional.of(parameter.getNameAsString());
    }

    private static boolean javaUtil(Type type, String simple) {
        if (!type.isClassOrInterfaceType() || !type.asClassOrInterfaceType().getNameAsString().equals(simple)) {
            return false;
        }
        if (type.asClassOrInterfaceType().getScope().isPresent()) {
            return type.asClassOrInterfaceType().getNameWithScope().equals("java.util." + simple);
        }
        if (LibraryTypes.isType(type, "java.util." + simple)) {
            return true;
        }
        return type.findCompilationUnit().filter(unit -> unit.getImports().stream()
                        .noneMatch(item -> item.getNameAsString().endsWith("." + simple)))
                .filter(unit -> unit.getTypes().stream().noneMatch(local -> local.getNameAsString().equals(simple)))
                .isPresent();
    }
}
