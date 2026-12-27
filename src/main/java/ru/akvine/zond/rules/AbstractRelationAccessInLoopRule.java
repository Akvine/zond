package ru.akvine.zond.rules;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.ClassOrInterfaceDeclaration;
import com.github.javaparser.ast.body.FieldDeclaration;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.expr.AnnotationExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import ru.akvine.zond.loaders.ProjectDeclarations;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.support.Annotations;
import ru.akvine.zond.rules.support.Evidence;
import ru.akvine.zond.rules.support.JpaEntities;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.Loops;
import ru.akvine.zond.rules.support.Nodes;

import java.beans.Introspector;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * Обращение к коллекции-связи элемента цикла: for (Order order : orders) order.getItems().size().
 * Для LAZY-связи это отдельный запрос к БД на каждой итерации.
 */
public abstract class AbstractRelationAccessInLoopRule extends AbstractRule {
    // getItems(), getOrders()
    private static final Pattern GETTER = Pattern.compile("^get[A-Z].*");
    // entry.getValue().size() - значение записи Map, а не связь сущности
    private static final Set<String> ENTRY_ACCESSORS = Set.of("getKey", "getValue");
    // getItems(), getOrderList(), getChildren() - но не getStatus(), getAddress(), getUsername()
    private static final Pattern COLLECTION_GETTER =
            Pattern.compile("get\\w*(?<!s|u|i)s|get\\w*(List|Set|Collection|Children|Map|Data)");
    private static final Pattern TRANSPORT_OBJECT =
            Pattern.compile("(?i)(dto|request|response|payload|model|vo|form|message|event)$");

    /**
     * @return метод коллекции, вызов которого проверяется: size либо contains
     */
    protected abstract String collectionMethod();

    /**
     * @return сколько аргументов у этого метода
     */
    protected abstract int argumentsCount();

    /**
     * @return текст нарушения
     */
    protected abstract String message(String access);

    @Override
    public List<Violation> check(SourceFile sourceFile) {
        // Вызывающий код может быть в другом файле. Явная связь у сущности важнее его импортов.
        boolean persistenceContext = JpaEntities.isPersistenceCode(sourceFile.unit());
        List<Violation> violations = new ArrayList<>();
        for (MethodCallExpr call : sourceFile.nodesOf(MethodCallExpr.class)) {
            if (!collectionMethod().equals(call.getNameAsString())
                    || call.getArguments().size() != argumentsCount()
                    || call.getScope().isEmpty()) {
                continue;
            }

            Optional<Node> iteration = Loops.enclosingIteration(call);
            if (iteration.isPresent() && isGetterOnLoopElement(call.getScope().get(), iteration.get(), persistenceContext)) {
                violations.add(violation(sourceFile, call, message(call.getScope().get() + "." + collectionMethod())));
            }
        }
        return violations;
    }

    // Объект, у которого берут связь, должен меняться от итерации к итерации: это переменная цикла
    // или параметр лямбды. Связь объекта, объявленного до цикла, загружается один раз
    private boolean isGetterOnLoopElement(Expression scope, Node iteration, boolean persistenceContext) {
        Expression value = Nodes.unwrap(scope);
        if (!value.isMethodCallExpr()
                || !GETTER.matcher(value.asMethodCallExpr().getNameAsString()).matches()
                || ENTRY_ACCESSORS.contains(value.asMethodCallExpr().getNameAsString())
                || !value.asMethodCallExpr().getArguments().isEmpty()) {
            return false;
        }

        return value.asMethodCallExpr().getScope()
                .filter(Expression::isNameExpr)
                .filter(element -> isRelation(element, value.asMethodCallExpr(), persistenceContext))
                .flatMap(LocalTypes::findDeclaration)
                .filter(declaration -> !Loops.isDeclaredOutside(iteration, declaration))
                .isPresent();
    }

    private boolean isRelation(Expression element, MethodCallExpr getter, boolean persistenceContext) {
        ProjectDeclarations declarations = ProjectDeclarations.of(element);
        Optional<ClassOrInterfaceDeclaration> owner = LocalTypes.typeOf(element)
                .flatMap(name -> declarations.find(name, element))
                .filter(ClassOrInterfaceDeclaration.class::isInstance)
                .map(ClassOrInterfaceDeclaration.class::cast);
        if (owner.isPresent()) {
            ClassOrInterfaceDeclaration type = owner.get();
            Optional<Boolean> mapping = mapping(type, getter.getNameAsString());
            if (mapping.isPresent()) {
                return mapping.get();
            }
            for (Node ancestor : declarations.ancestors(type)) {
                if (ancestor instanceof ClassOrInterfaceDeclaration parent) {
                    Optional<Boolean> inherited = mapping(parent, getter.getNameAsString());
                    if (inherited.isPresent()) {
                        return inherited.get();
                    }
                }
            }
        }
        return persistenceContext && COLLECTION_GETTER.matcher(getter.getNameAsString()).matches()
                && !isTransportObject(element);
    }

    private Optional<Boolean> mapping(ClassOrInterfaceDeclaration type, String getter) {
        String property = Introspector.decapitalize(getter.substring(3));
        FieldDeclaration field = type.getFieldByName(property).orElse(null);
        MethodDeclaration accessor = type.getMethodsByName(getter).stream()
                .filter(method -> method.getParameters().isEmpty()).findFirst().orElse(null);
        Stream<AnnotationExpr> onGetter = accessor == null ? Stream.empty() : accessor.getAnnotations().stream();
        Stream<AnnotationExpr> onField = field == null ? Stream.empty() : field.getAnnotations().stream();
        AnnotationExpr relation = Stream.concat(onGetter, onField)
                .filter(annotation -> JpaEntities.RELATION_ANNOTATIONS.contains(annotation.getName().getIdentifier()))
                .findFirst().orElse(null);
        if (relation != null) {
            String fetch = Evidence.member(relation, "fetch");
            return Optional.of(JpaEntities.persistenceAnnotation(relation)
                    && !fetch.equals("EAGER") && !fetch.endsWith(".EAGER")
                    && !Set.of("OneToOne", "ManyToOne").contains(relation.getName().getIdentifier()));
        }
        if (field != null && field.getVariables().stream().anyMatch(variable ->
                variable.getNameAsString().equals(property) && LocalTypes.typeName(variable.getType()).equals("String"))
                || accessor != null && LocalTypes.typeName(accessor.getType()).equals("String")) {
            return Optional.of(false);
        }
        Set<String> scalar = Set.of("Convert", "Column", "Transient", "Basic");
        if (accessor != null && Annotations.hasAny(accessor, scalar)
                || field != null && (Annotations.hasAny(field, scalar) || field.isTransient())) {
            return Optional.of(false);
        }
        // Геттер поля обычного объекта с данными, для которого исходники найдены.
        if (field != null && accessor == null && !Annotations.hasAny(type, Set.of("Entity", "MappedSuperclass", "Embeddable"))
                && Annotations.hasAny(type, Set.of("Data", "Getter", "Value"))) {
            return Optional.of(false);
        }
        return Optional.empty();
    }

    // cardDto.getSizes(), request.getItems(): у объекта для передачи данных связей с базой нет
    private boolean isTransportObject(Expression element) {
        return TRANSPORT_OBJECT.matcher(element.toString()).find()
                || LocalTypes.typeOf(element).filter(type -> TRANSPORT_OBJECT.matcher(type).find()).isPresent();
    }
}
