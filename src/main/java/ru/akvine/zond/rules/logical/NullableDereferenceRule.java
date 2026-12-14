package ru.akvine.zond.rules.logical;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.EnumDeclaration;
import com.github.javaparser.ast.body.FieldDeclaration;
import com.github.javaparser.ast.body.TypeDeclaration;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.BinaryExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.FieldAccessExpr;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.NameExpr;
import com.github.javaparser.ast.stmt.ForEachStmt;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.function.Predicate;
import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.AbstractRule;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.support.ConstantValues;
import ru.akvine.zond.rules.support.Guards;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.Nodes;
import ru.akvine.zond.rules.support.ReachingDefinitions;
import ru.akvine.zond.rules.support.TestClasses;
import ru.akvine.zond.rules.support.Types;

@Component
public class NullableDereferenceRule extends AbstractRule {
    private static final Set<String> POSITIVE_TESTS =
            Set.of("nonNull", "isNotBlank", "isNotEmpty", "hasText", "hasLength");
    private static final Set<String> NEGATIVE_TESTS = Set.of("isNull", "isEmpty", "isBlank", "isNullOrEmpty");
    private static final Set<String> ASSERTIONS = Set.of("requireNonNull", "notNull", "checkNotNull", "assertNotNull");
    private static final String GET = "get";
    private static final String OR_ELSE = "orElse";
    private static final String CONTAINS_KEY = "containsKey";
    private static final String KEY_SET = ".keySet()";
    private static final String ITERATOR = ".iterator()";
    private static final String NEXT = "next";
    private static final Set<String> MAP_TYPES =
            Set.of("Map", "HashMap", "LinkedHashMap", "TreeMap", "ConcurrentHashMap", "ConcurrentMap");

    // Методы, которые возвращают null, если значения нет
    private static final Set<String> NULLABLE_SOURCES =
            Set.of("getParameter", "getHeader", "getAttribute", "getProperty", "getenv");
    // System.getProperty("os.name"): стандартные свойства JVM заданы всегда
    private static final Set<String> INDEX_TYPES = Set.of("int", "Integer", "long", "Long", "short");
    private static final String GET_PROPERTY = "getProperty";
    private static final Set<String> STANDARD_PROPERTIES = Set.of(
            "java.version",
            "java.vendor",
            "java.home",
            "java.vm.name",
            "java.vm.version",
            "java.vm.vendor",
            "java.specification.version",
            "java.class.version",
            "java.class.path",
            "java.io.tmpdir",
            "os.name",
            "os.arch",
            "os.version",
            "file.separator",
            "path.separator",
            "line.separator",
            "user.name",
            "user.home",
            "user.dir",
            "file.encoding",
            "native.encoding");

    @Override
    public String code() {
        return RuleCodes.NULLABLE_DEREFERENCE_RULE_CODE;
    }

    @Override
    public String description() {
        return "Сканирует код и ищет обращение к значению, которое может быть null, без проверки";
    }

    @Override
    public List<Violation> check(SourceFile sourceFile) {
        List<Violation> violations = new ArrayList<>();
        for (VariableDeclarator variable : sourceFile.nodesOf(VariableDeclarator.class)) {
            Optional<String> source = variable.getInitializer().flatMap(this::describeNullableSource);
            Optional<Node> callable = Nodes.enclosingCallable(variable);
            if (source.isEmpty() || callable.isEmpty() || TestClasses.isInside(variable) || isKeyChecked(variable)) {
                continue;
            }

            String name = variable.getNameAsString();
            findUncheckedUse(variable, callable.get())
                    .ifPresent(use -> violations.add(violation(
                            sourceFile,
                            use,
                            "'" + name + "' получена из " + source.get() + " и может быть null, а '"
                                    + use.getParentNode().map(Node::toString).orElse(name)
                                    + "' обращается к ней без проверки: будет"
                                    + " NullPointerException; проверьте значение на null")));
        }
        return violations;
    }

    @Override
    public ErrorLevel errorLevel() {
        return ErrorLevel.MAJOR;
    }

    @Override
    public ErrorType errorType() {
        return ErrorType.LOGICAL;
    }

    private Optional<String> describeNullableSource(Expression initializer) {
        Expression value = Nodes.unwrap(initializer);
        if (!value.isMethodCallExpr()) {
            return Optional.empty();
        }
        MethodCallExpr call = value.asMethodCallExpr();
        String method = call.getNameAsString();
        int arguments = call.getArguments().size();

        boolean isMapGet = GET.equals(method)
                && arguments == 1
                && call.getScope()
                        .filter(scope -> LocalTypes.isAnyOf(scope, MAP_TYPES, () -> false))
                        .isPresent();
        if (isMapGet) {
            return coversEnum(call) ? Optional.empty() : Optional.of("Map.get(...)");
        }
        if (OR_ELSE.equals(method) && arguments == 1 && call.getArgument(0).isNullLiteralExpr()) {
            return Optional.of("orElse(null)");
        }
        if (GET_PROPERTY.equals(method)
                && arguments == 1
                && call.getArgument(0).isStringLiteralExpr()
                && STANDARD_PROPERTIES.contains(
                        call.getArgument(0).asStringLiteralExpr().getValue())) {
            return Optional.empty();
        }
        return isReadByName(call) ? Optional.of(method + "(...)") : Optional.empty();
    }

    // У фабрик JDK ни один ключ не связан с null. Если перечислены все константы
    // именно этого enum, то при нормальном возврате get значение всегда существует.
    private boolean coversEnum(MethodCallExpr get) {
        Node variable = get.getScope().flatMap(LocalTypes::findDeclaration).orElse(null);
        if (!(variable instanceof VariableDeclarator v)) {
            return false;
        }
        if (v.getParentNode().orElse(null) instanceof FieldDeclaration field) {
            if (!field.isFinal()) {
                return false;
            }
        } else if (ConstantValues.isReassigned(v)) {
            return false;
        }
        if (!(v.getInitializer().map(Nodes::unwrap).orElse(null) instanceof MethodCallExpr factory)
                || !isMapFactory(factory, "of", "ofEntries")) {
            return false;
        }
        TypeDeclaration<?> type = Types.projectType(get.getArgument(0)).orElse(null);
        if (!(type instanceof EnumDeclaration enumeration)
                || enumeration.getEntries().isEmpty()) {
            return false;
        }
        boolean entries = "ofEntries".equals(factory.getNameAsString());
        int stride = entries ? 1 : 2;
        if (factory.getArguments().size() != stride * enumeration.getEntries().size()) {
            return false;
        }
        HashSet<String> missing = new HashSet<String>();
        enumeration.getEntries().forEach(e -> missing.add(e.getNameAsString()));
        for (int i = 0; i < factory.getArguments().size(); i += stride) {
            Expression key = Nodes.unwrap(factory.getArgument(i));
            if (entries) {
                if (!(key instanceof MethodCallExpr entry)
                        || entry.getArguments().size() != 2
                        || !isMapFactory(entry, "entry")) {
                    return false;
                }
                key = Nodes.unwrap(entry.getArgument(0));
            }
            if (!(key instanceof FieldAccessExpr access)
                    || !missing.remove(access.getNameAsString())
                    || !(access.getScope() instanceof NameExpr owner)
                    || LocalTypes.findDeclaration(owner).isPresent()
                    || Types.resolveTypeName(owner).flatMap(Types::projectType).orElse(null) != enumeration) {
                return false;
            }
        }
        return missing.isEmpty();
    }

    private boolean isMapFactory(MethodCallExpr call, String... names) {
        if (!List.of(names).contains(call.getNameAsString())) {
            return false;
        }
        Expression scope = call.getScope().orElse(null);
        if (scope instanceof NameExpr name && LocalTypes.findDeclaration(name).isEmpty()) {
            return Types.resolveTypeName(name)
                    .filter(t -> t.isReferenceType()
                            && "java.util.Map".equals(t.asReferenceType().getQualifiedName()))
                    .isPresent();
        }
        return scope != null && "java.util.Map".equals(scope.toString());
    }

    // request.getParameter("id") может вернуть null. method.getParameter(0), node.getAttribute(index) - элемент
    // по номеру, а не значение запроса по имени: его нет - будет исключение, а не null
    private boolean isReadByName(MethodCallExpr call) {
        if (!NULLABLE_SOURCES.contains(call.getNameAsString())
                || call.getArguments().size() != 1) {
            return false;
        }
        Expression key = call.getArgument(0);
        return !key.isIntegerLiteralExpr()
                && LocalTypes.typeOf(key).filter(INDEX_TYPES::contains).isEmpty();
    }

    // if (map.containsKey(key)) { value = map.get(key); ... } либо обход ключей: for (K key : map.keySet())
    private boolean isKeyChecked(VariableDeclarator variable) {
        if (isKeyFromKeySet(variable)) {
            return true;
        }
        MethodCallExpr get =
                Nodes.unwrap(variable.getInitializer().orElseThrow()).asMethodCallExpr();
        String read = get.toString();
        return Guards.isProven(
                variable,
                (check, truth) -> provesNonNull(check, truth, read)
                        || truth
                                && GET.equals(get.getNameAsString())
                                && check instanceof MethodCallExpr contains
                                && CONTAINS_KEY.equals(contains.getNameAsString())
                                && contains.getScope().equals(get.getScope())
                                && contains.getArguments().equals(get.getArguments()),
                call -> assertsNonNull(call, read));
    }

    private boolean isKeyFromKeySet(VariableDeclarator variable) {
        Optional<MethodCallExpr> get = variable.getInitializer()
                .map(Nodes::unwrap)
                .filter(Expression::isMethodCallExpr)
                .map(Expression::asMethodCallExpr)
                .filter(call ->
                        call.getScope().isPresent() && call.getArguments().size() == 1);
        if (get.isEmpty()) {
            return false;
        }
        String keys = get.get().getScope().get() + KEY_SET;
        // Set<String> profiles = map.keySet(); for (String profile : profiles) map.get(profile)
        Predicate<Expression> isKeySet = iterable -> iterable.toString().equals(keys)
                || LocalTypes.findInitializer(iterable)
                        .filter(initializer -> initializer.toString().equals(keys))
                        .isPresent();
        // for (Object key : map.keySet()) { String name = (String) key; map.get(name) }: ключ тот же, под другим именем
        Expression argument = withoutCast(get.get().getArgument(0));
        Optional<Expression> origin = LocalTypes.findInitializer(argument).map(this::withoutCast);
        String key = argument.toString();
        String alias =
                origin.filter(Expression::isNameExpr).map(Expression::toString).orElse(key);
        // Iterator it = map.keySet().iterator(); while (it.hasNext()) { String name = (String) it.next(); map.get(name)
        // }
        boolean fromIterator = origin.filter(value -> value.isMethodCallExpr()
                        && NEXT.equals(value.asMethodCallExpr().getNameAsString()))
                .flatMap(value -> value.asMethodCallExpr().getScope())
                .flatMap(LocalTypes::findInitializer)
                .filter(iterator -> iterator.toString().equals(keys + ITERATOR))
                .isPresent();
        if (fromIterator) {
            return true;
        }
        Node current = variable.getParentNode().orElse(null);
        while (current != null) {
            if (current instanceof ForEachStmt loop && isKeySet.test(loop.getIterable())) {
                String loopVariable = loop.getVariable().getVariable(0).getNameAsString();
                if (loopVariable.equals(key) || loopVariable.equals(alias)) {
                    return true;
                }
            }
            current = current.getParentNode().orElse(null);
        }
        return false;
    }

    private Expression withoutCast(Expression expression) {
        Expression value = Nodes.unwrap(expression);
        return value.isCastExpr() ? Nodes.unwrap(value.asCastExpr().getExpression()) : value;
    }

    private boolean provesNonNull(Expression check, boolean truth, String name) {
        if (check instanceof BinaryExpr binary
                && (binary.getOperator() == BinaryExpr.Operator.EQUALS
                        || binary.getOperator() == BinaryExpr.Operator.NOT_EQUALS)) {
            boolean equal = truth == (binary.getOperator() == BinaryExpr.Operator.EQUALS);
            return comparedWith(binary.getLeft(), binary.getRight(), name, equal)
                    || comparedWith(binary.getRight(), binary.getLeft(), name, equal);
        }
        if (check.isInstanceOfExpr()) {
            return truth
                    && Nodes.unwrap(check.asInstanceOfExpr().getExpression())
                            .toString()
                            .equals(name);
        }
        return check instanceof MethodCallExpr test
                && test.getArguments().size() == 1
                && (truth ? POSITIVE_TESTS : NEGATIVE_TESTS).contains(test.getNameAsString())
                && Nodes.unwrap(test.getArgument(0)).toString().equals(name);
    }

    private boolean comparedWith(Expression left, Expression right, String name, boolean equal) {
        return (equal ? Nodes.unwrap(right).isThisExpr() : Nodes.unwrap(right).isNullLiteralExpr())
                && Nodes.unwrap(left).toString().equals(name);
    }

    private boolean assertsNonNull(MethodCallExpr call, String name) {
        return ASSERTIONS.contains(call.getNameAsString())
                && !call.getArguments().isEmpty()
                && Nodes.unwrap(call.getArgument(0)).toString().equals(name);
    }

    // Первое обращение value.method() или value.field, до которого выполнение доходит без проверки на null
    private Optional<NameExpr> findUncheckedUse(VariableDeclarator variable, Node callable) {
        String name = variable.getNameAsString();
        ReachingDefinitions definitions =
                ConstantValues.isReassigned(variable) ? ReachingDefinitions.of(callable) : null;
        for (NameExpr usage : callable.findAll(NameExpr.class)) {
            // Та же переменная, а не другая с тем же именем: for (Override override : ...) в соседнем цикле
            if (!usage.getNameAsString().equals(name)
                    || LocalTypes.findDeclaration(usage)
                            .filter(declaration -> declaration != variable)
                            .isPresent()) {
                continue;
            }
            Node parent = usage.getParentNode().orElse(null);
            boolean isDereference = parent instanceof MethodCallExpr call
                            && call.getScope().filter(scope -> scope == usage).isPresent()
                    || parent instanceof FieldAccessExpr;
            if (!isDereference) {
                continue;
            }
            // Новое значение после чтения не защищает это чтение. При слиянии присваиваний
            // (if (value == null) value = fallback) не приписываем исходный null новому значению.
            if (definitions != null
                    && definitions
                            .definitionsOf(usage)
                            .filter(reached -> reached.size() == 1 && reached.contains(variable))
                            .isEmpty()) {
                continue;
            }
            if (!Guards.isProven(
                    usage, (check, truth) -> provesNonNull(check, truth, name), call -> assertsNonNull(call, name))) {
                return Optional.of(usage);
            }
        }
        return Optional.empty();
    }
}
