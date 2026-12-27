package ru.akvine.zond.rules.support.web;

import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.Parameter;
import com.github.javaparser.ast.body.TypeDeclaration;
import com.github.javaparser.ast.expr.AnnotationExpr;
import com.github.javaparser.ast.expr.ClassExpr;
import com.github.javaparser.ast.expr.Expression;
import ru.akvine.zond.rules.support.AnnotationValues;
import ru.akvine.zond.rules.support.Annotations;
import ru.akvine.zond.rules.support.ConstantValues;
import ru.akvine.zond.rules.support.LibraryTypes;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.Mappings;
import ru.akvine.zond.rules.support.SpringConditions;

import java.util.List;
import java.util.Set;

/** Статическая часть одного обработчика Spring. Клиентские интерфейсы и неактивные профили исключены. */
public record WebHandler(MethodDeclaration method, String verb, boolean exceptionHandler, List<String> failures,
                         AnnotationExpr annotation, Integer declared, boolean reason, boolean rest,
                         boolean statusOnMethod) {
    private static final Set<String> REST = Set.of("RestController", "RestControllerAdvice", "ResponseBody");
    private static final Set<String> STATUS = Set.of("ResponseStatus");
    private static final Set<String> EXCEPTION = Set.of("ExceptionHandler");
    private static final String ANNOTATIONS = "org.springframework.web.bind.annotation.";

    public static WebHandler of(MethodDeclaration method) {
        if (method.getBody().isEmpty() || method.getAnnotations().isEmpty()) {
            return null;
        }
        AnnotationExpr mapping = Mappings.find(method).orElse(null);
        AnnotationExpr error = Annotations.findEffective(method, EXCEPTION).orElse(null);
        if (mapping == null && error == null) {
            return null;
        }
        TypeDeclaration<?> owner = method.findAncestor(TypeDeclaration.class).orElse(null);
        if (owner == null || Annotations.has(owner, "FeignClient") || excluded(owner, method)
                || error != null && !spring(error)) {
            return null;
        }
        boolean rest = Annotations.hasAny(owner, REST) || Annotations.has(method, "ResponseBody");
        if (!rest && !Annotations.hasAny(owner, Set.of("Controller", "ControllerAdvice"))
                && !spring(mapping) && !spring(error)) {
            return null;
        }
        String verb = mapping != null ? Mappings.httpMethod(mapping) : "";
        AnnotationExpr direct = Annotations.findEffective(method, STATUS).filter(WebHandler::spring).orElse(null);
        AnnotationExpr status = direct != null ? direct : Annotations.findEffective(owner, STATUS)
                .filter(WebHandler::spring).orElse(null);
        boolean reason = status != null && AnnotationValues.expressions(status, Set.of("reason")).stream()
                .flatMap(value -> ConstantValues.evaluate(value).stream())
                .anyMatch(value -> value instanceof String text && !text.isBlank() && !text.contains("${"));
        return new WebHandler(method, verb, error != null, exceptionTypes(method, error), status, declared(status),
                reason, rest, direct != null);
    }

    private static boolean spring(AnnotationExpr annotation) {
        if (annotation == null) {
            return false;
        }
        String name = annotation.getName().getIdentifier();
        return annotation.getNameAsString().equals(ANNOTATIONS + name)
                || annotation.getNameAsString().equals(name) && LibraryTypes.compatible(annotation, name, ANNOTATIONS + name);
    }

    private static boolean excluded(TypeDeclaration<?> owner, MethodDeclaration method) {
        SpringConditions conditions = SpringConditions.forNode(method);
        return conditions.match(owner) == SpringConditions.Match.NO || conditions.match(method) == SpringConditions.Match.NO;
    }

    private static Integer declared(AnnotationExpr status) {
        if (status == null) {
            return null;
        }
        List<Expression> codes = AnnotationValues.expressions(status, Set.of("value", "code"));
        if (codes.isEmpty()) {
            return 500;
        }
        return ResponseCodes.of(codes.getFirst());
    }

    private static List<String> exceptionTypes(MethodDeclaration method, AnnotationExpr annotation) {
        if (annotation == null) {
            return List.of();
        }
        List<String> names = AnnotationValues.expressions(annotation, Set.of("value", "exception")).stream()
                .filter(ClassExpr.class::isInstance).map(ClassExpr.class::cast)
                .map(item -> LocalTypes.typeName(item.getType())).distinct().toList();
        if (!names.isEmpty()) {
            return names;
        }
        return method.getParameters().stream().map(Parameter::getType).map(LocalTypes::typeName)
                .filter(name -> name.endsWith("Exception") || name.endsWith("Error")).toList();
    }
}
