package ru.akvine.zond.rules.support;

import com.github.javaparser.ast.body.ClassOrInterfaceDeclaration;
import com.github.javaparser.ast.expr.AnnotationExpr;
import com.github.javaparser.ast.expr.BinaryExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MemberValuePair;
import com.github.javaparser.ast.nodeTypes.NodeWithAnnotations;
import lombok.experimental.UtilityClass;
import ru.akvine.zond.loaders.ProjectDeclarations;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * Аннотации Spring MVC, которые связывают метод с адресом: @GetMapping, @RequestMapping и подобные
 */
@UtilityClass
public class Mappings {
    private static final String REQUEST_MAPPING = "RequestMapping";
    private static final String VALUE = "value";
    private static final String PATH = "path";
    private static final String METHOD = "method";

    // Аннотация -> HTTP-метод; у @RequestMapping он задается отдельно
    private static final Map<String, String> HTTP_METHODS = Map.of(
            "GetMapping", "GET",
            "PostMapping", "POST",
            "PutMapping", "PUT",
            "DeleteMapping", "DELETE",
            "PatchMapping", "PATCH");

    /**
     * @return аннотация адреса на узле: @GetMapping и подобные либо составная аннотация проекта, которая несет
     * одну из них ({@code @AnonymousGetMapping("/code")}, объявленная с {@code @RequestMapping(method = GET)})
     */
    public Optional<AnnotationExpr> find(NodeWithAnnotations<?> node) {
        for (AnnotationExpr annotation : node.getAnnotations()) {
            if (isMapping(annotation)) {
                return Optional.of(annotation);
            }
        }
        for (AnnotationExpr annotation : node.getAnnotations()) {
            if (carried(annotation).isPresent()) {
                return Optional.of(annotation);
            }
        }
        return Optional.empty();
    }

    public boolean isMapping(AnnotationExpr annotation) {
        return (REQUEST_MAPPING.equals(name(annotation)) || HTTP_METHODS.containsKey(name(annotation)))
                && AnnotationOrigin.matches(annotation, "org.springframework.web.bind.annotation");
    }

    // Аннотация адреса, которую несет составная аннотация проекта: в ней записан HTTP-метод
    private Optional<AnnotationExpr> carried(AnnotationExpr annotation) {
        if (isMapping(annotation)) {
            return Optional.empty();
        }
        ProjectDeclarations declarations = ProjectDeclarations.of(annotation);
        if (!declarations.declaresAnnotation(name(annotation))) {
            return Optional.empty();
        }
        return declarations.metaAnnotations(annotation).stream().filter(Mappings::isMapping).findFirst();
    }

    public boolean declaresRoute(AnnotationExpr annotation) {
        return isMapping(annotation) || carried(annotation).isPresent();
    }

    public boolean isRequestMapping(AnnotationExpr annotation) {
        return REQUEST_MAPPING.equals(name(annotation));
    }

    /**
     * @return GET, POST и т.д.; пустая строка, если у @RequestMapping метод не задан
     */
    public String httpMethod(AnnotationExpr annotation) {
        Set<String> alternatives = methods(annotation);
        return alternatives.size() == 1 ? alternatives.iterator().next() : "";
    }

    /**
     * @return адреса из value / path; если адрес не задан - один пустой
     */
    public List<String> paths(AnnotationExpr annotation) {
        List<String> paths = new ArrayList<>();
        Optional<Expression> value = pathValue(annotation);
        value.ifPresent(expression -> {
            if (expression.isArrayInitializerExpr()) {
                expression.asArrayInitializerExpr().getValues()
                        .forEach(item -> literal(item, null).ifPresent(paths::add));
            } else {
                literal(expression, null).ifPresent(paths::add);
            }
        });
        return paths.isEmpty() ? List.of("") : paths;
    }

    /**
     * @return адреса для сравнения обработчиков между собой: известный текст, а вместо адреса из константы
     * (Constants.A2A.ADMIN_PATH, BASE + "/nodes") - само выражение в угловых скобках. Одна и та же константа
     * дает один и тот же адрес, а разные константы не сливаются в пустой адрес "/"
     */
    public List<String> pathKeys(AnnotationExpr annotation) {
        return pathKeys(annotation, null);
    }

    public List<String> pathKeys(AnnotationExpr annotation, ProjectClasses classes) {
        Optional<Expression> value = pathValue(annotation);
        if (value.isEmpty()) {
            return List.of("");
        }
        List<Expression> items = value.get().isArrayInitializerExpr()
                ? value.get().asArrayInitializerExpr().getValues()
                : List.of(value.get());
        List<String> keys = items.stream()
                .map(item -> pathKey(item, classes))
                .toList();
        return keys.isEmpty() ? List.of("") : keys;
    }

    /**
     * Адрес строкой либо, если он задан константой, ее значение: static final String PATH = "/auth/ott" в том же
     * файле вычисляется. Константа, значения которой не видно, остается именем, и к имени без класса (PATH)
     * добавляется класс, где оно записано: у двух классов свои PATH - это два разных адреса
     */
    private String pathKey(Expression item, ProjectClasses classes) {
        Optional<String> text = literal(item, classes);
        if (text.isPresent()) {
            return text.get();
        }
        String owner = "";
        if (item.isNameExpr()) {
            Optional<ClassOrInterfaceDeclaration> type = item.findAncestor(ClassOrInterfaceDeclaration.class);
            owner = type.isPresent() ? type.get().getNameAsString() + "." : "";
        }
        return "<" + owner + item + ">";
    }

    public Optional<String> literal(Expression value, ProjectClasses classes) {
        return literal(Nodes.unwrap(value), classes, 0);
    }

    private Optional<String> literal(Expression value, ProjectClasses classes, int depth) {
        Optional<String> local = StringLiterals.textOf(value)
                .or(() -> ConstantValues.evaluate(value).filter(String.class::isInstance).map(String.class::cast));
        if (local.isPresent() || classes == null || depth >= 16) {
            return local;
        }
        if (value.isBinaryExpr() && value.asBinaryExpr().getOperator() == BinaryExpr.Operator.PLUS) {
            BinaryExpr sum = value.asBinaryExpr();
            Optional<String> left = literal(Nodes.unwrap(sum.getLeft()), classes, depth + 1);
            return left.flatMap(prefix -> literal(Nodes.unwrap(sum.getRight()), classes, depth + 1)
                    .map(suffix -> prefix + suffix));
        }
        return AnnotationValues.text(value, classes);
    }

    public boolean hasUnknownPath(AnnotationExpr annotation) {
        return pathKeys(annotation).stream().anyMatch(Mappings::dynamic);
    }

    public boolean dynamic(String path) {
        return path.contains("${") || path.contains("#{") || path.contains("<") && path.contains(">");
    }

    public Set<String> methods(AnnotationExpr annotation) {
        String shortcut = HTTP_METHODS.get(name(annotation));
        if (shortcut != null) {
            return Set.of(shortcut);
        }
        Set<String> methods = new LinkedHashSet<>();
        for (Expression item : attributes(annotation, METHOD)) {
            String method = item.toString();
            methods.add(method.substring(method.lastIndexOf('.') + 1));
        }
        return Set.copyOf(methods);
    }

    public List<Expression> attributes(AnnotationExpr annotation, String name) {
        Optional<Expression> configured = member(annotation, Set.of(name));
        if (configured.isEmpty()) {
            return carried(annotation).map(parent -> attributes(parent, name)).orElse(List.of());
        }
        Expression value = configured.get();
        return value.isArrayInitializerExpr() ? value.asArrayInitializerExpr().getValues() : List.of(value);
    }

    // Адрес записан на самой аннотации; у составной без адреса он может быть задан в ее объявлении
    private Optional<Expression> pathValue(AnnotationExpr annotation) {
        Optional<Expression> own = annotation.isSingleMemberAnnotationExpr()
                ? Optional.of(annotation.asSingleMemberAnnotationExpr().getMemberValue())
                : member(annotation, Set.of(VALUE)).filter(Mappings::configured)
                .or(() -> member(annotation, Set.of(PATH)).filter(Mappings::configured));
        return own.isPresent() ? own : carried(annotation).flatMap(Mappings::pathValue);
    }

    private boolean configured(Expression value) {
        return !value.isArrayInitializerExpr() || !value.asArrayInitializerExpr().getValues().isEmpty();
    }

    public boolean hasMember(AnnotationExpr annotation, Set<String> names) {
        return member(annotation, names).isPresent();
    }

    private Optional<Expression> member(AnnotationExpr annotation, Set<String> names) {
        if (!annotation.isNormalAnnotationExpr()) {
            return Optional.empty();
        }
        return annotation.asNormalAnnotationExpr().getPairs().stream()
                .filter(pair -> names.contains(pair.getNameAsString()))
                .map(MemberValuePair::getValue)
                .findFirst();
    }

    private String name(AnnotationExpr annotation) {
        return annotation.getName().getIdentifier();
    }
}
