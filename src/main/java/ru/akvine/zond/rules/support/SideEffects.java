package ru.akvine.zond.rules.support;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.ConstructorDeclaration;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.Parameter;
import com.github.javaparser.ast.body.RecordDeclaration;
import com.github.javaparser.ast.body.TypeDeclaration;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.AssignExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.MethodReferenceExpr;
import com.github.javaparser.ast.expr.ObjectCreationExpr;
import com.github.javaparser.ast.expr.UnaryExpr;
import com.github.javaparser.ast.expr.VariableDeclarationExpr;
import com.github.javaparser.ast.stmt.ExplicitConstructorInvocationStmt;
import com.github.javaparser.ast.stmt.ExpressionStmt;
import com.github.javaparser.ast.stmt.ForEachStmt;
import com.github.javaparser.ast.stmt.SynchronizedStmt;
import com.github.javaparser.ast.stmt.ThrowStmt;
import ru.akvine.zond.models.SourceFile;

import java.util.Collections;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.Predicate;

/**
 * Есть ли у метода проекта действие помимо результата. Метод без действия только вычисляет значение: не пишет
 * в поля и чужие объекты, не бросает исключение, не вызывает ничего, что меняет состояние, - вызов такого метода
 * отдельной строкой ничего не делает.
 * <p>
 * Методы проекта разбираются по их телу, методы библиотек - по списку заведомо безопасных: чтение строк и
 * коллекций, геттеры, Math, Objects, String.valueOf. Все остальное считается действием: так анализ ошибается
 * только в сторону "у метода есть действие"
 */
public final class SideEffects {
    // Методы библиотек, которые только читают объект либо строят новый
    private static final Set<String> READING_METHODS = Set.of(
            "equals", "equalsIgnoreCase", "hashCode", "toString", "compareTo", "compareToIgnoreCase", "length",
            "size", "isEmpty", "isBlank", "contains", "containsKey", "containsValue", "containsAll", "startsWith",
            "endsWith", "indexOf", "lastIndexOf", "charAt", "substring", "subSequence", "trim", "strip", "toLowerCase",
            "toUpperCase", "split", "concat", "matches", "format", "formatted", "valueOf", "join",
            "repeat", "chars", "toCharArray", "getBytes", "intern", "getOrDefault", "keySet", "values",
            "entrySet", "stream", "map", "filter", "flatMap", "mapToInt", "mapToLong", "mapToObj", "sorted",
            "distinct", "limit", "skip", "collect", "toList", "toSet", "count", "sum", "min", "max", "average",
            "anyMatch", "allMatch", "noneMatch", "findFirst", "findAny", "reduce", "boxed", "orElse", "orElseGet",
            "isPresent", "ifPresentOrElse", "of", "ofNullable", "empty", "asList", "copyOf", "abs", "sqrt", "pow",
            "round", "floor", "ceil", "signum", "isNull", "nonNull", "requireNonNullElse", "hash", "name", "ordinal",
            "getClass", "plus", "minus", "multiply", "divide", "negate", "subtract", "scale", "setScale",
            "unmodifiableList", "unmodifiableSet", "unmodifiableMap", "emptyList", "emptySet", "emptyMap",
            "singletonList", "singleton", "singletonMap", "nCopies");
    // У строки replace возвращает новую строку, у Map - меняет карту
    private static final Set<String> STRING_METHODS = Set.of("replace", "replaceAll", "replaceFirst");
    private static final String STRING = "String";
    private static final Set<String> INDEXED_READERS = Set.of(
            "Map", "HashMap", "LinkedHashMap", "TreeMap", "SortedMap", "NavigableMap", "ConcurrentMap",
            "ConcurrentHashMap", "List", "ArrayList", "LinkedList", "CopyOnWriteArrayList", "BitSet");
    // Чтения, которые бросают исключение на плохом значении: Integer.parseInt(text) отдельной строкой - проверка
    private static final List<String> THROWING_PREFIXES = List.of("parse", "fromString", "decode");
    private static final List<String> GETTER_PREFIXES = List.of("get", "is", "has");
    // Объекты, создание которых ничего не меняет вокруг
    private static final Set<String> VALUE_TYPES = Set.of(
            "Object", "String", "StringBuilder", "StringBuffer", "StringJoiner", "ArrayList", "LinkedList", "HashMap",
            "LinkedHashMap", "TreeMap", "HashSet", "LinkedHashSet", "TreeSet", "ArrayDeque", "EnumMap", "BigDecimal",
            "BigInteger", "Integer", "Long", "Double", "Boolean");

    private static final PerSources<SideEffects> CACHE = new PerSources<>();

    private final CallGraph graph;
    // Классы проекта по простому имени: по конструктору видно, меняет ли что-то new Order(...)
    private final Map<String, TypeDeclaration<?>> types = new HashMap<>();
    private final Map<MethodDeclaration, Boolean> known = new IdentityHashMap<>();
    private final Set<MethodDeclaration> inProgress = Collections.newSetFromMap(new IdentityHashMap<>());

    private SideEffects(List<SourceFile> sources) {
        this.graph = CallGraph.of(sources);
        for (SourceFile source : sources) {
            for (TypeDeclaration<?> type : source.nodesOf(TypeDeclaration.class).stream()
                    .map(found -> (TypeDeclaration<?>) found).toList()) {
                types.putIfAbsent(type.getNameAsString(), type);
            }
        }
    }

    public static SideEffects of(List<SourceFile> sources) {
        return CACHE.get(sources, SideEffects::new);
    }

    /**
     * @return true, если метод только вычисляет результат: вызов отдельной строкой ничего не делает
     */
    public synchronized boolean isPure(MethodDeclaration method) {
        Boolean ready = known.get(method);
        if (ready != null) {
            return ready;
        }
        // Рекурсия: о методе, который еще разбирается, ничего не известно - считаем, что действие у него есть
        if (method.getBody().isEmpty() || !inProgress.add(method)) {
            return false;
        }
        boolean pure;
        try {
            // Вызов может попасть в переопределение в подклассе: оно тоже должно быть без действий
            pure = hasNoEffects(method, call -> false) && overrides(method).stream().allMatch(this::isPure);
        } finally {
            inProgress.remove(method);
        }
        known.put(method, pure);
        return pure;
    }

    private List<MethodDeclaration> overrides(MethodDeclaration method) {
        if (method.isPrivate() || method.isStatic()) {
            return List.of();
        }
        return graph.overrides(method);
    }

    // Дополнительные доказанные чтения относятся только к текущей проверке и не попадают в общий кэш.
    public synchronized boolean hasNoEffects(Node callable, Predicate<MethodCallExpr> additionalRead) {
        ExceptionalExits exceptions = new ExceptionalExits(callable);
        for (Node node : callable.findAll(Node.class)) {
            if (exceptions.fails(node)) {
                return false;
            }
            // items.forEach(this::save): что вызовет ссылка на метод, по ней не видно
            if (node instanceof ThrowStmt || node instanceof SynchronizedStmt || node instanceof MethodReferenceExpr) {
                return false;
            }
            if (node instanceof AssignExpr assignment && !isLocalTarget(assignment.getTarget())) {
                return false;
            }
            if (node instanceof UnaryExpr unary && changes(unary) && !isLocalTarget(unary.getExpression())) {
                return false;
            }
            if (node instanceof MethodCallExpr call && !additionalRead.test(call) && !isReading(call)) {
                return false;
            }
            if (node instanceof ObjectCreationExpr creation && !createsValue(creation)) {
                return false;
            }
        }
        return true;
    }

    private boolean changes(UnaryExpr unary) {
        return unary.getOperator() == UnaryExpr.Operator.PREFIX_INCREMENT
                || unary.getOperator() == UnaryExpr.Operator.PREFIX_DECREMENT
                || unary.getOperator() == UnaryExpr.Operator.POSTFIX_INCREMENT
                || unary.getOperator() == UnaryExpr.Operator.POSTFIX_DECREMENT;
    }

    // total = ..., i++, result[i] = ... у созданного здесь массива; не this.count = ... и не order.items[0] = ...
    public boolean isLocalTarget(Expression target) {
        Expression value = Nodes.unwrap(target);
        if (value.isNameExpr()) {
            return LocalTypes.findDeclaration(value).filter(targetNode -> visibleLocal(value, targetNode)).isPresent();
        }
        if (value.isArrayAccessExpr()) {
            Expression array = Nodes.unwrap(value.asArrayAccessExpr().getName());
            return freshLocal(array);
        }
        return false;
    }

    // Резервный поиск по имени может подобрать переменную из соседнего блока вместо унаследованного поля.
    public boolean visibleLocal(Expression reference, Node declaration) {
        Node scope = declaration.getParentNode().orElse(null);
        if (scope instanceof VariableDeclarationExpr variables) {
            scope = variables.getParentNode().orElse(null);
            if (scope instanceof ExpressionStmt statement) {
                scope = statement.getParentNode().orElse(null);
            } else if (scope instanceof ForEachStmt loop) {
                scope = loop.getBody();
            }
        } else if (!(declaration instanceof Parameter)) {
            return false;
        }
        return scope != null && scope.isAncestorOf(reference)
                && declaration.getBegin().flatMap(start -> reference.getBegin().map(start::isBefore)).orElse(false);
    }

    // Переприсвоенная переменная может указывать на чужой объект.
    public boolean freshLocal(Expression reference) {
        return reference.isNameExpr() && LocalTypes.stableLocal(reference)
                .filter(variable -> visibleLocal(reference, variable))
                .flatMap(VariableDeclarator::getInitializer)
                .map(Nodes::unwrap)
                .filter(value -> value.isObjectCreationExpr() || value.isArrayCreationExpr()
                        || value.isArrayInitializerExpr())
                .isPresent();
    }

    public synchronized boolean isReading(MethodCallExpr call) {
        if (call.getNameAsString().equals("arraycopy") && call.getArguments().size() == 5
                && MethodCalls.isStaticCallOn(call, "java.lang.System")) {
            return LocalTypes.stableLocal(call.getArgument(2)).flatMap(VariableDeclarator::getInitializer)
                    .filter(Expression::isArrayCreationExpr).isPresent();
        }
        List<MethodDeclaration> targets = graph.targetsOf(call);
        if (targets.size() == 1 && call.getScope().filter(Expression::isNameExpr).isPresent()
                && targets.getFirst().getParentNode().orElse(null) instanceof TypeDeclaration<?> owner
                && LocalConstruction.setter(call, owner)) {
            return true;
        }
        if (!targets.isEmpty()) {
            return targets.stream().allMatch(this::isPure);
        }
        String method = call.getNameAsString();
        // Future.get(), CompletableFuture.join() и executor.get(future) могут ждать и передавать ошибку.
        // Неизвестный get нельзя считать геттером только по имени.
        if ("get".equals(method)) {
            return call.getArguments().size() == 1 && call.getScope()
                    .filter(scope -> LocalTypes.isAnyOf(scope, INDEXED_READERS, () -> false)).isPresent();
        }
        if ("join".equals(method) && call.getArguments().isEmpty()) {
            return false;
        }
        if (startsWithWord(method, THROWING_PREFIXES)) {
            return false;
        }
        // builder.append(x).append(y), где builder создан здесь же
        boolean localBuilder = receiverRoot(call).filter(this::freshLocal).isPresent();
        boolean getter = call.getArguments().isEmpty() && startsWithWord(method, GETTER_PREFIXES);
        boolean stringMethod = STRING_METHODS.contains(method)
                && call.getScope().flatMap(LocalTypes::typeOf).filter(STRING::equals).isPresent();
        // Внешний getSingleResult() может выполнять запрос, даже если у него нет аргументов.
        boolean read = localBuilder || getter || stringMethod || READING_METHODS.contains(method)
                || MethodEffects.valueOperation(call);
        return read && !graph.operations().hasIoEffect(call);
    }

    public Optional<Expression> receiverRoot(MethodCallExpr call) {
        Optional<Expression> scope = call.getScope().map(Nodes::unwrap);
        while (scope.isPresent() && scope.get().isMethodCallExpr()) {
            scope = scope.get().asMethodCallExpr().getScope().map(Nodes::unwrap);
        }
        return scope;
    }

    // new ArrayList<>(), new BigDecimal(text), new Order(id, name) с конструктором из одних присваиваний
    private boolean createsValue(ObjectCreationExpr creation) {
        if (creation.getAnonymousClassBody().isPresent()) {
            return false;
        }
        String name = creation.getType().getNameAsString();
        if (VALUE_TYPES.contains(name)) {
            return true;
        }
        TypeDeclaration<?> type = types.get(name);
        if (type == null) {
            return false;
        }
        if (type instanceof RecordDeclaration) {
            return true;
        }
        if (LocalConstruction.onlyInitializes(creation, type)) {
            return true;
        }
        List<ConstructorDeclaration> constructors = type.getConstructors().stream()
                .filter(constructor -> constructor.getParameters().size() == creation.getArguments().size())
                .toList();
        return constructors.isEmpty() ? creation.getArguments().isEmpty() && type.getConstructors().isEmpty()
                : constructors.stream().allMatch(this::onlyFillsFields);
    }

    // this.id = id; this.name = name; super(...) - создание объекта ничего не меняет вокруг
    private boolean onlyFillsFields(ConstructorDeclaration constructor) {
        for (Node node : constructor.getBody().findAll(Node.class)) {
            if (node instanceof AssignExpr assignment && !LocalConstruction.initialization(assignment,
                    constructor.findAncestor(TypeDeclaration.class).orElseThrow())
                    || node instanceof UnaryExpr update && changes(update) || node instanceof ObjectCreationExpr
                    || node instanceof ThrowStmt || node instanceof MethodCallExpr || node instanceof ExplicitConstructorInvocationStmt call
                    && !call.getArguments().isEmpty()) {
                return false;
            }
        }
        return true;
    }

    public boolean unusedConstruction(ObjectCreationExpr creation) {
        if (creation.getArguments().stream().anyMatch(value -> !value.isNameExpr() && !value.isLiteralExpr())) {
            return false;
        }
        return Types.projectType(creation).filter(type -> LocalConstruction.onlyInitializes(creation, type))
                .isPresent();
    }

    private boolean startsWithWord(String method, List<String> prefixes) {
        return prefixes.stream().anyMatch(prefix -> method.startsWith(prefix)
                && (method.length() == prefix.length() || Character.isUpperCase(method.charAt(prefix.length()))));
    }
}
