package ru.akvine.zond.rules.support;

import com.github.javaparser.ast.body.CallableDeclaration;
import com.github.javaparser.ast.body.ClassOrInterfaceDeclaration;
import com.github.javaparser.ast.body.ConstructorDeclaration;
import com.github.javaparser.ast.body.FieldDeclaration;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.Parameter;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.AnnotationExpr;
import com.github.javaparser.ast.expr.AssignExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.nodeTypes.NodeWithAnnotations;
import com.github.javaparser.ast.stmt.ReturnStmt;
import com.github.javaparser.ast.type.Type;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import lombok.experimental.UtilityClass;
import ru.akvine.zond.loaders.ProjectDeclarations;
import ru.akvine.zond.models.SourceIndexes;

@UtilityClass
public class SpringBeans {
    private static final String LAZY = "Lazy";
    private static final String VALUE = "Value";
    private static final String BEAN_EXPRESSION = "#{";
    private static final Set<String> STEREOTYPES =
            Set.of("Component", "Service", "Repository", "Controller", "RestController", "Configuration");
    private static final Set<String> INJECTION_ANNOTATIONS = Set.of("Autowired", "Inject", "Resource");

    // Lombok создает конструктор, через который Spring внедряет зависимости
    private static final String REQUIRED_ARGS_CONSTRUCTOR = "RequiredArgsConstructor";
    private static final String ALL_ARGS_CONSTRUCTOR = "AllArgsConstructor";

    // Обертки, которые откладывают получение бина и этим разрывают цикл
    private static final Set<String> DEFERRED_TYPES = Set.of("ObjectProvider", "Provider", "ObjectFactory");

    /**
     * Зависимость бина: тип и то, откладывается ли ее получение (@Lazy, ObjectProvider)
     *
     * @param declaredType тип так, как он записан в коде: по нему можно разрешить настоящий тип
     */
    public record Dependency(String type, boolean deferred, Type declaredType) {}

    /** Для графа активных бинов. При неопределённом окружении оставляем кандидата. */
    public boolean active(ClassOrInterfaceDeclaration type) {
        return isBean(type) && SpringConditions.forNode(type).match(type) != SpringConditions.Match.NO;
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
                        .max(Comparator.comparingInt(
                                candidate -> candidate.getParameters().size())));
        constructor.ifPresent(found -> found.getParameters()
                .forEach(parameter -> addDependency(dependencies, parameter.getType(), parameter)));

        boolean allFields = Annotations.has(bean, ALL_ARGS_CONSTRUCTOR);
        boolean finalFields = Annotations.has(bean, REQUIRED_ARGS_CONSTRUCTOR);
        for (FieldDeclaration field : bean.getFields()) {
            if (field.isStatic()) {
                continue;
            }
            boolean viaLombok =
                    constructor.isEmpty() && (allFields || (finalFields && field.isFinal() && !hasInitializer(field)));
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
                boolean toField = field.getVariables().stream()
                        .anyMatch(variable -> LocalTypes.findDeclaration(assignment.getTarget())
                                .filter(variable::equals)
                                .isPresent());
                Expression value = Nodes.unwrap(assignment.getValue());
                boolean fromParameter = value.isNameExpr()
                        && constructor
                                .getParameterByName(value.asNameExpr().getNameAsString())
                                .isPresent();
                if (toField && fromParameter) {
                    return true;
                }
            }
        }
        return false;
    }

    /** Индекс фабрик строится один раз на граф. Не подменяем произвольный return конкретным классом. */
    public static final class Factories {
        private final Map<String, List<MethodDeclaration>> byType = new HashMap<>();
        private final SourceIndexes.Slot<NamedBeans> names = new SourceIndexes.Slot<>();

        public NamedBeans named(ProjectClasses classes) {
            return names.get("NamedBeans", () -> new NamedBeans(classes));
        }

        public Factories(ProjectClasses classes) {
            for (ClassOrInterfaceDeclaration owner : classes.all()) {
                if (!isBean(owner)) {
                    continue;
                }
                for (MethodDeclaration method : owner.getMethods()) {
                    if (Annotations.has(method, "Bean")) {
                        byType.computeIfAbsent(LocalTypes.typeName(method.getType()), k -> new ArrayList<>())
                                .add(method);
                    }
                }
            }
        }

        public boolean declares(String type) {
            return byType.containsKey(type);
        }

        public List<MethodDeclaration> producing(String name) {
            return byType.getOrDefault(name, List.of());
        }

        public Optional<ClassOrInterfaceDeclaration> product(MethodDeclaration factory, ProjectClasses classes) {
            List<ReturnStmt> returns = factory.findAll(
                    ReturnStmt.class, r -> Nodes.enclosingCallable(r).orElse(null) == factory);
            if (returns.size() != 1) {
                return Optional.empty();
            }
            return returns.getFirst()
                    .getExpression()
                    .map(Nodes::unwrap)
                    .filter(Expression::isObjectCreationExpr)
                    .map(Expression::asObjectCreationExpr)
                    .filter(c -> c.getAnonymousClassBody().isEmpty())
                    .flatMap(c -> classes.resolve(c.getType()));
        }
    }

    public String componentName(ClassOrInterfaceDeclaration bean, ProjectClasses classes) {
        return annotationName(bean, STEREOTYPES, classes)
                .orElseGet(() -> java.beans.Introspector.decapitalize(bean.getNameAsString()));
    }

    public record Candidate(
            MethodDeclaration target, Set<String> names, NodeWithAnnotations<?> bean, SpringConditions.Match active) {}

    /** Выбор единственной реализации при внедрении в поле или через конструктор, включая Lombok. */
    public Optional<MethodDeclaration> select(
            Expression receiver, List<MethodDeclaration> targets, ProjectClasses classes) {
        return select(receiver, targets, classes, new Factories(classes));
    }

    public record InjectionPoint(VariableDeclarator variable, FieldDeclaration field, NodeWithAnnotations<?> annotations) {
    }

    /** Находит фактическую точку внедрения. Аннотация параметра конструктора важнее имени поля. */
    public Optional<InjectionPoint> injectionPoint(Expression receiver) {
        if (!(LocalTypes.findDeclaration(receiver).orElse(null) instanceof VariableDeclarator v)
                || !(v.getParentNode().orElse(null) instanceof FieldDeclaration field)
                || !(field.getParentNode().orElse(null) instanceof ClassOrInterfaceDeclaration owner)
                || !isBean(owner)
                || Annotations.has(field, VALUE)
                || field.isStatic()
                || hasInitializer(field)) {
            return Optional.empty();
        }

        NodeWithAnnotations<?> injection = field;
        if (!Annotations.hasAny(field, INJECTION_ANNOTATIONS)) {
            List<MethodDeclaration> setters = owner.getMethods().stream()
                    .filter(m -> Annotations.hasAny(m, INJECTION_ANNOTATIONS))
                    .filter(m -> m.findAll(AssignExpr.class).stream()
                            .anyMatch(a ->
                                    LocalTypes.findDeclaration(a.getTarget()).orElse(null) == v))
                    .toList();
            if (!setters.isEmpty() || !owner.getConstructors().isEmpty()) {
                List<ConstructorDeclaration> ctors = owner.getConstructors().stream()
                        .filter(c ->
                                owner.getConstructors().size() == 1 || Annotations.hasAny(c, INJECTION_ANNOTATIONS))
                        .toList();
                if (setters.size() > 1 || setters.isEmpty() && ctors.size() != 1) {
                    return Optional.empty();
                }
                CallableDeclaration<?> source = setters.isEmpty() ? ctors.getFirst() : setters.getFirst();
                List<AssignExpr> assignments = source.findAll(AssignExpr.class).stream()
                        .filter(a -> LocalTypes.findDeclaration(a.getTarget()).orElse(null) == v)
                        .toList();
                if (assignments.size() != 1) {
                    return Optional.empty();
                }
                Expression value = Nodes.unwrap(assignments.getFirst().getValue());
                if (!value.isNameExpr()) {
                    return Optional.empty();
                }
                Optional<Parameter> parameter =
                        source.getParameterByName(value.asNameExpr().getNameAsString());
                if (parameter.isEmpty()) {
                    return Optional.empty();
                }
                injection = parameter.get();
                if (Annotations.has(source, "Resource") || Annotations.has(source, "Qualifier")) {
                    injection = source;
                }
            } else if (!isInjectedField(field, owner)) {
                return Optional.empty();
            }
        }
        return Optional.of(new InjectionPoint(v, field, injection));
    }

    /** Пустой результат выбора не превращает исключённые профилем реализации в возможных получателей. */
    public List<MethodDeclaration> available(Expression receiver, List<MethodDeclaration> targets,
                                              ProjectClasses classes, Factories factories) {
        SpringConditions conditions = SpringConditions.forNode(receiver);
        if (!conditions.explicitProfiles() || targets.isEmpty()) {
            return targets;
        }
        InjectionPoint point = injectionPoint(receiver).orElse(null);
        if (point == null || factories.declares(LocalTypes.typeName(point.variable().getType()))) {
            return targets;
        }
        return targets.stream().filter(target -> {
            if (!(target.getParentNode().orElse(null) instanceof ClassOrInterfaceDeclaration bean)
                    || !isBean(bean) || factories.declares(bean.getNameAsString())
                    || !classes.hierarchy().children(bean).isEmpty()) {
                return true;
            }
            return conditions.match(bean) != SpringConditions.Match.NO;
        }).toList();
    }

    public Optional<MethodDeclaration> select(
            Expression receiver, List<MethodDeclaration> targets, ProjectClasses classes, Factories factories) {
        InjectionPoint point = injectionPoint(receiver).orElse(null);
        if (point == null) {
            return Optional.empty();
        }
        VariableDeclarator v = point.variable();
        FieldDeclaration field = point.field();
        NodeWithAnnotations<?> injection = point.annotations();
        SpringConditions conditions = SpringConditions.forNode(receiver);
        List<Candidate> candidates = new ArrayList<>();
        Set<String> types = new HashSet<>();
        types.add(LocalTypes.typeName(v.getType()));
        for (MethodDeclaration target : targets) {
            if (!(target.getParentNode().orElse(null) instanceof ClassOrInterfaceDeclaration bean)
                    || bean.isAbstract()) {
                continue;
            }
            types.add(bean.getNameAsString());
            if (isBean(bean)) {
                String name = componentName(bean, classes);
                candidates.add(new Candidate(target, Set.of(name), bean, conditions.match(bean)));
            }
        }
        for (String type : types) {
            for (MethodDeclaration factory : factories.byType.getOrDefault(type, List.of())) {
                if (ExecutionSources.test(factory) && !ExecutionSources.test(receiver)) {
                    continue;
                }
                ClassOrInterfaceDeclaration config =
                        factory.findAncestor(ClassOrInterfaceDeclaration.class).orElseThrow();
                SpringConditions.Match active = conditions.match(config);
                if (active == SpringConditions.Match.NO || conditions.match(factory) == SpringConditions.Match.NO) {
                    continue;
                }
                if (active == SpringConditions.Match.YES) {
                    active = conditions.match(factory);
                }
                Optional<ClassOrInterfaceDeclaration> product = factories.product(factory, classes);
                Optional<MethodDeclaration> target = targets.stream()
                        .filter(t -> t.getParentNode().orElse(null) == product.orElse(null))
                        .findFirst();
                List<String> names = Annotations.find(factory, Set.of("Bean"))
                        .map(a -> AnnotationValues.keys(a, Set.of("name", "value"), classes))
                        .orElse(List.of());
                if (names.stream().anyMatch(n -> n.startsWith("<"))) {
                    return Optional.empty();
                }
                candidates.add(new Candidate(
                        target.orElse(null),
                        names.isEmpty() ? Set.of(factory.getNameAsString()) : Set.copyOf(names),
                        factory,
                        active));
            }
        }
        candidates.removeIf(c -> c.active == SpringConditions.Match.NO);
        if (Annotations.has(injection, "Resource")) {
            List<String> names = Annotations.find(injection, Set.of("Resource"))
                    .map(a -> AnnotationValues.keys(a, Set.of("name"), classes))
                    .orElse(List.of());
            String name = names.isEmpty() ? v.getNameAsString() : names.getFirst();
            if (!names.isEmpty() || candidates.stream().anyMatch(c -> c.names.contains(name))) {
                candidates.removeIf(c -> !c.names.contains(name));
            }
        }
        Set<String> qualifiers = Set.of("Qualifier", "Named");
        Optional<String> qualifier = annotationName(injection, qualifiers, classes);
        if (Annotations.find(injection, qualifiers).isPresent() && qualifier.isEmpty()) {
            return Optional.empty();
        }
        if (!selectByCustomQualifiers(injection, candidates)) {
            return Optional.empty();
        }
        qualifier.ifPresent(q -> candidates.removeIf(c -> !c.names.contains(q)
                && !annotationName(c.bean, qualifiers, classes).equals(qualifier)));
        // Фабрика с неизвестным результатом может вернуть иной тип или прокси со своей логикой.
        if (candidates.stream().anyMatch(c -> c.target == null)) {
            return Optional.empty();
        }
        List<SpringBeans.Candidate> primary = candidates.stream()
                .filter(c -> Annotations.has(c.bean, "Primary"))
                .toList();
        if (!primary.isEmpty()) {
            candidates.retainAll(primary);
        } else {
            List<Candidate> regular = candidates.stream().filter(c -> !Annotations.has(c.bean, "Fallback")).toList();
            if (regular.size() == 1 && regular.getFirst().active == SpringConditions.Match.YES) {
                candidates.retainAll(regular);
            }
        }
        // Неизвестный профиль у обычного бина безопасен при единственном безусловном @Primary.
        // Если сам победитель зависит от окружения, конкретную реализацию выбрать нельзя.
        if (candidates.stream().anyMatch(c -> c.active == SpringConditions.Match.UNKNOWN)) {
            return Optional.empty();
        }
        if (candidates.size() > 1 && primary.isEmpty() && qualifier.isEmpty() && injection == field) {
            List<SpringBeans.Candidate> named = candidates.stream()
                    .filter(c -> c.names.contains(v.getNameAsString()))
                    .toList();
            if (named.size() == 1) {
                return Optional.of(named.getFirst().target);
            }
        }
        return candidates.size() == 1 ? Optional.of(candidates.getFirst().target) : Optional.empty();
    }

    /** Составные квалификаторы сопоставляются по объявлению и аргументам, включая фабрики @Bean. */
    public boolean selectByCustomQualifiers(NodeWithAnnotations<?> injection, List<Candidate> candidates) {
        for (AnnotationExpr required : injection.getAnnotations()) {
            ProjectDeclarations declarations = ProjectDeclarations.of(required);
            boolean qualifier = declarations.metaAnnotations(required).stream()
                    .anyMatch(a -> a.getName().getIdentifier().equals("Qualifier"));
            if (!qualifier) {
                continue;
            }
            if (!literalAttributes(required)) {
                return false;
            }
            for (Candidate candidate : List.copyOf(candidates)) {
                Optional<AnnotationExpr> actual = Annotations.find(candidate.bean, required.getName().getIdentifier());
                if (actual.isEmpty()) {
                    candidates.remove(candidate);
                    continue;
                }
                if (declarations.annotation(actual.get()).orElse(null) != declarations.annotation(required).orElse(null)
                        || !literalAttributes(actual.get())) {
                    return false;
                }
                if (!actual.get().equals(required)) {
                    if (!actual.get().isSingleMemberAnnotationExpr() || !required.isSingleMemberAnnotationExpr()) {
                        return false;
                    }
                    candidates.remove(candidate);
                }
            }
        }
        return true;
    }

    public boolean literalAttributes(AnnotationExpr annotation) {
        if (annotation.isSingleMemberAnnotationExpr()) {
            return annotation.asSingleMemberAnnotationExpr().getMemberValue().isLiteralExpr();
        }
        return annotation.isMarkerAnnotationExpr() || annotation.asNormalAnnotationExpr().getPairs().stream()
                .allMatch(p -> p.getValue().isLiteralExpr());
    }

    public Optional<String> annotationName(NodeWithAnnotations<?> node, Set<String> names, ProjectClasses classes) {
        return Annotations.find(node, names).stream()
                .flatMap(a -> AnnotationValues.expressions(a, Set.of("value")).stream())
                .flatMap(e -> AnnotationValues.text(e, classes).stream())
                .filter(s -> !s.isBlank())
                .findFirst();
    }

    private boolean hasInitializer(FieldDeclaration field) {
        return field.getVariables().stream()
                .anyMatch(variable -> variable.getInitializer().isPresent());
    }

    private Dependency toDependency(Type type, NodeWithAnnotations<?> annotated) {
        String name = LocalTypes.typeName(type);
        boolean lazy = Annotations.findEffective(annotated, Set.of(LAZY))
                .filter(annotation -> AnnotationValues.expressions(annotation, Set.of("value")).stream()
                        .noneMatch(value -> ConstantValues.condition(value).filter(Boolean.FALSE::equals).isPresent()))
                .isPresent();
        boolean deferred = lazy || DEFERRED_TYPES.contains(name);

        // ObjectProvider<OrderService>, List<Handler>: зависимость - это тип внутри обертки
        if (type.isClassOrInterfaceType()) {
            Optional<Type> argument = type.asClassOrInterfaceType()
                    .getTypeArguments()
                    .filter(arguments -> arguments.size() == 1)
                    .map(arguments -> arguments.get(0));
            if (argument.isPresent()) {
                return new Dependency(LocalTypes.typeName(argument.get()), deferred, argument.get());
            }
        }
        return new Dependency(name, deferred, type);
    }
}
