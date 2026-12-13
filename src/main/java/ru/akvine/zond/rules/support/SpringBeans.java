package ru.akvine.zond.rules.support;

import com.github.javaparser.ast.body.ClassOrInterfaceDeclaration;
import com.github.javaparser.ast.body.ConstructorDeclaration;
import com.github.javaparser.ast.body.FieldDeclaration;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.Parameter;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.AssignExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.nodeTypes.NodeWithAnnotations;
import com.github.javaparser.ast.type.Type;
import lombok.experimental.UtilityClass;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Optional;
import java.util.Set;

@UtilityClass
public class SpringBeans {
    private final static String LAZY = "Lazy";
    private final static String VALUE = "Value";
    private final static String BEAN_EXPRESSION = "#{";
    private final static Set<String> STEREOTYPES =
            Set.of("Component", "Service", "Repository", "Controller", "RestController", "Configuration");
    private final static Set<String> INJECTION_ANNOTATIONS = Set.of("Autowired", "Inject", "Resource");

    // Lombok создает конструктор, через который Spring внедряет зависимости
    private final static String REQUIRED_ARGS_CONSTRUCTOR = "RequiredArgsConstructor";
    private final static String ALL_ARGS_CONSTRUCTOR = "AllArgsConstructor";

    // Обертки, которые откладывают получение бина и этим разрывают цикл
    private final static Set<String> DEFERRED_TYPES = Set.of("ObjectProvider", "Provider", "ObjectFactory");

    /**
     * Зависимость бина: тип и то, откладывается ли ее получение (@Lazy, ObjectProvider)
     *
     * @param declaredType тип так, как он записан в коде: по нему можно разрешить настоящий тип
     */
    public record Dependency(String type, boolean deferred, Type declaredType) {
    }

    public boolean isBean(ClassOrInterfaceDeclaration type) {
        return !type.isInterface() && Annotations.hasAny(type, STEREOTYPES);
    }

    /**
     * @return все, что Spring внедряет в бин: параметры конструктора, поля и сеттеры с @Autowired,
     * а при конструкторе от Lombok - поля, которые в него попадают
     */
    public List<Dependency> findDependencies(ClassOrInterfaceDeclaration bean) {
        List<Dependency> dependencies = new ArrayList<>();

        // Spring берет единственный конструктор либо помеченный @Autowired; при нескольких - самый полный
        Optional<ConstructorDeclaration> constructor = bean.getConstructors().stream()
                .filter(candidate -> Annotations.hasAny(candidate, INJECTION_ANNOTATIONS))
                .findFirst()
                .or(() -> bean.getConstructors().stream()
                        .max(Comparator.comparingInt(candidate -> candidate.getParameters().size())));
        constructor.ifPresent(found -> found.getParameters()
                .forEach(parameter -> addDependency(dependencies, parameter.getType(), parameter)));

        boolean allFields = Annotations.has(bean, ALL_ARGS_CONSTRUCTOR);
        boolean finalFields = Annotations.has(bean, REQUIRED_ARGS_CONSTRUCTOR);
        for (FieldDeclaration field : bean.getFields()) {
            if (field.isStatic()) {
                continue;
            }
            boolean viaLombok = constructor.isEmpty()
                    && (allFields || (finalFields && field.isFinal() && !hasInitializer(field)));
            if (viaLombok || Annotations.hasAny(field, INJECTION_ANNOTATIONS)) {
                field.getVariables().forEach(variable -> addDependency(dependencies, variable.getType(), field));
            }
        }

        for (MethodDeclaration method : bean.getMethods()) {
            if (Annotations.hasAny(method, INJECTION_ANNOTATIONS)) {
                for (Parameter parameter : method.getParameters()) {
                    addDependency(dependencies, parameter.getType(), parameter);
                }
            }
        }
        return dependencies;
    }

    // @Value("${report.path:}") String path - настройка, а не другой бин. @Value("#{mailSender}") - уже бин
    private void addDependency(List<Dependency> dependencies, Type type, NodeWithAnnotations<?> annotated) {
        boolean property = Annotations.find(annotated, VALUE)
                .filter(value -> !value.toString().contains(BEAN_EXPRESSION))
                .isPresent();
        if (!property) {
            dependencies.add(toDependency(type, annotated));
        }
    }

    /**
     * @return true, если значение поля приходит от контейнера, а не создается в самом классе
     */
    public boolean isInjectedField(FieldDeclaration field, ClassOrInterfaceDeclaration bean) {
        if (field.isStatic() || hasInitializer(field)) {
            return false;
        }
        if (Annotations.hasAny(field, INJECTION_ANNOTATIONS) || Annotations.has(field, VALUE)) {
            return true;
        }
        if (bean.getConstructors().isEmpty()) {
            return Annotations.has(bean, ALL_ARGS_CONSTRUCTOR)
                    || Annotations.has(bean, REQUIRED_ARGS_CONSTRUCTOR) && field.isFinal();
        }
        // this.format = format: значение пришло параметром конструктора
        for (ConstructorDeclaration constructor : bean.getConstructors()) {
            for (AssignExpr assignment : constructor.findAll(AssignExpr.class)) {
                boolean toField = field.getVariables().stream().anyMatch(variable ->
                        LocalTypes.findDeclaration(assignment.getTarget()).filter(variable::equals).isPresent());
                Expression value = Nodes.unwrap(assignment.getValue());
                boolean fromParameter = value.isNameExpr()
                        && constructor.getParameterByName(value.asNameExpr().getNameAsString()).isPresent();
                if (toField && fromParameter) {
                    return true;
                }
            }
        }
        return false;
    }

    /** Выбор единственной реализации при внедрении в поле или через конструктор, включая Lombok. */
    public Optional<MethodDeclaration> select(Expression receiver, List<MethodDeclaration> targets,
                                               ProjectClasses classes) {
        if (!(LocalTypes.findDeclaration(receiver).orElse(null) instanceof VariableDeclarator v)
                || !(v.getParentNode().orElse(null) instanceof FieldDeclaration field)
                || !(field.getParentNode().orElse(null) instanceof ClassOrInterfaceDeclaration owner)
                || !isBean(owner) || !isInjectedField(field, owner) || Annotations.has(field, VALUE)
                || Annotations.has(field, "Resource")) return Optional.empty();

        NodeWithAnnotations<?> injection = field;
        if (!Annotations.hasAny(field, INJECTION_ANNOTATIONS) && !owner.getConstructors().isEmpty()) {
            if (owner.getConstructors().size() != 1) return Optional.empty();
            ConstructorDeclaration ctor = owner.getConstructors().getFirst();
            Optional<Parameter> parameter = ctor.findAll(AssignExpr.class).stream()
                    .filter(a -> LocalTypes.findDeclaration(a.getTarget()).orElse(null) == v)
                    .map(a -> Nodes.unwrap(a.getValue())).filter(Expression::isNameExpr)
                    .flatMap(e -> ctor.getParameterByName(e.asNameExpr().getNameAsString()).stream()).findFirst();
            if (parameter.isEmpty()) return Optional.empty();
            injection = parameter.get();
        }
        Optional<String> qualifier = annotationName(injection, Set.of("Qualifier"), classes);
        if (Annotations.has(injection, "Qualifier") && qualifier.isEmpty()) return Optional.empty();
        List<MethodDeclaration> candidates = new ArrayList<>();
        List<MethodDeclaration> primary = new ArrayList<>();
        for (MethodDeclaration target : targets) {
            if (!(target.getParentNode().orElse(null) instanceof ClassOrInterfaceDeclaration bean)
                    || !isBean(bean) || bean.isAbstract()) continue;
            var active = SpringConditions.forNode(receiver).match(bean);
            if (active == SpringConditions.Match.NO) continue;
            if (active == SpringConditions.Match.UNKNOWN) return Optional.empty();
            if (qualifier.isPresent()) {
                String name = annotationName(bean, STEREOTYPES, classes)
                        .orElseGet(() -> java.beans.Introspector.decapitalize(bean.getNameAsString()));
                if (!qualifier.get().equals(name)
                        && !annotationName(bean, Set.of("Qualifier"), classes).equals(qualifier)) continue;
            }
            candidates.add(target);
            if (Annotations.has(bean, "Primary")) primary.add(target);
        }
        if (primary.size() == 1) return Optional.of(primary.getFirst());
        return candidates.size() == 1 ? Optional.of(candidates.getFirst()) : Optional.empty();
    }

    private Optional<String> annotationName(NodeWithAnnotations<?> node, Set<String> names, ProjectClasses classes) {
        return Annotations.find(node, names).stream()
                .flatMap(a -> AnnotationValues.expressions(a, Set.of("value")).stream())
                .flatMap(e -> AnnotationValues.text(e, classes).stream()).filter(s -> !s.isBlank()).findFirst();
    }

    private boolean hasInitializer(FieldDeclaration field) {
        return field.getVariables().stream().anyMatch(variable -> variable.getInitializer().isPresent());
    }

    private Dependency toDependency(Type type, NodeWithAnnotations<?> annotated) {
        String name = LocalTypes.typeName(type);
        boolean deferred = Annotations.has(annotated, LAZY) || DEFERRED_TYPES.contains(name);

        // ObjectProvider<OrderService>, List<Handler>: зависимость - это тип внутри обертки
        if (type.isClassOrInterfaceType()) {
            Optional<Type> argument = type.asClassOrInterfaceType().getTypeArguments()
                    .filter(arguments -> arguments.size() == 1)
                    .map(arguments -> arguments.get(0));
            if (argument.isPresent()) {
                return new Dependency(LocalTypes.typeName(argument.get()), deferred, argument.get());
            }
        }
        return new Dependency(name, deferred, type);
    }
}
