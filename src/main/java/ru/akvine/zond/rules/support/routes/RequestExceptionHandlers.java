package ru.akvine.zond.rules.support.routes;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.ClassOrInterfaceDeclaration;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.expr.AnnotationExpr;
import com.github.javaparser.ast.expr.ClassExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.type.ClassOrInterfaceType;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.rules.support.AnnotationOrigin;
import ru.akvine.zond.rules.support.AnnotationValues;
import ru.akvine.zond.rules.support.Annotations;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.Mappings;
import ru.akvine.zond.rules.support.ProjectClasses;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/** Область действия обработчика определяется точкой входа, включая её предков и пакет. */
public final class RequestExceptionHandlers {
    private static final String WEB = "org.springframework.web.bind.annotation";
    private static final Set<String> ADVICE = Set.of("ControllerAdvice", "RestControllerAdvice");
    private static final Set<String> CONTROLLER = Set.of("Controller", "RestController");
    private static final Set<String> JAX_METHOD = Set.of("GET", "POST", "PUT", "DELETE", "PATCH", "HEAD", "OPTIONS");
    private static final Set<String> PACKAGE = Set.of("value", "basePackages");
    private static final Set<String> GENERAL = Set.of("Exception", "RuntimeException", "Throwable");

    private final Map<String, List<Handler>> byException = new HashMap<>();
    private final Set<String> mappers = new HashSet<>();
    private final ProjectClasses classes;

    public record Handler(ClassOrInterfaceDeclaration owner, Optional<AnnotationExpr> advice) {
    }

    public RequestExceptionHandlers(List<SourceFile> sources, ProjectClasses classes) {
        this.classes = classes;
        for (SourceFile source : sources) {
            for (AnnotationExpr annotation : source.nodesOf(AnnotationExpr.class)) {
                if (annotation.getName().getIdentifier().equals("ExceptionHandler")
                        && AnnotationOrigin.matches(annotation, WEB)) {
                    index(annotation);
                }
            }
            for (ClassOrInterfaceDeclaration type : source.nodesOf(ClassOrInterfaceDeclaration.class)) {
                type.getImplementedTypes().stream()
                        .filter(base -> base.getNameAsString().equals("ExceptionMapper"))
                        .flatMap(base -> base.getTypeArguments().stream().flatMap(List::stream))
                        .forEach(exception -> mappers.add(LocalTypes.typeName(exception)));
            }
        }
    }

    public boolean covers(MethodDeclaration method, Set<String> exceptions) {
        ClassOrInterfaceDeclaration owner = method.findAncestor(ClassOrInterfaceDeclaration.class).orElse(null);
        if (owner == null) {
            return false;
        }
        if (Annotations.hasAny(method, JAX_METHOD) || Annotations.has(owner, "Path")) {
            return exceptions.stream().anyMatch(exception -> !GENERAL.contains(exception) && mappers.contains(exception));
        }
        if (Mappings.find(method).isEmpty() && !Annotations.hasAny(owner, CONTROLLER)) {
            return false;
        }
        if (exceptions.stream().noneMatch(byException::containsKey)) {
            return false;
        }
        Set<ClassOrInterfaceDeclaration> types = hierarchy(owner);
        for (String exception : exceptions) {
            for (Handler handler : byException.getOrDefault(exception, List.of())) {
                if (handler.advice().isPresent() ? applies(handler.advice().get(), owner, types)
                        : types.contains(handler.owner())) {
                    return true;
                }
            }
        }
        return false;
    }

    private void index(AnnotationExpr annotation) {
        MethodDeclaration method = annotation.findAncestor(MethodDeclaration.class).orElse(null);
        ClassOrInterfaceDeclaration type = annotation.findAncestor(ClassOrInterfaceDeclaration.class).orElse(null);
        if (method == null || type == null || method.getBody().filter(body -> body.getStatements().size() == 1
                && body.getStatement(0).isThrowStmt()).isPresent()) {
            return;
        }
        Handler handler = new Handler(type, Annotations.findEffective(type, ADVICE)
                .filter(advice -> AnnotationOrigin.matches(advice, WEB)));
        Set<String> caught = new HashSet<>();
        annotation.findAll(ClassExpr.class).forEach(name -> caught.add(LocalTypes.typeName(name.getType())));
        if (caught.isEmpty()) {
            method.getParameters().forEach(parameter -> caught.add(LocalTypes.typeName(parameter.getType())));
        }
        // Общий обработчик нередко сам отвечает 500. Такое поведение не подтверждает обработку ошибки клиента.
        caught.removeAll(GENERAL);
        for (String exception : caught) {
            byException.computeIfAbsent(exception, key -> new ArrayList<>()).add(handler);
        }
    }

    private Set<ClassOrInterfaceDeclaration> hierarchy(ClassOrInterfaceDeclaration owner) {
        Set<ClassOrInterfaceDeclaration> visited = Collections.newSetFromMap(new IdentityHashMap<>());
        ArrayDeque<ClassOrInterfaceDeclaration> next = new ArrayDeque<>();
        next.add(owner);
        while (!next.isEmpty()) {
            ClassOrInterfaceDeclaration type = next.remove();
            if (visited.add(type)) {
                type.getExtendedTypes().forEach(base -> classes.resolve(base).ifPresent(next::add));
                type.getImplementedTypes().forEach(base -> classes.resolve(base).ifPresent(next::add));
            }
        }
        return visited;
    }

    // В Spring достаточно совпадения хотя бы одного из заданных селекторов.
    private boolean applies(AnnotationExpr advice, ClassOrInterfaceDeclaration owner,
                            Set<ClassOrInterfaceDeclaration> types) {
        List<Expression> packages = AnnotationValues.expressions(advice, PACKAGE);
        List<Expression> markers = AnnotationValues.expressions(advice, Set.of("basePackageClasses"));
        List<Expression> targets = AnnotationValues.expressions(advice, Set.of("assignableTypes"));
        List<Expression> annotations = AnnotationValues.expressions(advice, Set.of("annotations"));
        if (packages.isEmpty() && markers.isEmpty() && targets.isEmpty() && annotations.isEmpty()) {
            return true;
        }

        String location = packageName(owner);
        for (Expression value : packages) {
            Optional<String> prefix = AnnotationValues.text(value, classes);
            if (prefix.isEmpty() || containsPackage(prefix.get(), location)) {
                return true;
            }
        }
        for (Expression marker : markers) {
            if (classType(marker).flatMap(classes::resolveType).map(this::packageName)
                    .map(prefix -> containsPackage(prefix, location)).orElse(true)) {
                return true;
            }
        }
        for (Expression target : targets) {
            if (classType(target).flatMap(classes::resolve).filter(types::contains).isPresent()) {
                return true;
            }
        }
        for (Expression annotation : annotations) {
            if (classType(annotation).filter(name -> types.stream()
                    .anyMatch(type -> Annotations.has(type, name.getNameAsString()))).isPresent()) {
                return true;
            }
        }
        return false;
    }

    private Optional<ClassOrInterfaceType> classType(Expression expression) {
        return expression.toClassExpr().flatMap(value -> value.getType().toClassOrInterfaceType());
    }

    private String packageName(Node type) {
        return type.findCompilationUnit().flatMap(unit -> unit.getPackageDeclaration())
                .map(declaration -> declaration.getNameAsString()).orElse("");
    }

    private boolean containsPackage(String prefix, String location) {
        String name = prefix.endsWith(".") ? prefix.substring(0, prefix.length() - 1) : prefix;
        return name.isBlank() || location.equals(name) || location.startsWith(name + ".");
    }
}
