package ru.akvine.zond.rules.support.routes;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.ClassOrInterfaceDeclaration;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.Parameter;
import com.github.javaparser.ast.expr.AnnotationExpr;
import ru.akvine.zond.loaders.ProjectDeclarations;
import ru.akvine.zond.rules.support.Annotations;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.Mappings;
import ru.akvine.zond.rules.support.Review;
import ru.akvine.zond.rules.support.SpringConditions;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;

/** Ограничения стандартного SpringMvcContract применяются при создании клиента, до первого HTTP-запроса. */
public final class FeignDeclarations {
    public enum Kind {
        CLASS, PATHS, METHODS, BODY, MAPS, MISSING
    }

    public record Problem(Kind kind, Node node, String message) {
    }

    private static final Set<String> DATA = Set.of("RequestBody", "Valid", "Validated", "NonNull", "Nullable",
            "NotNull", "NotEmpty", "NotBlank", "Size", "Min", "Max");
    private static final Set<String> TRANSPORT = Set.of("URI", "Options", "Pageable", "PageRequest",
            "Continuation", "Sort");
    private static final Set<String> MAPS = Set.of("Map", "HashMap", "LinkedHashMap", "TreeMap", "SortedMap",
            "MultiValueMap", "LinkedMultiValueMap", "HttpHeaders", "ConcurrentHashMap");

    private final List<Problem> problems = new ArrayList<>();

    private FeignDeclarations(Review scan) {
        SpringConditions conditions = SpringConditions.of(scan.context());
        for (ClassOrInterfaceDeclaration owner : scan.classes().all()) {
            AnnotationExpr client = FeignSettings.declaration(owner).orElse(null);
            if (client == null || conditions.match(owner) == SpringConditions.Match.NO
                    || FeignSettings.read(client, conditions, scan.classes()).custom()) {
                continue;
            }
            AnnotationExpr mapping = Mappings.find(owner).orElse(null);
            if (mapping != null) {
                add(Kind.CLASS, mapping, "Перенесите общий путь в @FeignClient(path = …). "
                        + "SpringMvcContract не принимает @RequestMapping на интерфейсе");
                continue;
            }
            for (MethodDeclaration method : owner.getMethods()) {
                if (!method.isStatic() && !method.isPrivate() && !method.isDefault() && method.getBody().isEmpty()) {
                    validate(owner, method);
                }
            }
        }
    }

    public static void inspect(Review scan, Kind kind) {
        FeignDeclarations declarations = scan.context().indexes().module(FeignDeclarations.class,
                () -> new FeignDeclarations(scan));
        for (Problem problem : declarations.problems) {
            if (problem.kind() == kind) {
                scan.report(problem.node(), problem.message());
            }
        }
    }

    private void validate(ClassOrInterfaceDeclaration owner, MethodDeclaration method) {
        AnnotationExpr mapping = Mappings.find(method).orElse(null);
        if (mapping == null) {
            if (owner.getExtendedTypes().isEmpty() && method.getAnnotations().stream()
                    .allMatch(annotation -> annotation.getName().getIdentifier().equals("Deprecated"))) {
                add(Kind.MISSING, method, "Укажите HTTP-операцию метода " + method.getNameAsString()
                        + " или реализуйте вспомогательную логику в default-методе");
            }
            return;
        }
        if (Mappings.pathKeys(mapping).size() > 1) {
            add(Kind.PATHS, mapping, "Оставьте один путь на метод клиента. Для других адресов объявите отдельные методы");
        }
        if (Mappings.attributes(mapping, "method").size() > 1) {
            add(Kind.METHODS, mapping, "SpringMvcContract допускает только один HTTP-метод на операцию");
        }
        Parameter body = null;
        Parameter query = null;
        Parameter headers = null;
        for (Parameter parameter : method.getParameters()) {
            String name = LocalTypes.typeName(parameter.getType());
            if (map(parameter, name)) {
                if (Annotations.find(parameter, "RequestHeader").filter(RouteParameter::spring).isPresent()) {
                    if (headers != null) {
                        duplicate(parameter, headers, Kind.MAPS, "карта заголовков");
                        return;
                    }
                    headers = parameter;
                    continue;
                }
                if (Annotations.find(parameter, "RequestParam").filter(RouteParameter::spring).isPresent()) {
                    if (query != null) {
                        duplicate(parameter, query, Kind.MAPS, "карта параметров");
                        return;
                    }
                    query = parameter;
                    continue;
                }
            }
            if (body(parameter, name)) {
                if (body != null) {
                    duplicate(parameter, body, Kind.BODY, "тело");
                    return;
                }
                body = parameter;
            }
        }
    }

    private boolean map(Parameter parameter, String name) {
        if (!MAPS.contains(name) || !parameter.getType().isClassOrInterfaceType()) {
            return false;
        }
        String owner = switch (name) {
            case "MultiValueMap", "LinkedMultiValueMap" -> "org.springframework.util.";
            case "HttpHeaders" -> "org.springframework.http.";
            case "ConcurrentHashMap" -> "java.util.concurrent.";
            default -> "java.util.";
        };
        String written = parameter.getType().asClassOrInterfaceType().getNameWithScope();
        if (written.contains(".")) {
            return written.equals(owner + name);
        }
        if (ProjectDeclarations.of(parameter).find(name, parameter).isPresent()) {
            return false;
        }
        return parameter.findCompilationUnit().filter(unit -> unit.getImports().stream()
                .noneMatch(item -> !item.isAsterisk() && item.getNameAsString().endsWith("." + name)
                        && !item.getNameAsString().equals(owner + name))).isPresent();
    }

    private boolean body(Parameter parameter, String name) {
        if (TRANSPORT.contains(name)) {
            return false;
        }
        return parameter.getAnnotations().stream()
                .allMatch(annotation -> DATA.contains(annotation.getName().getIdentifier()));
    }

    private void duplicate(Parameter current, Parameter first, Kind kind, String part) {
        add(kind, current, "Оба аргумента '" + first.getNameAsString() + "' и '" + current.getNameAsString()
                + "' используются как " + part + " запроса. Объедините данные или уточните назначение параметров");
    }

    private void add(Kind kind, Node node, String message) {
        problems.add(new Problem(kind, node, message));
    }
}
