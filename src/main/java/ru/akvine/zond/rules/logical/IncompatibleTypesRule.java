package ru.akvine.zond.rules.logical;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.ClassOrInterfaceDeclaration;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.AssignExpr;
import com.github.javaparser.ast.expr.BinaryExpr;
import com.github.javaparser.ast.expr.ConditionalExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.VariableDeclarationExpr;
import com.github.javaparser.ast.stmt.BlockStmt;
import com.github.javaparser.ast.stmt.ExpressionStmt;
import com.github.javaparser.ast.stmt.IfStmt;
import com.github.javaparser.ast.stmt.ReturnStmt;
import com.github.javaparser.ast.type.Type;
import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.loaders.ProjectDeclarations;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.AbstractRule;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.support.EqualityOperands;
import ru.akvine.zond.rules.support.EqualityTypes;
import ru.akvine.zond.rules.support.IdentityEquality;
import ru.akvine.zond.rules.support.LibraryTypes;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.MethodCalls;
import ru.akvine.zond.rules.support.Nodes;
import ru.akvine.zond.rules.support.ResolvedLookup;
import ru.akvine.zond.rules.support.TestClasses;
import ru.akvine.zond.rules.support.Types;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Pattern;

@Component
public class IncompatibleTypesRule extends AbstractRule {
    private static final Set<String> ARRAY_SUPERTYPES = Set.of("Object", "Cloneable", "Serializable");
    private static final String EQUALS = "equals";
    private static final String REMOVE = "remove";
    private static final Set<String> INDEX_TYPES = Set.of("int", "byte", "short", "char");
    private static final String INTEGER = "Integer";
    private static final Pattern NULL_SENTINEL = Pattern.compile(
            "\\b(?:Null(?:Bean|Object|Sentinel|Placeholder)|null[- ](?:sentinel|placeholder))\\b");

    private static final Map<String, String> WRAPPERS = Map.of(
            "int", "Integer", "long", "Long", "short", "Short", "byte", "Byte",
            "double", "Double", "float", "Float", "boolean", "Boolean", "char", "Character");

    // Типы, объекты которых не равны объектам никакого другого типа из этого же списка
    private static final Set<String> DISTINCT_TYPES = Set.of(
            "String", "Integer", "Long", "Short", "Byte", "Double", "Float", "Boolean", "Character",
            "BigDecimal", "BigInteger", "UUID", "LocalDate", "LocalDateTime", "Instant", "Class");

    private static final Set<String> LIST_TYPES = Set.of("List", "ArrayList", "LinkedList", "Vector",
            "CopyOnWriteArrayList", "Stack");
    private static final Set<String> COLLECTION_TYPES = Set.of(
            "List", "ArrayList", "LinkedList", "Vector", "CopyOnWriteArrayList", "Stack", "Set", "HashSet",
            "LinkedHashSet", "TreeSet", "SortedSet", "NavigableSet", "CopyOnWriteArraySet", "Collection",
            "Queue", "Deque", "ArrayDeque", "ConcurrentLinkedQueue", "ConcurrentLinkedDeque");
    private static final Set<String> MAP_TYPES = Set.of("Map", "HashMap", "LinkedHashMap", "TreeMap",
            "ConcurrentMap", "ConcurrentHashMap", "ConcurrentSkipListMap", "SortedMap", "NavigableMap",
            "WeakHashMap", "IdentityHashMap", "Hashtable", "EnumMap");
    private static final Set<String> LOOKUP_METHODS = Set.of("contains", "indexOf", "lastIndexOf", "remove",
            "get", "containsKey", "getOrDefault", "containsValue");

    private static final Set<String> ELEMENT_METHODS = Set.of("contains", "indexOf", "lastIndexOf", "remove");
    private static final String CONTAINS_VALUE = "containsValue";

    @Override
    public String code() {
        return RuleCodes.INCOMPATIBLE_TYPES_RULE_CODE;
    }

    @Override
    public String description() {
        return "Сканирует код и ищет equals, contains, Map.get и remove с аргументом несовместимого типа";
    }

    @Override
    public List<Violation> check(SourceFile sourceFile) {
        List<Violation> violations = new ArrayList<>();
        for (MethodCallExpr call : sourceFile.nodesOf(MethodCallExpr.class)) {
            IdentityEquality.predicateArgument(call)
                    .flatMap(value -> equalityProblem(value, call.getArgument(0),
                            "предикат не сопоставит ненулевые объекты этих типов"))
                    .ifPresent(problem -> violations.add(violation(sourceFile, call, problem)));
            EqualityOperands.predicate(call)
                    .flatMap(pair -> describeMismatch(family(Optional.of(pair.left())),
                            family(Optional.of(pair.right())), "предикат сравнивает значения несовместимых типов"))
                    .ifPresent(problem -> violations.add(violation(sourceFile, call, problem)));
            if (call.getScope().isEmpty() || call.getArguments().isEmpty()) {
                continue;
            }
            describeProblem(call, Nodes.unwrap(call.getScope().get()), call.getArgument(0))
                    .map(problem -> explainDiscardedLookup(call, problem))
                    .ifPresent(problem -> violations.add(violation(sourceFile, call, "'" + call + "': " + problem)));
        }
        for (BinaryExpr comparison : sourceFile.nodesOf(BinaryExpr.class)) {
            if (comparison.getOperator() != BinaryExpr.Operator.EQUALS
                    && comparison.getOperator() != BinaryExpr.Operator.NOT_EQUALS) {
                continue;
            }
            Expression left = Nodes.unwrap(comparison.getLeft());
            Expression right = Nodes.unwrap(comparison.getRight());
            if ((isObjectCast(left) || isObjectCast(right)) && incompatibleReferences(uncast(left), uncast(right))) {
                violations.add(violation(sourceFile, comparison, "Приведение к Object скрывает разные типы в '"
                        + comparison + "'. Ненулевые ссылки не могут совпасть"));
            }
        }
        return violations;
    }

    public boolean isObjectCast(Expression value) {
        return value.isCastExpr() && LocalTypes.typeName(value.asCastExpr().getType()).equals("Object");
    }

    public Expression uncast(Expression value) {
        return isObjectCast(value) ? Nodes.unwrap(value.asCastExpr().getExpression()) : value;
    }

    public boolean incompatibleReferences(Expression left, Expression right) {
        Optional<String> a = family(LocalTypes.typeOf(left));
        Optional<String> b = family(LocalTypes.typeOf(right));
        if (a.isPresent() && b.isPresent()) {
            return !a.equals(b);
        }
        return a.isPresent() && LibraryTypes.matches(right, COLLECTION_TYPES)
                || b.isPresent() && LibraryTypes.matches(left, COLLECTION_TYPES);
    }

    @Override
    public ErrorLevel errorLevel() {
        return ErrorLevel.MAJOR;
    }

    @Override
    public ErrorType errorType() {
        return ErrorType.LOGICAL;
    }

    public String explainDiscardedLookup(MethodCallExpr call, String problem) {
        if (call.getNameAsString().equals("get") && call.getParentNode().filter(ExpressionStmt.class::isInstance)
                .flatMap(Node::getParentNode).filter(BlockStmt.class::isInstance).isPresent()) {
            return problem + ". Результат get не используется. Проверьте, требовалось ли обновить коллекцию";
        }
        return problem;
    }

    public boolean inJUnitAssertions(MethodCallExpr call) {
        return call.findAncestor(ClassOrInterfaceDeclaration.class).stream()
                .flatMap(type -> type.getExtendedTypes().stream())
                .anyMatch(parent -> parent.getNameWithScope().equals("org.junit.Assert")
                        || parent.getNameWithScope().equals("Assert")
                        && call.findCompilationUnit().stream().flatMap(unit -> unit.getImports().stream())
                        .anyMatch(item -> item.getNameAsString().equals("org.junit.Assert")));
    }

    public Optional<String> describeProblem(MethodCallExpr call, Expression scope, Expression argument) {
        String method = call.getNameAsString();
        if (MethodCalls.isObjectsEquality(call)) {
            return equalityProblem(argument, call.getArgument(1),
                    "ненулевые объекты этих типов не равны, совпадение возможно только для двух null");
        }
        if (EQUALS.equals(method) && call.getArguments().size() == 1) {
            if (Nodes.unwrap(argument).isNullLiteralExpr()) {
                if (TestClasses.isInside(call) || inJUnitAssertions(call) || sentinelConversion(call, scope)
                        || call.findAncestor(MethodCallExpr.class)
                        .filter(parent -> parent.getNameAsString().startsWith("assert")).isPresent()) {
                    return Optional.empty();
                }
                return Optional.of("по контракту equals(null) возвращает false, а вызов на null выбросит"
                        + " NullPointerException. Для проверки используйте == null");
            }
            return equalityProblem(scope, argument, "объекты разных типов не равны никогда, результат всегда false")
                    .or(() -> ResolvedLookup.equality(call, scope, argument));
        }

        if (!LOOKUP_METHODS.contains(method)) {
            return Optional.empty();
        }
        // Решатель нужен только для операций поиска. У остальных вызовов не запрашиваем тип аргумента.
        return LibraryTypes.declared(scope).flatMap(type -> lookupProblem(call, type))
                .or(() -> ResolvedLookup.problem(call, scope, argument));
    }

    // Некоторые фабрики возвращают объект-заменитель, чей equals(null) намеренно возвращает true.
    // Требуем одновременно источник значения, явное пояснение контракта и преобразование обратно в null.
    public boolean sentinelConversion(MethodCallExpr call, Expression scope) {
        if (!scope.isNameExpr() || !(LocalTypes.findDeclaration(scope).orElse(null) instanceof VariableDeclarator local)
                || !(local.getParentNode().orElse(null) instanceof VariableDeclarationExpr)
                || !local.getType().asString().equals("Object")
                || local.getInitializer().filter(this::factoryResult).isEmpty()) {
            return false;
        }
        int line = call.getBegin().map(position -> position.line).orElse(-1);
        boolean documented = call.findCompilationUnit().stream().flatMap(unit -> unit.getAllComments().stream())
                .anyMatch(comment -> comment.getBegin().filter(start -> Math.abs(start.line - line) <= 1).isPresent()
                        && NULL_SENTINEL.matcher(comment.getContent()).find());
        if (!documented) {
            return false;
        }
        if (call.getParentNode().orElse(null) instanceof ConditionalExpr choice && choice.getCondition() == call) {
            return Nodes.unwrap(choice.getThenExpr()).isNullLiteralExpr()
                    && Nodes.unwrap(choice.getElseExpr()).equals(scope);
        }
        if (!(call.getParentNode().orElse(null) instanceof IfStmt branch) || branch.getCondition() != call) {
            return false;
        }
        return branch.getThenStmt().findFirst(ReturnStmt.class, statement -> statement.getExpression()
                .filter(Expression::isNullLiteralExpr).isPresent()).isPresent()
                || branch.getThenStmt().findFirst(AssignExpr.class, assignment -> assignment.getTarget().equals(scope)
                && assignment.getValue().isNullLiteralExpr()).isPresent();
    }

    public boolean factoryResult(Expression candidate) {
        Expression value = Nodes.unwrap(candidate);
        return value.isMethodCallExpr() || value instanceof ConditionalExpr choice
                && Nodes.unwrap(choice.getThenExpr()).isMethodCallExpr()
                && Nodes.unwrap(choice.getElseExpr()).isMethodCallExpr();
    }

    public Optional<String> lookupProblem(MethodCallExpr call, Type type) {
        String method = call.getNameAsString();
        int count = call.getArguments().size();
        String container = LocalTypes.typeName(type);
        if (!containerType(container) || !libraryType(type)) {
            return Optional.empty();
        }
        Expression key = call.getArgument(0);
        if (count == 1 && ELEMENT_METHODS.contains(method) && COLLECTION_TYPES.contains(container)) {
            if (LIST_TYPES.contains(container) && arrayInsteadOfElement(type, key)) {
                return Optional.of("вместо элемента списка передан массив. Ненулевой массив не совпадёт с элементом "
                        + "объявленного типа. Проверьте индекс и размерность массива");
            }
            Optional<String> element = typeArgument(type, 0);
            // byte, char и short расширяются до int до рассмотрения перегрузки remove(Object).
            if (REMOVE.equals(method) && LIST_TYPES.contains(container)
                    && LocalTypes.typeOf(key).filter(INDEX_TYPES::contains).isPresent()) {
                if (INTEGER.equals(element.orElse(null)) && call.getScope()
                        .filter(scope -> explicitPosition(Nodes.unwrap(scope), Nodes.unwrap(key))).isPresent()) {
                    return Optional.empty();
                }
                return element.filter(INTEGER::equals).map(ignored -> "у List<Integer> вызов remove(int) удаляет"
                        + " элемент по индексу. Для удаления по значению передайте Integer.valueOf(...)");
            }
            return lookupMismatch(element, key, "элемента коллекции");
        }
        if (!MAP_TYPES.contains(container)) {
            return Optional.empty();
        }
        if (CONTAINS_VALUE.equals(method) && count == 1) {
            return lookupMismatch(typeArgument(type, 1), key, "значения Map");
        }
        if (count == 1 && (method.equals("get") || method.equals("containsKey") || method.equals(REMOVE))
                || count == 2 && (method.equals("getOrDefault") || method.equals(REMOVE))) {
            Optional<String> mismatch = lookupMismatch(typeArgument(type, 0), key, "ключа Map");
            if (mismatch.isEmpty() && count == 2 && method.equals(REMOVE)) {
                return lookupMismatch(typeArgument(type, 1), call.getArgument(1), "значения Map");
            }
            return mismatch;
        }
        return Optional.empty();
    }

    public boolean arrayInsteadOfElement(Type list, Expression argument) {
        Type element = LibraryTypes.argument(list, 0).orElse(null);
        if (element == null || !element.isClassOrInterfaceType()) {
            return false;
        }
        String name = LocalTypes.typeName(element);
        if (ARRAY_SUPERTYPES.contains(name) || LibraryTypes.parameter(element, name).isPresent()) {
            return false;
        }
        Expression base = Nodes.unwrap(argument);
        int indices = 0;
        while (base.isArrayAccessExpr()) {
            indices++;
            base = Nodes.unwrap(base.asArrayAccessExpr().getName());
        }
        if (base.isArrayCreationExpr()) {
            return base.asArrayCreationExpr().getLevels().size() > indices;
        }
        Type declared = base.isCastExpr() ? base.asCastExpr().getType() : LibraryTypes.declared(base).orElse(null);
        if (declared != null && !declared.isVarType()) {
            return declared.getArrayLevel() > indices;
        }
        return Types.resolve(argument).filter(type -> type.isArray()).isPresent();
    }

    public boolean explicitPosition(Expression list, Expression key) {
        Expression position = LocalTypes.stableLocal(key).flatMap(VariableDeclarator::getInitializer)
                .map(Nodes::unwrap).orElse(key);
        if (position instanceof BinaryExpr offset) {
            return switch (offset.getOperator()) {
                case MINUS, DIVIDE, REMAINDER, SIGNED_RIGHT_SHIFT, UNSIGNED_RIGHT_SHIFT ->
                        positionOf(list, Nodes.unwrap(offset.getLeft()), true);
                case PLUS -> positionOf(list, Nodes.unwrap(offset.getLeft()), false)
                        || positionOf(list, Nodes.unwrap(offset.getRight()), false);
                default -> false;
            };
        }
        return positionOf(list, position, false);
    }

    public boolean positionOf(Expression list, Expression position, boolean allowSize) {
        if (!(position instanceof MethodCallExpr call) || call.getScope().map(Nodes::unwrap).filter(list::equals).isEmpty()) {
            return false;
        }
        return allowSize && call.getNameAsString().equals("size") && call.getArguments().isEmpty()
                || (call.getNameAsString().equals("indexOf") || call.getNameAsString().equals("lastIndexOf"))
                && call.getArguments().size() == 1;
    }

    public Optional<String> lookupMismatch(Optional<String> expected, Expression argument, String role) {
        if (expected.isEmpty()) {
            return Optional.empty();
        }
        Expression value = Nodes.unwrap(argument);
        String actual = value.isClassExpr() ? "Class" : LocalTypes.typeOf(value).orElse("");
        String boxed = WRAPPERS.getOrDefault(actual, actual);
        if (expected.get().equals(boxed) || !knownLookupType(boxed)) {
            return Optional.empty();
        }
        // Для класса из исходников делаем вывод лишь по окончательному типу ключа из JDK.
        // Контейнер может быть родителем или интерфейсом пользовательского объекта.
        if (!knownLookupType(expected.get()) && !finalLookupValue(boxed)) {
            return Optional.empty();
        }
        // Реализации разных коллекций могут быть равны по содержимому.
        if (containerType(expected.get()) && containerType(boxed)) {
            return Optional.empty();
        }
        Optional<Type> declared = LibraryTypes.declared(value).filter(Type::isClassOrInterfaceType);
        if (declared.isPresent() && !libraryType(declared.get())) {
            return Optional.empty();
        }
        if (declared.isEmpty() && containerType(boxed) && !LibraryTypes.matches(value, MAP_TYPES)
                && !LibraryTypes.matches(value, COLLECTION_TYPES)) {
            return Optional.empty();
        }
        return describeMismatch(expected, Optional.of(boxed), "проверьте тип " + role);
    }

    public Optional<String> equalityProblem(Expression left, Expression right, String consequence) {
        Optional<String> special = EqualityOperands.specialMismatch(left, right);
        if (special.isPresent()) {
            return special;
        }
        String a = EqualityTypes.operandType(left);
        String b = EqualityTypes.operandType(right);
        return IdentityEquality.problem(left, right, a, b)
                .or(() -> describeMismatch(family(Optional.of(a)), family(Optional.of(b)), consequence))
                .or(() -> EqualityTypes.mismatch(left, right, a, b));
    }

    public Optional<String> describeMismatch(Optional<String> expected, Optional<String> actual, String consequence) {
        if (expected.isEmpty() || actual.isEmpty() || expected.equals(actual)) {
            return Optional.empty();
        }
        return Optional.of("сравниваются " + expected.get() + " и " + actual.get() + ": " + consequence
                + ". Приведите значение к нужному типу");
    }

    // int -> Integer; пусто для типов, о несовместимости которых судить нельзя
    public Optional<String> family(Optional<String> type) {
        return type.map(name -> WRAPPERS.getOrDefault(name, name)).filter(DISTINCT_TYPES::contains);
    }

    public boolean containerType(String type) {
        return MAP_TYPES.contains(type) || COLLECTION_TYPES.contains(type);
    }

    public boolean knownLookupType(String type) {
        return DISTINCT_TYPES.contains(type) || containerType(type);
    }

    private boolean finalLookupValue(String name) {
        return DISTINCT_TYPES.contains(name) && !name.equals("BigInteger") && !name.equals("BigDecimal");
    }

    public Optional<String> typeArgument(Type type, int index) {
        return LibraryTypes.argument(type, index)
                .filter(Type::isClassOrInterfaceType)
                .filter(argument -> knownLookupType(LocalTypes.typeName(argument))
                        ? libraryType(argument) : projectValueClass(argument))
                .map(LocalTypes::typeName);
    }

    private boolean projectValueClass(Type argument) {
        String name = argument.asClassOrInterfaceType().getNameWithScope();
        return LibraryTypes.parameter(argument, name).isEmpty()
                && ProjectDeclarations.of(argument).find(name, argument)
                .filter(type -> type.isEnumDeclaration() || type.isRecordDeclaration()
                        || type instanceof ClassOrInterfaceDeclaration declaration && !declaration.isInterface())
                .isPresent();
    }

    // Не приписываем контракт JDK одноимённому типу проекта, даже если classpath неполный.
    public boolean libraryType(Type type) {
        if (!type.isClassOrInterfaceType()) {
            return false;
        }
        String name = type.asClassOrInterfaceType().getNameWithScope();
        if (name.contains(".")) {
            return LibraryTypes.isLibrary(name);
        }
        return Types.resolve(type).map(resolved -> resolved.isReferenceType()
                && LibraryTypes.isLibrary(resolved.asReferenceType().getQualifiedName())).orElseGet(() ->
                LibraryTypes.parameter(type, name).isEmpty() && ProjectDeclarations.of(type).find(name, type).isEmpty()
                        && type.findCompilationUnit().stream().flatMap(unit -> unit.getImports().stream())
                        .noneMatch(item -> !item.isAsterisk() && item.getName().getIdentifier().equals(name)
                                && !LibraryTypes.isLibrary(item.getNameAsString())));
    }
}
