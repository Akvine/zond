package ru.akvine.zond.rules.performance;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.ClassOrInterfaceDeclaration;
import com.github.javaparser.ast.body.ConstructorDeclaration;
import com.github.javaparser.ast.body.TypeDeclaration;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.AssignExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.nodeTypes.NodeWithAnnotations;
import ru.akvine.zond.rules.support.Annotations;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.Nodes;
import ru.akvine.zond.rules.support.ProjectClasses;
import ru.akvine.zond.rules.support.QueryRead;
import ru.akvine.zond.rules.support.SpringBeans;
import ru.akvine.zond.rules.support.SpringDataTypes;

import java.util.IdentityHashMap;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/** Два сервиса могут читать через разные поля одного Spring Data бина. Одного совпадения типов мало. */
public final class RepositoryBindings {
    private static final Set<String> QUALIFIERS = Set.of("Qualifier", "Named");
    private final Map<Node, Optional<ReadValue>> fields = new IdentityHashMap<>();
    private final ProjectClasses classes;
    private SpringBeans.Factories factories;

    public RepositoryBindings(ProjectClasses classes) {
        this.classes = classes;
    }

    public Optional<ReadValue> shared(Expression scope) {
        Expression reference = LocalTypes.aliasReference(scope);
        if (!(LocalTypes.findDeclaration(reference).orElse(null) instanceof VariableDeclarator field)) {
            return Optional.empty();
        }
        return fields.computeIfAbsent(field, ignored -> identify(reference));
    }

    public Optional<ReadValue> identify(Expression scope) {
        SpringBeans.InjectionPoint point = SpringBeans.injectionPoint(scope).orElse(null);
        if (point == null || !SpringDataTypes.declaration(point.variable())) {
            return Optional.empty();
        }
        TypeDeclaration<?> repository = QueryRead.owner(scope);
        if (!(repository instanceof ClassOrInterfaceDeclaration type) || !type.isInterface()
                || Annotations.hasAny(type, Set.of("NoRepositoryBean", "Scope"))
                || !classes.hierarchy().children(type).isEmpty()) {
            return Optional.empty();
        }
        NodeWithAnnotations<?> injection = point.annotations();
        if (Annotations.hasAny(injection, Set.of("Resource", "Value")) || reassigned(point)) {
            return Optional.empty();
        }
        Optional<String> qualifier = SpringBeans.annotationName(injection, QUALIFIERS, classes);
        if (qualifier.isEmpty() && (Annotations.hasAny(injection, QUALIFIERS) || ambiguous(point, type))) {
            return Optional.empty();
        }
        String id = type.getFullyQualifiedName().orElse(type.getNameAsString());
        return Optional.of(new ReadValue("@spring:" + id + ":" + qualifier.orElse(""), ""));
    }

    public boolean ambiguous(SpringBeans.InjectionPoint point, ClassOrInterfaceDeclaration type) {
        if (factories == null) {
            factories = new SpringBeans.Factories(classes);
        }
        if (factories.declares(type.getNameAsString())) {
            return true;
        }
        if (!(point.field().getParentNode().orElse(null) instanceof ClassOrInterfaceDeclaration owner)) {
            return true;
        }
        return owner.getFields().stream().flatMap(field -> field.getVariables().stream())
                .anyMatch(variable -> variable != point.variable() && variable.getType().equals(point.variable().getType()));
    }

    public static boolean reassigned(SpringBeans.InjectionPoint point) {
        if (point.field().isFinal()) {
            return false;
        }
        return point.field().getParentNode().flatMap(owner -> owner.findFirst(AssignExpr.class, assignment ->
                LocalTypes.findDeclaration(assignment.getTarget()).orElse(null) == point.variable()
                        && !(Nodes.invocationOwner(assignment).orElse(null) instanceof ConstructorDeclaration))).isPresent();
    }
}
