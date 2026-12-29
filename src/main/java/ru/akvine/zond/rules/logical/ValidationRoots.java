package ru.akvine.zond.rules.logical;

import com.github.javaparser.ast.body.ClassOrInterfaceDeclaration;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.Parameter;
import com.github.javaparser.ast.body.TypeDeclaration;
import com.github.javaparser.ast.type.ClassOrInterfaceType;
import ru.akvine.zond.loaders.ProjectDeclarations;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.rules.support.Annotations;
import ru.akvine.zond.rules.support.Constraints;
import ru.akvine.zond.rules.support.Handlers;
import ru.akvine.zond.rules.support.ProjectClasses;
import ru.akvine.zond.rules.support.ValidationContracts;
import ru.akvine.zond.rules.support.ValidationGroups;
import ru.akvine.zond.rules.support.ValidationProperty;
import ru.akvine.zond.rules.support.ValidationProperty.Target;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.IdentityHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

public final class ValidationRoots {
    public record Route(ValidationGroups groups, boolean active) {
    }

    public record Visit(TypeDeclaration<?> owner, Route route) {
    }

    private static final Set<String> REQUEST = Set.of("RequestBody", "ModelAttribute", "RequestPart", "Payload");
    private final Map<TypeDeclaration<?>, List<Parameter>> roots = new IdentityHashMap<>();
    private final Map<TypeDeclaration<?>, Set<Route>> reachable = new IdentityHashMap<>();
    private final ValidationContracts contracts;
    private boolean annotatedInput;

    public ValidationRoots(List<SourceFile> files) {
        ProjectClasses classes = ProjectClasses.of(files);
        contracts = new ValidationContracts(classes);
        Deque<Visit> work = new ArrayDeque<>();
        for (SourceFile source : files) {
            for (Parameter parameter : source.nodesOf(Parameter.class)) {
                if (!(parameter.getParentNode().orElse(null) instanceof MethodDeclaration method)
                        || !Constraints.cascaded(parameter) && !Annotations.has(parameter, Constraints.VALIDATED)
                        || method.getParentNode().orElse(null) instanceof ClassOrInterfaceDeclaration owner
                        && Handlers.isClient(owner)) {
                    continue;
                }
                annotatedInput = true;
                Route route = new Route(ValidationGroups.requested(parameter), isActive(parameter));
                for (ClassOrInterfaceType candidate : parameter.getType().findAll(ClassOrInterfaceType.class)) {
                    classes.resolveType(candidate).ifPresent(type -> {
                        roots.computeIfAbsent(type, ignored -> new ArrayList<>()).add(parameter);
                        work.add(new Visit(type, route));
                    });
                }
            }
        }
        collect(work);
    }

    public static boolean isActive(Parameter parameter) {
        return Annotations.hasAny(parameter, REQUEST)
                || parameter.getParentNode().orElse(null) instanceof MethodDeclaration method
                && method.getParentNode().orElse(null) instanceof TypeDeclaration<?> type
                && (Constraints.validated(type) || Annotations.hasAny(type, Set.of("RestController", "Controller")));
    }

    public boolean candidate(TypeDeclaration<?> type) {
        return annotatedInput ? reachable.containsKey(type) : contracts.direct(type, ValidationGroups.defaults());
    }

    public List<Parameter> entries(TypeDeclaration<?> type) {
        return roots.getOrDefault(type, List.of());
    }

    public List<ValidationProperty> properties(TypeDeclaration<?> type) {
        return contracts.properties(type);
    }

    public List<Target> targets(ValidationProperty property) {
        return contracts.targets(property);
    }

    public Route affected(ValidationProperty property, Target target) {
        if (!annotatedInput) {
            ValidationGroups defaults = ValidationGroups.defaults();
            return contracts.constrained(target.declaration(), defaults) ? new Route(defaults, true) : null;
        }
        Route affected = null;
        for (Route route : reachable.getOrDefault(property.owner(), Set.of())) {
            if (contracts.constrained(target.declaration(), target.groups(route.groups()))) {
                if (route.active()) {
                    return route;
                }
                affected = route;
            }
        }
        return affected;
    }

    public void collect(Deque<Visit> work) {
        while (!work.isEmpty()) {
            Visit next = work.removeFirst();
            TypeDeclaration<?> type = next.owner();
            Route route = next.route();
            if (!reachable.computeIfAbsent(type, ignored -> new LinkedHashSet<>()).add(route)) {
                continue;
            }
            for (TypeDeclaration<?> parent : ProjectDeclarations.of(type).ancestors(type)) {
                work.addLast(new Visit(parent, route));
            }
            for (ValidationProperty property : properties(type)) {
                for (Target target : targets(property)) {
                    ValidationGroups groups = target.groups(route.groups());
                    work.addLast(new Visit(target.declaration(), new Route(groups, route.active() && target.cascaded())));
                }
            }
        }
    }
}
