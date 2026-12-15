package ru.akvine.zond.rules.logical;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.ClassOrInterfaceDeclaration;
import com.github.javaparser.ast.body.Parameter;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.BinaryExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.type.Type;
import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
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
import ru.akvine.zond.rules.support.TestClasses;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

@Component
public class IncompatibleTypesRule extends AbstractRule {
    private static final String EQUALS = "equals";
    private static final String REMOVE = "remove";
    private static final String INT = "int";
    private static final String INTEGER = "Integer";

    private static final Map<String, String> WRAPPERS = Map.of(
            "int", "Integer", "long", "Long", "short", "Short", "byte", "Byte",
            "double", "Double", "float", "Float", "boolean", "Boolean", "char", "Character");

    // Типы, объекты которых не равны объектам никакого другого типа из этого же списка
    private static final Set<String> DISTINCT_TYPES = Set.of(
            "String", "Integer", "Long", "Short", "Byte", "Double", "Float", "Boolean", "Character",
            "BigDecimal", "BigInteger", "UUID", "LocalDate", "LocalDateTime", "Instant");

    private static final Set<String> LIST_TYPES = Set.of("List", "ArrayList", "LinkedList");
    private static final Set<String> COLLECTION_TYPES = Set.of(
            "List", "ArrayList", "LinkedList", "Set", "HashSet", "LinkedHashSet", "TreeSet", "Collection", "Queue", "Deque");
    private static final Set<String> MAP_TYPES = Set.of("Map", "HashMap", "LinkedHashMap", "TreeMap", "ConcurrentHashMap");

    private static final Set<String> ELEMENT_METHODS = Set.of("contains", "indexOf", "lastIndexOf", "remove");
    private static final Set<String> KEY_METHODS = Set.of("get", "containsKey", "remove", "getOrDefault");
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

    public boolean inJUnitAssertions(MethodCallExpr call) {
        return call.findAncestor(ClassOrInterfaceDeclaration.class).stream()
                .flatMap(type -> type.getExtendedTypes().stream())
                .anyMatch(parent -> parent.getNameWithScope().equals("org.junit.Assert")
                        || parent.getNameWithScope().equals("Assert")
                        && call.findCompilationUnit().stream().flatMap(unit -> unit.getImports().stream())
                        .anyMatch(item -> item.getNameAsString().equals("org.junit.Assert")));
    }

    private Optional<String> describeProblem(MethodCallExpr call, Expression scope, Expression argument) {
        String method = call.getNameAsString();
        Optional<String> argumentType = LocalTypes.typeOf(argument);
        if (MethodCalls.isObjectsEquality(call)) {
            return equalityProblem(argument, call.getArgument(1),
                    "ненулевые объекты этих типов не равны, совпадение возможно только для двух null");
        }
        if (EQUALS.equals(method) && call.getArguments().size() == 1) {
            if (Nodes.unwrap(argument).isNullLiteralExpr()) {
                if (TestClasses.isInside(call) || inJUnitAssertions(call) || call.findAncestor(MethodCallExpr.class)
                        .filter(parent -> parent.getNameAsString().startsWith("assert")).isPresent()) {
                    return Optional.empty();
                }
                return Optional.of("по контракту equals(null) возвращает false, а вызов на null выбросит"
                        + " NullPointerException. Для проверки используйте == null");
            }
            return equalityProblem(scope, argument, "объекты разных типов не равны никогда, результат всегда false");
        }

        Optional<Type> declared = declaredType(scope);
        String container = declared.map(LocalTypes::typeName).orElse("");
        if (COLLECTION_TYPES.contains(container) && ELEMENT_METHODS.contains(method)) {
            Optional<String> element = typeArgument(declared.get(), 0);
            // list.remove(1) у List<Integer> удаляет элемент с индексом 1, а не число 1
            if (REMOVE.equals(method) && LIST_TYPES.contains(container) && argumentType.filter(INT::equals).isPresent()) {
                return element.filter(INTEGER::equals).map(type -> "у List<Integer> вызов remove(int) удаляет"
                        + " элемент по индексу, а не значение; для значения передайте Integer.valueOf(...)");
            }
            return describeMismatch(family(element), family(argumentType),
                    "в коллекции лежат значения другого типа - совпадения не будет никогда");
        }
        if (MAP_TYPES.contains(container) && (KEY_METHODS.contains(method) || CONTAINS_VALUE.equals(method))) {
            int index = CONTAINS_VALUE.equals(method) ? 1 : 0;
            return describeMismatch(family(typeArgument(declared.get(), index)), family(argumentType),
                    "ключи и значения Map другого типа - совпадения не будет никогда");
        }
        return Optional.empty();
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

    private Optional<String> describeMismatch(Optional<String> expected, Optional<String> actual, String consequence) {
        if (expected.isEmpty() || actual.isEmpty() || expected.equals(actual)) {
            return Optional.empty();
        }
        return Optional.of("сравниваются " + expected.get() + " и " + actual.get() + ": " + consequence
                + " (1 и 1L - разные объекты); приведите значение к нужному типу");
    }

    // int -> Integer; пусто для типов, о несовместимости которых судить нельзя
    private Optional<String> family(Optional<String> type) {
        return type.map(name -> WRAPPERS.getOrDefault(name, name)).filter(DISTINCT_TYPES::contains);
    }

    // Тип, которым переменная объявлена: по нему видны параметры List<Long>, Map<String, User>
    private Optional<Type> declaredType(Expression scope) {
        Optional<Node> declaration = LocalTypes.findDeclaration(scope);
        if (declaration.isEmpty()) {
            return Optional.empty();
        }
        if (declaration.get() instanceof Parameter parameter) {
            return Optional.of(parameter.getType());
        }
        return declaration.get() instanceof VariableDeclarator variable ? Optional.of(variable.getType()) : Optional.empty();
    }

    private Optional<String> typeArgument(Type type, int index) {
        if (!type.isClassOrInterfaceType()) {
            return Optional.empty();
        }
        return type.asClassOrInterfaceType().getTypeArguments()
                .filter(arguments -> arguments.size() > index)
                .map(arguments -> LocalTypes.typeName(arguments.get(index)));
    }
}
