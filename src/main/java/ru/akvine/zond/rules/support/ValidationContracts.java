package ru.akvine.zond.rules.support;

import com.github.javaparser.ast.body.AnnotationDeclaration;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.TypeDeclaration;
import com.github.javaparser.ast.expr.AnnotationExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.type.Type;
import ru.akvine.zond.loaders.ProjectDeclarations;
import ru.akvine.zond.rules.support.ValidationProperty.Target;

import java.util.ArrayDeque;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Ограничения, которые реально обходит Bean Validation для одной группы. Кеш живёт один проход правила. */
public final class ValidationContracts {
    public record Step(TypeDeclaration<?> owner, ValidationGroups groups) {
    }

    private final ProjectClasses classes;
    private final Map<TypeDeclaration<?>, List<ValidationProperty>> properties = new IdentityHashMap<>();
    private final Map<ValidationProperty, List<Target>> targets = new IdentityHashMap<>();
    private final Map<TypeDeclaration<?>, Map<ValidationGroups, Boolean>> constrained = new IdentityHashMap<>();

    public ValidationContracts(ProjectClasses classes) {
        this.classes = classes;
    }

    public List<ValidationProperty> properties(TypeDeclaration<?> owner) {
        return properties.computeIfAbsent(owner, ValidationProperty::of);
    }

    public List<Target> targets(ValidationProperty property) {
        return targets.computeIfAbsent(property, value -> value.targets(classes));
    }

    public boolean constrained(TypeDeclaration<?> owner, ValidationGroups groups) {
        return constrained.computeIfAbsent(owner, ignored -> new HashMap<>())
                .computeIfAbsent(groups, selected -> reachable(owner, selected));
    }

    public boolean reachable(TypeDeclaration<?> owner, ValidationGroups groups) {
        Deque<Step> work = new ArrayDeque<>();
        Map<TypeDeclaration<?>, Set<ValidationGroups>> visited = new IdentityHashMap<>();
        work.add(new Step(owner, groups));
        while (!work.isEmpty()) {
            Step current = work.removeFirst();
            TypeDeclaration<?> type = current.owner();
            ValidationGroups active = current.groups();
            if (!visited.computeIfAbsent(type, ignored -> new HashSet<>()).add(active)) {
                continue;
            }
            if (direct(type, active)) {
                return true;
            }
            for (TypeDeclaration<?> parent : ProjectDeclarations.of(type).ancestors(type)) {
                work.addLast(new Step(parent, active));
            }
            for (ValidationProperty property : properties(type)) {
                for (Target target : targets(property)) {
                    if (target.cascaded()) {
                        work.addLast(new Step(target.declaration(), target.groups(active)));
                    }
                }
            }
        }
        return false;
    }

    public boolean direct(TypeDeclaration<?> owner, ValidationGroups selected) {
        ValidationGroups groups = selected.localTo(owner);
        if (has(owner.getAnnotations(), groups)) {
            return true;
        }
        for (ValidationProperty property : properties(owner)) {
            if (has(property.annotations().getAnnotations(), groups) || annotatedType(property.type(), groups)) {
                return true;
            }
        }
        for (MethodDeclaration method : owner.getMethods()) {
            if (getter(method) && (has(method.getAnnotations(), groups) || annotatedType(method.getType(), groups))) {
                return true;
            }
        }
        return false;
    }

    public static boolean getter(MethodDeclaration method) {
        if (method.isStatic() || method.getType().isVoidType() || !method.getParameters().isEmpty()) {
            return false;
        }
        String name = method.getNameAsString();
        return name.startsWith("get") && name.length() > 3
                || name.startsWith("is") && name.length() > 2 && method.getType().asString().equals("boolean");
    }

    public static boolean annotatedType(Type type, ValidationGroups groups) {
        return type.findFirst(Type.class, part -> has(part.getAnnotations(), groups)).isPresent();
    }

    public static boolean has(List<AnnotationExpr> annotations, ValidationGroups groups) {
        for (AnnotationExpr annotation : annotations) {
            if (annotation.getName().getIdentifier().equals("List")) {
                for (Expression item : AnnotationValues.expressions(annotation, Set.of("value"))) {
                    if (item instanceof AnnotationExpr nested && constraint(nested) && groups.active(nested)) {
                        return true;
                    }
                }
            } else if (constraint(annotation) && groups.active(annotation)) {
                return true;
            }
        }
        return false;
    }

    public static boolean constraint(AnnotationExpr annotation) {
        ProjectDeclarations declarations = ProjectDeclarations.of(annotation);
        String name = annotation.getName().getIdentifier();
        if (declarations.declaresAnnotation(name)) {
            AnnotationDeclaration declaration = declarations.annotation(annotation).orElse(null);
            if (declaration != null) {
                return Annotations.find(declaration, "Constraint").filter(Constraints::isBeanValidation).isPresent();
            }
        }
        if (Constraints.isConstraint(annotation)) {
            return true;
        }
        // Сохраняем поддержку внешнего @ValidPhone при неполном наборе исходников.
        return name.startsWith("Valid") && name.length() > 5 && !name.equals(Constraints.VALIDATED)
                && !name.equals("Validation") && !name.equals("Validator");
    }
}
