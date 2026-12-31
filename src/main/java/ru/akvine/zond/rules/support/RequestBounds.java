package ru.akvine.zond.rules.support;

import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.Parameter;
import com.github.javaparser.ast.body.TypeDeclaration;
import com.github.javaparser.ast.expr.AnnotationExpr;
import com.github.javaparser.ast.nodeTypes.NodeWithAnnotations;
import com.github.javaparser.ast.type.Type;
import ru.akvine.zond.loaders.ProjectDeclarations;
import ru.akvine.zond.rules.support.binding.BoundConstraint;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;

/** Верхняя граница Bean Validation с учётом точки входа, группы и каскада до конкретного поля. */
public final class RequestBounds {
    private static final Set<String> INTERNAL = Set.of("RequestAttribute", "SessionAttribute", "AuthenticationPrincipal",
            "CurrentSecurityContext", "Value", "Autowired");
    private static final Set<String> FRAMEWORK = Set.of("Pageable", "PageRequest", "Authentication", "Principal",
            "HttpSession", "ServerWebExchange", "WebRequest", "HttpServletRequest");
    private static final Set<String> COLLECTIONS = Set.of("List", "Set", "SortedSet", "Collection", "Iterable",
            "ArrayList", "HashSet", "LinkedHashSet", "LinkedList", "Queue", "Deque", "NavigableSet", "TreeSet");
    private static final BigDecimal MAXIMUM = BigDecimal.valueOf(Integer.MAX_VALUE);
    private final ProjectClasses classes;
    private final ValidationContracts contracts;
    private final Quantity quantity;

    public enum Quantity {
        NUMBER, COLLECTION
    }

    public enum Result {
        UNKNOWN, LIMITED, OPEN, INACTIVE
    }

    public RequestBounds(ProjectClasses classes, Quantity quantity) {
        this.quantity = quantity;
        this.classes = classes;
        this.contracts = new ValidationContracts(classes);
    }

    public Result check(Handlers.Handler handler, Parameter parameter, List<String> path) {
        Parameter api = handler.declared(parameter);
        if (handler.hasAnnotation(parameter, INTERNAL) || FRAMEWORK.contains(LocalTypes.typeName(parameter.getType()))) {
            return Result.UNKNOWN;
        }
        ValidationGroups groups = ValidationGroups.requested(Annotations.has(parameter, "Validated") ? parameter : api);
        if (path.isEmpty()) {
            if (quantity == Quantity.COLLECTION && !collection(parameter.getType())) {
                return Result.UNKNOWN;
            }
            return bounded(parameter, groups) || bounded(api, groups) ? Result.LIMITED : Result.OPEN;
        }
        boolean active = Constraints.cascaded(parameter) || Constraints.cascaded(api)
                || handler.hasAnnotation(parameter, Set.of("Validated"));
        TypeDeclaration<?> owner = parameter.getType().toClassOrInterfaceType().flatMap(classes::resolveType).orElse(null);
        for (int i = 0; owner != null && i < path.size(); i++) {
            ValidationProperty property = property(owner, path.get(i));
            if (property == null) {
                return Result.UNKNOWN;
            }
            if (i == path.size() - 1) {
                if (quantity == Quantity.COLLECTION && !collection(property.type())) {
                    return Result.UNKNOWN;
                }
                if (!constrained(property, groups)) {
                    return Result.OPEN;
                }
                return active ? Result.LIMITED : Result.INACTIVE;
            }
            TypeDeclaration<?> next = property.type().toClassOrInterfaceType().flatMap(classes::resolveType).orElse(null);
            ValidationProperty.Target cascade = contracts.targets(property).stream()
                    .filter(target -> target.declaration() == next && target.cascaded()).findFirst().orElse(null);
            active &= cascade != null;
            if (active) {
                groups = cascade.groups(groups);
            }
            owner = next;
        }
        return Result.UNKNOWN;
    }

    public ValidationProperty property(TypeDeclaration<?> owner, String name) {
        List<TypeDeclaration<?>> hierarchy = new ArrayList<>();
        hierarchy.add(owner);
        hierarchy.addAll(ProjectDeclarations.of(owner).ancestors(owner));
        for (TypeDeclaration<?> type : hierarchy) {
            for (ValidationProperty property : contracts.properties(type)) {
                if (name.equals(property.name())) {
                    return property;
                }
            }
        }
        return null;
    }

    public static boolean collection(Type type) {
        return type.isArrayType() || COLLECTIONS.contains(LocalTypes.typeName(type));
    }

    public boolean constrained(ValidationProperty property, ValidationGroups selected) {
        ValidationGroups groups = selected.localTo(property.owner());
        if (bounded(property.annotations(), groups) || bounded(property.type().getAnnotations(), groups)) {
            return true;
        }
        for (MethodDeclaration getter : ValidationAccessors.forProperty(property.owner(), property.name())) {
            if (bounded(getter, groups) || bounded(getter.getType().getAnnotations(), groups)) {
                return true;
            }
        }
        return false;
    }

    public boolean bounded(NodeWithAnnotations<?> declaration, ValidationGroups groups) {
        return bounded(declaration.getAnnotations(), groups);
    }

    public boolean bounded(List<AnnotationExpr> annotations, ValidationGroups groups) {
        for (AnnotationExpr annotation : annotations) {
            String name = annotation.getName().getIdentifier();
            if (!Constraints.isBeanValidation(annotation) || !groups.active(annotation)) {
                continue;
            }
            if (quantity == Quantity.COLLECTION) {
                if (name.equals("Size") && BoundConstraint.limit(annotation, "max")
                        .filter(limit -> limit.signum() >= 0 && limit.compareTo(MAXIMUM) < 0).isPresent()) {
                    return true;
                }
                continue;
            }
            if (name.equals("Negative") || name.equals("NegativeOrZero")) {
                return true;
            }
            if (name.equals("Max") || name.equals("Range") || name.equals("DecimalMax")) {
                String member = name.equals("Range") ? "max" : "value";
                if (BoundConstraint.limit(annotation, member).filter(limit -> limit.compareTo(MAXIMUM) < 0).isPresent()) {
                    return true;
                }
            }
        }
        return false;
    }
}
