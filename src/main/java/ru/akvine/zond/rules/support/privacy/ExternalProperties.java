package ru.akvine.zond.rules.support.privacy;

import com.github.javaparser.ast.body.ClassOrInterfaceDeclaration;
import com.github.javaparser.ast.body.FieldDeclaration;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.TypeDeclaration;
import com.github.javaparser.ast.expr.AssignExpr;
import com.github.javaparser.ast.expr.MethodCallExpr;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.rules.support.Annotations;
import ru.akvine.zond.rules.support.DeclaredMembers;
import ru.akvine.zond.rules.support.JacksonProperties;
import ru.akvine.zond.rules.support.ProtectedProperties.Assigned;
import ru.akvine.zond.rules.support.TestClasses;
import ru.akvine.zond.rules.support.ValidationProperty;
import ru.akvine.zond.rules.support.privacy.DiagnosticFlow.RenderFormat;
import ru.akvine.zond.rules.support.routes.RequestModels;

import java.util.ArrayList;
import java.util.EnumMap;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;

/** Заполнение DTO вне явных присваиваний Java. Проверяется только при наличии доказанной маскировки. */
public final class ExternalProperties {
    private static final int MAX_DEPTH = 24;
    private static final int MAX_SPECIALIZATIONS = 32;
    private final Map<TypeDeclaration<?>, Map<String, Assigned>> fields;
    private final Map<RenderFormat, Map<TypeDeclaration<?>, List<RenderShape>>> visited =
            new EnumMap<>(RenderFormat.class);

    public ExternalProperties(Map<TypeDeclaration<?>, Map<String, Assigned>> fields) {
        this.fields = fields;
    }

    public void apply(List<SourceFile> sources) {
        if (fields.values().stream().noneMatch(assignments -> assignments.containsValue(Assigned.PROTECTED))) {
            return;
        }
        RequestModels requests = RequestModels.of(sources);
        fields.forEach((type, assignments) -> {
            if (assignments.containsValue(Assigned.PROTECTED) && !requests.routes(type).isEmpty()) {
                for (ValidationProperty property : ValidationProperty.of(type)) {
                    if (assignments.get(property.name()) == Assigned.PROTECTED
                            && requests.routes(type).stream().anyMatch(route ->
                            route.accepts(type, property.annotations(), property.name())
                                    && (!route.json() || !protectingSetter(property)))) {
                        assignments.replace(property.name(), Assigned.PLAIN);
                    }
                }
            }
        });
        for (SourceFile source : sources) {
            for (TypeDeclaration<?> owner : source.nodesOf(TypeDeclaration.class)) {
                if (Annotations.has(owner, "ConfigurationProperties") && !TestClasses.isInside(owner)) {
                    visit(RenderShape.model(owner), RenderFormat.TEXT, 0);
                }
            }
            for (MethodCallExpr call : source.nodesOf(MethodCallExpr.class)) {
                JsonReaders.Input input = JsonReaders.input(call);
                if (input != null) {
                    visit(input.shape(), input.format(), 0);
                }
            }
        }
    }

    public void visit(RenderShape shape, RenderFormat format, int depth) {
        if (depth > MAX_DEPTH || shape == RenderShape.UNKNOWN) {
            return;
        }
        TypeDeclaration<?> type = shape.declaration();
        if (type == null) {
            for (RenderShape element : shape.arguments()) {
                visit(element, format, depth + 1);
            }
            return;
        }
        if (!firstVisit(shape, format)) {
            return;
        }
        Map<String, RenderShape> bindings = shape.bindings();
        if (type instanceof ClassOrInterfaceDeclaration declaration) {
            declaration.getExtendedTypes().forEach(parent ->
                    visit(RenderShapes.of(parent, bindings), format, depth + 1));
        }
        Map<String, Assigned> assignments = fields.get(type);
        for (ValidationProperty property : ValidationProperty.of(type)) {
            if (!accepted(property, format)) {
                continue;
            }
            if (assignments != null && assignments.get(property.name()) == Assigned.PROTECTED
                    && (format != RenderFormat.JACKSON || !protectingSetter(property))) {
                assignments.put(property.name(), Assigned.PLAIN);
            }
            visit(RenderShapes.of(property.type(), bindings), format, depth + 1);
        }
    }

    public boolean firstVisit(RenderShape shape, RenderFormat format) {
        List<RenderShape> shapes = visited.computeIfAbsent(format, ignored -> new IdentityHashMap<>())
                .computeIfAbsent(shape.declaration(), ignored -> new ArrayList<>());
        if (shapes.size() >= MAX_SPECIALIZATIONS || shapes.stream().anyMatch(shape::same)) {
            return false;
        }
        shapes.add(shape);
        return true;
    }

    /** Проверяем фактическую запись в сеттере. Gson, в отличие от Jackson, обходит этот метод. */
    public static boolean protectingSetter(ValidationProperty property) {
        TypeDeclaration<?> owner = property.owner();
        String name = property.name();
        String setter = "set" + Character.toUpperCase(name.charAt(0)) + name.substring(1);
        List<MethodDeclaration> candidates = DeclaredMembers.of(owner).methods(setter);
        if (candidates.size() != 1 || owner.getConstructors().stream()
                .anyMatch(ctor -> JacksonProperties.annotation(ctor, "JsonCreator").isPresent())) {
            return false;
        }
        MethodDeclaration method = candidates.getFirst();
        if (method.isStatic() || method.getParameters().size() != 1 || method.getBody().isEmpty()
                || method.getBody().get().getStatements().size() != 1 || JacksonProperties.ignored(method)
                || !method.isPublic() && !JacksonProperties.explicit(method, JacksonProperties.Direction.INPUT)) {
            return false;
        }
        AssignExpr write = InstanceValues.assignment(method.getBody().get().getStatement(0));
        return write != null && write.getTarget().asFieldAccessExpr().getNameAsString().equals(name)
                && new ProtectionProof().classify(write.getValue()) == Assigned.PROTECTED;
    }

    public static boolean accepted(ValidationProperty property, RenderFormat format) {
        return switch (format) {
            case GSON -> !(property.annotations() instanceof FieldDeclaration field && field.isTransient());
            case JACKSON -> !JacksonProperties.hidden(property.owner(), property.annotations(), property.name(),
                    JacksonProperties.Direction.INPUT);
            case TEXT -> true;
        };
    }
}
