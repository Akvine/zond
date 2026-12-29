package ru.akvine.zond.rules.support.routes;

import com.github.javaparser.ast.body.ClassOrInterfaceDeclaration;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.Parameter;
import com.github.javaparser.ast.body.RecordDeclaration;
import com.github.javaparser.ast.body.TypeDeclaration;
import com.github.javaparser.ast.nodeTypes.NodeWithAnnotations;
import com.github.javaparser.ast.type.ClassOrInterfaceType;
import com.github.javaparser.ast.type.Type;
import ru.akvine.zond.loaders.ProjectDeclarations;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.rules.support.Annotations;
import ru.akvine.zond.rules.support.PerSources;
import ru.akvine.zond.rules.support.JacksonProperties;
import ru.akvine.zond.rules.support.ProjectClasses;
import ru.akvine.zond.rules.support.TestClasses;
import ru.akvine.zond.rules.support.ValidationContracts;
import ru.akvine.zond.rules.support.ValidationGroups;
import ru.akvine.zond.rules.support.ValidationProperty;

import java.util.ArrayDeque;
import java.util.Deque;
import java.util.IdentityHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Маршруты от параметров обработчиков до DTO, включая записи, интерфейсы, предков и вложенные параметры типов. */
public final class RequestModels {
    private static final PerSources<RequestModels> CACHE = new PerSources<>();
    private static final Set<String> CONTROLLERS = Set.of("Controller", "RestController");
    private static final Set<String> BINDING = Set.of("RequestBody", "ModelAttribute", "RequestPart");
    private static final Set<String> LISTENERS = Set.of(
            "KafkaListener", "RabbitListener", "JmsListener", "SqsListener", "StreamListener");
    private static final Set<String> DISPATCH = Set.of("KafkaHandler", "RabbitHandler");
    private static final Set<String> METADATA = Set.of("Header", "Headers", "DestinationVariable");

    public record Route(boolean request, boolean json, ValidationGroups groups) {
        public boolean accepts(TypeDeclaration<?> owner, NodeWithAnnotations<?> member, String name) {
            return !json || !JacksonProperties.hidden(owner, member, name, JacksonProperties.Direction.INPUT);
        }

        public Route nested(NodeWithAnnotations<?> property) {
            ValidationGroups converted = groups.converted(property);
            return converted == groups ? this : new Route(request, json, converted);
        }
    }

    public record Visit(TypeDeclaration<?> owner, Route route) {
    }

    private final ProjectClasses classes;
    private final ValidationContracts contracts;
    private final Map<TypeDeclaration<?>, Set<Route>> routes = new IdentityHashMap<>();
    private final Deque<Visit> queue = new ArrayDeque<>();
    private boolean handlers;

    public static RequestModels of(List<SourceFile> sources) {
        return CACHE.get(sources, files -> new RequestModels(ProjectClasses.of(files)));
    }

    public RequestModels(ProjectClasses classes) {
        this.classes = classes;
        this.contracts = new ValidationContracts(classes);
        for (ClassOrInterfaceDeclaration owner : classes.all()) {
            if (TestClasses.isInside(owner)) {
                continue;
            }
            if (Annotations.hasAny(owner, CONTROLLERS)) {
                handlers = true;
                controller(owner);
                for (TypeDeclaration<?> parent : ProjectDeclarations.of(owner).ancestors(owner)) {
                    controller(parent);
                }
            }
            boolean dispatch = Annotations.hasAny(owner, LISTENERS);
            for (MethodDeclaration method : owner.getMethods()) {
                if (Annotations.hasAny(method, LISTENERS) || dispatch && Annotations.hasAny(method, DISPATCH)) {
                    handlers = true;
                    for (Parameter parameter : method.getParameters()) {
                        if (!Annotations.hasAny(parameter, METADATA)) {
                            collect(parameter.getType(), new Route(false, false, ValidationGroups.requested(parameter)));
                        }
                    }
                }
            }
        }
        while (!queue.isEmpty()) {
            Visit next = queue.removeFirst();
            visit(next.owner(), next.route());
        }
    }

    public boolean handlersKnown() {
        return handlers;
    }

    public boolean empty() {
        return routes.isEmpty();
    }

    public Set<Route> routes(TypeDeclaration<?> owner) {
        return routes.getOrDefault(owner, Set.of());
    }

    public static boolean accepts(MethodDeclaration method) {
        if (TestClasses.isInside(method)) {
            return false;
        }
        if (Annotations.hasAny(method, LISTENERS) || Annotations.hasAny(method, DISPATCH)) {
            return true;
        }
        return method.getParentNode().filter(TypeDeclaration.class::isInstance)
                .map(TypeDeclaration.class::cast).filter(type -> Annotations.hasAny(type, CONTROLLERS)).isPresent()
                && (method.getParameters().stream().anyMatch(parameter -> Annotations.hasAny(parameter, BINDING))
                || method.isPublic() && Annotations.has(method, "Override"));
    }

    public void controller(TypeDeclaration<?> type) {
        for (MethodDeclaration method : type.getMethods()) {
            for (Parameter parameter : method.getParameters()) {
                if (Annotations.hasAny(parameter, BINDING)) {
                    boolean json = Annotations.has(parameter, "RequestBody") || Annotations.has(parameter, "RequestPart");
                    collect(parameter.getType(), new Route(true, json, ValidationGroups.requested(parameter)));
                }
            }
        }
    }

    public void visit(TypeDeclaration<?> owner, Route route) {
        if (!routes.computeIfAbsent(owner, ignored -> new LinkedHashSet<>()).add(route)) {
            return;
        }
        if (owner instanceof ClassOrInterfaceDeclaration declaration) {
            classes.parent(declaration).ifPresent(parent -> queue.addLast(new Visit(parent, route)));
        }
        for (ValidationProperty property : contracts.properties(owner)) {
            if (!route.accepts(owner, property.annotations(), property.name())) {
                continue;
            }
            for (ValidationProperty.Target target : contracts.targets(property)) {
                if (target.declaration() instanceof ClassOrInterfaceDeclaration type && type.isInterface()) {
                    continue;
                }
                Route nested = new Route(route.request(), route.json(), target.groups(route.groups()));
                queue.addLast(new Visit(target.declaration(), nested));
            }
        }
    }

    public void collect(Type root, Route route) {
        for (ClassOrInterfaceType type : root.findAll(ClassOrInterfaceType.class)) {
            classes.resolveType(type).filter(owner -> owner instanceof RecordDeclaration
                    || owner instanceof ClassOrInterfaceDeclaration declaration && !declaration.isInterface())
                    .ifPresent(owner -> queue.addLast(new Visit(owner, route.nested(type))));
        }
    }
}
