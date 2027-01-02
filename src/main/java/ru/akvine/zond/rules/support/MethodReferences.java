package ru.akvine.zond.rules.support;

import com.github.javaparser.ast.body.ClassOrInterfaceDeclaration;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.TypeDeclaration;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.MethodReferenceExpr;
import com.github.javaparser.ast.type.ClassOrInterfaceType;
import lombok.experimental.UtilityClass;

import java.util.List;
import java.util.Optional;
import java.util.Set;

/**
 * Ссылки на методы в поэлементных операциях: {@code ids.stream().map(priceClient::fetch)} вызывает fetch для
 * каждого элемента так же, как лямбда {@code id -> priceClient.fetch(id)}, но вызова в коде при этом нет
 */
@UtilityClass
public class MethodReferences {
    // Операции, которых у Optional нет: переданная функция вызывается для каждого элемента
    private final static Set<String> PER_ELEMENT = Set.of(
            "forEach", "forEachOrdered", "peek", "anyMatch", "allMatch", "noneMatch", "mapToInt", "mapToLong",
            "mapToDouble", "mapToObj", "flatMapToInt", "flatMapToLong", "flatMapToDouble",
            "mapMulti", "mapMultiToInt", "mapMultiToLong", "mapMultiToDouble", "removeIf", "replaceAll");
    // Есть и у стрима, и у Optional: поэлементными их делает только стрим перед ними
    private final static Set<String> SHARED_WITH_OPTIONAL = Set.of("map", "flatMap", "filter");
    private final static Set<String> STREAM_STEPS = Set.of(
            "stream", "parallelStream", "parallel", "sequential", "boxed", "lines", "chars", "sorted", "distinct",
            "limit", "skip", "peek", "mapToObj", "mapToInt", "mapToLong", "mapToDouble", "range", "rangeClosed");
    private final static Set<String> STREAM_TYPES = Set.of("Stream", "IntStream", "LongStream", "DoubleStream");

    /**
     * @return операция, которая вызывает метод по ссылке для каждого элемента: map в {@code stream().map(a::b)}
     */
    public Optional<MethodCallExpr> perElementOperation(MethodReferenceExpr reference) {
        return elementOperation(reference)
                .filter(operation -> !IterationBounds.singleInvocation(operation)
                        || CodeContexts.isRepeatedOverData(operation));
    }

    /** Для ошибок исполнения достаточно одного элемента. Ограничение количества нужно только анализу затрат. */
    public Optional<MethodCallExpr> elementOperation(MethodReferenceExpr reference) {
        return callbackOperation(reference);
    }

    public static Optional<MethodCallExpr> callbackOperation(Expression reference) {
        return reference.getParentNode()
                .filter(parent -> parent instanceof MethodCallExpr)
                .map(parent -> (MethodCallExpr) parent)
                .filter(operation -> operation.getArguments().stream().anyMatch(argument -> argument == reference))
                .filter(operation -> PER_ELEMENT.contains(operation.getNameAsString())
                        || SHARED_WITH_OPTIONAL.contains(operation.getNameAsString()) && isOnStream(operation))
                .filter(operation -> !LazyPipeline.dormant(operation) && !LazyPipeline.insideDormantCallback(operation));
    }

    /**
     * @return методы проекта, на которые указывает ссылка: для {@code priceClient::fetch} - метод fetch класса,
     * которым объявлено поле priceClient, а если это интерфейс - его реализации. При неоднозначной перегрузке оставляем список пустым
     */
    public List<MethodDeclaration> targets(MethodReferenceExpr reference, ProjectClasses classes) {
        Optional<TypeDeclaration<?>> owner = ReferenceReceiver.owner(reference, classes);
        if (owner.isEmpty()) {
            MethodDeclaration functional = FunctionalDispatch.reference(reference, classes);
            return functional == null ? List.of() : List.of(functional);
        }
        List<MethodDeclaration> named = declarations(reference, owner.get());
        if (named.size() != 1) {
            return List.of();
        }
        MethodDeclaration exact = ReceiverBinding.implementation(reference.getScope(), named.getFirst(), classes);
        if (exact != null) {
            return List.of(exact);
        }
        if (named.get(0).getBody().isPresent()) {
            return named;
        }
        return classes.hierarchy().implementations(owner.get(), named.getFirst());
    }

    public static List<MethodDeclaration> declarations(MethodReferenceExpr reference, TypeDeclaration<?> owner) {
        return ReferenceOverloads.select(reference, owner, VisibleMethods.of(owner, reference.getIdentifier()));
    }

    /**
     * @return класс проекта, метод которого вызывает ссылка
     */
    public Optional<ClassOrInterfaceDeclaration> ownerOf(MethodReferenceExpr reference, ProjectClasses classes) {
        return ReferenceReceiver.owner(reference, classes).filter(TypeDeclaration::isClassOrInterfaceDeclaration)
                .map(TypeDeclaration::asClassOrInterfaceDeclaration);
    }

    /**
     * @return простое имя типа, чей метод вызывает ссылка: тип переменной либо сам класс в {@code Type::method}
     */
    public Optional<String> scopeType(MethodReferenceExpr reference) {
        String name = scopeName(reference);
        if (name.isEmpty()) {
            return Optional.empty();
        }
        Optional<String> declared = LocalTypes.findDeclaration(reference, name).flatMap(LocalTypes::declaredType);
        if (declared.isPresent()) {
            return declared;
        }
        return Character.isUpperCase(name.charAt(0)) ? Optional.of(name) : Optional.empty();
    }

    /**
     * @return имя переменной или поля, на котором вызывается метод: priceClient для {@code priceClient::fetch};
     * пустая строка для {@code Type::method} и для ссылок на результат выражения
     */
    public String receiverName(MethodReferenceExpr reference) {
        String name = scopeName(reference);
        boolean variable = !name.isEmpty()
                && (Character.isLowerCase(name.charAt(0)) || LocalTypes.findDeclaration(reference, name).isPresent());
        return variable ? name : "";
    }

    // Парсер не знает, переменная перед :: или класс, и то и другое отдает как тип
    private String scopeName(MethodReferenceExpr reference) {
        Expression scope = Nodes.unwrap(reference.getScope());
        if (scope.isTypeExpr()) {
            // System.out::println - составное имя: это не поле текущего класса
            String text = scope.asTypeExpr().getType().asString();
            return text.contains(".") || text.contains("<") ? "" : text;
        }
        if (scope.isNameExpr()) {
            return scope.asNameExpr().getNameAsString();
        }
        return scope.isFieldAccessExpr() && scope.asFieldAccessExpr().getScope().isThisExpr()
                ? scope.asFieldAccessExpr().getNameAsString()
                : "";
    }

    private boolean isOnStream(MethodCallExpr operation) {
        boolean afterStreamStep = StreamChains.callsBefore(operation).stream()
                .anyMatch(step -> STREAM_STEPS.contains(step.getNameAsString())
                        || step.getScope().filter(scope -> STREAM_TYPES.contains(scope.toString())).isPresent());
        return afterStreamStep || operation.getScope()
                .flatMap(LocalTypes::typeOf)
                .filter(STREAM_TYPES::contains)
                .isPresent();
    }

    public static ClassOrInterfaceType constructedType(Expression site) {
        if (site.isObjectCreationExpr()) {
            return site.asObjectCreationExpr().getType();
        }
        if (site instanceof MethodReferenceExpr reference && reference.getIdentifier().equals("new")
                && reference.getScope().isTypeExpr()
                && reference.getScope().asTypeExpr().getType().isClassOrInterfaceType()) {
            return reference.getScope().asTypeExpr().getType().asClassOrInterfaceType();
        }
        return null;
    }
}
