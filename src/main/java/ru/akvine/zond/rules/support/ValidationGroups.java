package ru.akvine.zond.rules.support;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.ClassOrInterfaceDeclaration;
import com.github.javaparser.ast.body.Parameter;
import com.github.javaparser.ast.body.TypeDeclaration;
import com.github.javaparser.ast.expr.AnnotationExpr;
import com.github.javaparser.ast.expr.ClassExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.nodeTypes.NodeWithAnnotations;
import ru.akvine.zond.loaders.ProjectDeclarations;

import java.util.HashSet;
import java.util.List;
import java.util.Set;

/** Группы Bean Validation, запрошенные одной точкой входа, с учётом наследования и групповых последовательностей. */
public record ValidationGroups(Set<String> names) {
    public static final String DEFAULT = "Default";
    private static final Set<String> VALUE = Set.of("value");

    public ValidationGroups {
        names = Set.copyOf(names);
    }

    public static ValidationGroups defaults() {
        return new ValidationGroups(Set.of(DEFAULT));
    }

    public static ValidationGroups requested(Parameter parameter) {
        List<Expression> selected = Annotations.findEffective(parameter, Set.of(Constraints.VALIDATED))
                .map(annotation -> AnnotationValues.expressions(annotation, VALUE)).orElse(List.of());
        return selected.isEmpty() ? defaults() : from(selected);
    }

    public static ValidationGroups from(List<Expression> selected) {
        Set<String> active = new HashSet<>();
        for (Expression expression : selected) {
            if (expression instanceof ClassExpr literal) {
                include(literal.getType().asString(), literal, active, 0);
            }
        }
        return active.isEmpty() ? defaults() : new ValidationGroups(active);
    }

    public static void include(String name, Node usage, Set<String> active, int depth) {
        if (depth > 12 || active.size() >= 64) {
            return;
        }
        ProjectDeclarations declarations = ProjectDeclarations.of(usage);
        TypeDeclaration<?> declaration = declarations.find(name, usage).orElse(null);
        if (!active.add(identity(name, declaration))) {
            return;
        }
        if (declaration instanceof ClassOrInterfaceDeclaration group && group.isInterface()) {
            group.getExtendedTypes().forEach(parent -> include(parent.getNameWithScope(), parent, active, depth + 1));
            Annotations.find(group, "GroupSequence").filter(Constraints::isBeanValidation).ifPresent(sequence -> {
                for (Expression member : AnnotationValues.expressions(sequence, VALUE)) {
                    if (member instanceof ClassExpr literal) {
                        include(literal.getType().asString(), member, active, depth + 1);
                    }
                }
            });
        }
    }

    public static String identity(String name, TypeDeclaration<?> declaration) {
        if (declaration != null) {
            return declaration.getFullyQualifiedName().orElse(declaration.getNameAsString());
        }
        if (name.equals("jakarta.validation.groups.Default") || name.equals("javax.validation.groups.Default")) {
            return DEFAULT;
        }
        return name;
    }

    public static String identity(ClassExpr literal) {
        String name = literal.getType().asString();
        return identity(name, ProjectDeclarations.of(literal).find(name, literal).orElse(null));
    }

    public boolean active(AnnotationExpr constraint) {
        List<Expression> groups = AnnotationValues.expressions(constraint, Set.of("groups"));
        if (groups.isEmpty()) {
            return names.contains(DEFAULT);
        }
        for (Expression group : groups) {
            if (group instanceof ClassExpr literal && names.contains(identity(literal))) {
                return true;
            }
        }
        return false;
    }

    /** Переопределение Default у класса действует только для его собственных ограничений. */
    public ValidationGroups localTo(TypeDeclaration<?> owner) {
        if (owner instanceof ClassOrInterfaceDeclaration type && type.isInterface()) {
            if (names.contains(DEFAULT) || !names.contains(identity(owner.getNameAsString(), owner))) {
                return this;
            }
            Set<String> implicit = new HashSet<>(names);
            implicit.add(DEFAULT);
            return new ValidationGroups(implicit);
        }
        if (!names.contains(DEFAULT)) {
            return this;
        }
        AnnotationExpr sequence = Annotations.find(owner, "GroupSequence")
                .filter(Constraints::isBeanValidation).orElse(null);
        if (sequence == null) {
            return this;
        }
        Set<String> local = new HashSet<>(names);
        for (Expression item : AnnotationValues.expressions(sequence, VALUE)) {
            if (item instanceof ClassExpr literal) {
                include(literal.getType().asString(), item, local, 0);
            }
        }
        return new ValidationGroups(local);
    }

    /** Конверсии на одном элементе независимы. В A → B, B → C входная A преобразуется только в B. */
    public ValidationGroups converted(NodeWithAnnotations<?> member) {
        List<ValidationConversions.Conversion> conversions = ValidationConversions.of(member);
        if (conversions.isEmpty()) {
            return this;
        }
        Set<String> updated = new HashSet<>(names);
        Set<String> added = new HashSet<>();
        for (ValidationConversions.Conversion conversion : conversions) {
            if (updated.remove(conversion.origin())) {
                ClassExpr target = conversion.destination();
                include(target.getType().asString(), target, added, 0);
            }
        }
        if (added.isEmpty()) {
            return this;
        }
        updated.addAll(added);
        return new ValidationGroups(updated);
    }
}
