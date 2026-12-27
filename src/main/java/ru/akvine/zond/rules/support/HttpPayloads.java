package ru.akvine.zond.rules.support;

import com.github.javaparser.ast.body.ClassOrInterfaceDeclaration;
import com.github.javaparser.ast.body.FieldDeclaration;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.Parameter;
import com.github.javaparser.ast.body.RecordDeclaration;
import com.github.javaparser.ast.body.TypeDeclaration;
import com.github.javaparser.ast.expr.AnnotationExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.nodeTypes.NodeWithAnnotations;
import ru.akvine.zond.loaders.ProjectDeclarations;
import ru.akvine.zond.rules.support.routes.RouteParameter;

import java.beans.Introspector;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;

/** Сравниваем только явно обязательные входные свойства известных JSON-моделей. */
public final class HttpPayloads {
    private static final Set<String> CUSTOM = Set.of("JsonAnyGetter", "JsonUnwrapped", "JsonSerialize",
            "JsonDeserialize", "JsonNaming", "JsonValue", "JsonTypeInfo", "JsonCreator", "JsonAutoDetect", "JsonView");
    private static final Set<String> NON_BODY = Set.of("RequestParam", "RequestHeader", "PathVariable",
            "MatrixVariable", "RequestAttribute", "SpringQueryMap", "QueryMap");
    private static final Set<String> NON_NULL = Set.of("NotNull", "NotEmpty", "NotBlank");

    public record Member(String name, NodeWithAnnotations<?> declaration) {
    }

    private HttpPayloads() {
    }

    public static Optional<String> mismatch(HttpContracts.Route client, HttpContracts.Route server) {
        Parameter expected = body(server.method());
        if (expected == null || customNaming(server.scan()) || customNaming(client.scan())) {
            return Optional.empty();
        }
        Parameter sent = body(client.method());
        if (sent == null) {
            boolean required = Annotations.find(expected, "RequestBody").filter(RouteParameter::spring)
                    .filter(annotation -> RouteParameter.required(expected, annotation)).isPresent();
            if (required && client.method().getParameters().stream().allMatch(p -> Annotations.hasAny(p, NON_BODY))) {
                return Optional.of("ожидает обязательное тело запроса, у клиента нет аргумента для тела");
            }
            return Optional.empty();
        }
        List<Member> incoming = shape(expected);
        List<Member> outgoing = shape(sent);
        if (incoming.isEmpty() || outgoing.isEmpty()) {
            return Optional.empty();
        }
        Set<String> provided = new HashSet<>();
        for (Member field : outgoing) {
            provided.add(field.name());
        }
        Set<String> groups = validationGroups(expected);
        for (Member field : incoming) {
            NodeWithAnnotations<?> declaration = field.declaration();
            if (provided.contains(field.name()) || Annotations.has(declaration, "JsonIgnore")) {
                continue;
            }
            boolean required = "true".equals(Evidence.annotation(declaration, "JsonProperty", "required"))
                    || declaration.getAnnotations().stream()
                            .filter(annotation -> NON_NULL.contains(annotation.getName().getIdentifier()))
                            .anyMatch(annotation -> groups(annotation, "groups").stream().anyMatch(groups::contains));
            if (!required) {
                continue;
            }
            AnnotationExpr alias = Annotations.find(declaration, "JsonAlias").orElse(null);
            if (alias != null) {
                List<String> alternatives = SpringConditions.values(alias, "value");
                if (alternatives.isEmpty() || alternatives.stream().anyMatch(provided::contains)) {
                    continue;
                }
            }
            return Optional.of("требует поле JSON '" + field.name() + "', отсутствующее в " + sent.getTypeAsString());
        }
        return Optional.empty();
    }

    public static Set<String> validationGroups(Parameter body) {
        AnnotationExpr validated = Annotations.find(body, "Validated").orElse(null);
        if (validated != null) {
            return groups(validated, "value");
        }
        return Annotations.has(body, "Valid") ? Set.of("Default") : Set.of();
    }

    public static Set<String> groups(AnnotationExpr annotation, String key) {
        List<Expression> groups = AnnotationValues.expressions(annotation, Set.of(key));
        if (groups.isEmpty()) {
            return Set.of("Default");
        }
        Set<String> names = new HashSet<>();
        for (Expression group : groups) {
            if (group.isClassExpr()) {
                String type = group.asClassExpr().getType().asString();
                names.add(type.substring(type.lastIndexOf('.') + 1));
            }
        }
        return names;
    }

    public static boolean customNaming(Review scan) {
        return scan.setting("spring.jackson.property-naming-strategy").isPresent();
    }

    public static Parameter body(MethodDeclaration method) {
        return method.getParameters().stream().filter(parameter -> Annotations.has(parameter, "RequestBody"))
                .findFirst().orElse(null);
    }

    public static List<Member> shape(Parameter body) {
        if (!body.getType().isClassOrInterfaceType() || Annotations.hasAny(body, CUSTOM)) {
            return List.of();
        }
        String name = body.getType().asClassOrInterfaceType().getNameWithScope();
        TypeDeclaration<?> type = ProjectDeclarations.of(body).find(name, body).orElse(null);
        if (type == null || Annotations.hasAny(type, CUSTOM)) {
            return List.of();
        }
        List<Member> fields = new ArrayList<>();
        if (type instanceof RecordDeclaration record) {
            for (Parameter component : record.getParameters()) {
                fields.add(member(component.getNameAsString(), component));
            }
        } else if (type instanceof ClassOrInterfaceDeclaration dto && !dto.isInterface()
                && dto.getExtendedTypes().isEmpty() && dto.getImplementedTypes().isEmpty()) {
            for (FieldDeclaration field : type.getFields()) {
                if (!field.isStatic() && !field.isTransient()) {
                    field.getVariables().forEach(variable -> fields.add(member(variable.getNameAsString(), field)));
                }
            }
        } else {
            return List.of();
        }
        for (MethodDeclaration method : type.getMethods()) {
            if (Annotations.hasAny(method, CUSTOM)) {
                return List.of();
            }
            String property = method.getNameAsString();
            if (method.isPublic() && !method.isStatic() && method.getParameters().isEmpty()
                    && (property.startsWith("get") || property.startsWith("is") || Annotations.has(method, "JsonProperty"))) {
                fields.add(member(Introspector.decapitalize(property.replaceFirst("^(get|is)", "")), method));
            }
        }
        return fields.stream().anyMatch(field -> field.name().isBlank()) ? List.of() : fields;
    }

    public static Member member(String name, NodeWithAnnotations<?> declaration) {
        if (Annotations.hasAny(declaration, CUSTOM)) {
            return new Member("", declaration);
        }
        AnnotationExpr property = Annotations.find(declaration, "JsonProperty").orElse(null);
        if (property != null) {
            if (Queries.member(property, "value").filter(value -> !value.isStringLiteralExpr()).isPresent()) {
                return new Member("", declaration);
            }
            String explicit = Evidence.member(property, "value");
            if (!explicit.isBlank()) {
                return new Member(explicit, declaration);
            }
        }
        return new Member(name, declaration);
    }
}
