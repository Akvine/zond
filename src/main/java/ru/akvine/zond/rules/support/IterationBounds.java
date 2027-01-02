package ru.akvine.zond.rules.support;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.EnumDeclaration;
import com.github.javaparser.ast.body.FieldDeclaration;
import com.github.javaparser.ast.body.TypeDeclaration;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.ArrayCreationExpr;
import com.github.javaparser.ast.expr.ArrayInitializerExpr;
import com.github.javaparser.ast.expr.AssignExpr;
import com.github.javaparser.ast.expr.BinaryExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.FieldAccessExpr;
import com.github.javaparser.ast.expr.LambdaExpr;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.MethodReferenceExpr;
import com.github.javaparser.ast.expr.NameExpr;
import com.github.javaparser.ast.expr.UnaryExpr;
import com.github.javaparser.ast.expr.VariableDeclarationExpr;
import com.github.javaparser.ast.stmt.DoStmt;
import com.github.javaparser.ast.stmt.ForEachStmt;
import com.github.javaparser.ast.stmt.ForStmt;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.Set;
import ru.akvine.zond.loaders.ProjectDeclarations;

/** Верхняя граница числа элементов на входе конкретной операции, до выполнения её лямбды. */
public final class IterationBounds {
    private static final long UNKNOWN = -1;
    private static final int MAX_STEPS = 24;
    public static final int SMALL_INPUT = 20;
    private static final Set<String> STREAMS = Set.of("Stream", "IntStream", "LongStream", "DoubleStream");
    private static final Set<String> PRESERVING = Set.of(
            "filter", "map", "mapToObj", "mapToInt", "mapToLong", "mapToDouble",
            "peek", "boxed", "asLongStream", "asDoubleStream", "distinct", "sorted",
            "sequential", "parallel", "unordered", "onClose", "takeWhile", "dropWhile", "toList");
    private static final Set<String> COLLECTORS = Set.of(
            "toMap", "toConcurrentMap", "toUnmodifiableMap", "groupingBy", "groupingByConcurrent",
            "partitioningBy", "mapping", "filtering", "flatMapping");

    private IterationBounds() {}

    public static boolean atMostOne(Expression source) {
        long bound = upperBound(source, MAX_STEPS);
        return bound == 0 || bound == 1;
    }

    /** Порог для оценки стоимости обходов. Для правил корректности по-прежнему важен даже второй вызов. */
    public static boolean isSmallIteration(Node iteration) {
        if (iteration instanceof DoStmt loop) {
            return RandomDraw.singlePass(loop);
        }
        if (iteration instanceof ForStmt loop) {
            return atMost(loop, SMALL_INPUT);
        }
        if (iteration instanceof ForEachStmt loop) {
            return isSmallSource(loop.getIterable()) || GuardedSize.smallSource(loop.getIterable(), loop);
        }
        return iteration instanceof LambdaExpr lambda
                && lambda.getParentNode().orElse(null) instanceof MethodCallExpr call
                && invocationSource(call).filter(IterationBounds::isSmallSource).isPresent();
    }

    public static boolean isSmallSource(Expression expression) {
        return isSmallBound(upperBound(expression, MAX_STEPS));
    }

    public static boolean isSmallBound(long bound) {
        return bound >= 0 && bound <= SMALL_INPUT;
    }

    /** Для простого счётчика проверяем возможность второго прохода, включая переполнение. */
    public static boolean atMostOne(ForStmt loop) {
        return atMost(loop, 1);
    }

    /** Число элементов за один запуск ближайшего цикла. Лимит после операции на неё не влияет. */
    public static OptionalLong repetitionBound(Node site) {
        long bound = UNKNOWN;
        if (site instanceof MethodReferenceExpr reference) {
            bound = MethodReferences.perElementOperation(reference)
                    .flatMap(IterationBounds::invocationSource)
                    .map(source -> upperBound(source, MAX_STEPS)).orElse(UNKNOWN);
        } else {
            Node iteration = Loops.enclosingIteration(site).orElse(null);
            if (iteration instanceof ForEachStmt loop) {
                bound = upperBound(loop.getIterable(), MAX_STEPS);
            } else if (iteration instanceof ForStmt loop && (loop.getBody() == site || loop.getBody().isAncestorOf(site))) {
                bound = counterBound(loop);
            } else if (iteration instanceof LambdaExpr lambda
                    && lambda.getParentNode().orElse(null) instanceof MethodCallExpr call) {
                bound = invocationSource(call).map(source -> upperBound(source, MAX_STEPS)).orElse(UNKNOWN);
            }
        }
        return bound >= 0 ? OptionalLong.of(bound) : OptionalLong.empty();
    }

    private static boolean atMost(ForStmt loop, int limit) {
        long bound = counterBound(loop);
        return bound != UNKNOWN && bound <= limit;
    }

    public static long counterBound(ForStmt loop) {
        if (loop.getInitialization().size() != 1 || loop.getUpdate().size() != 1
                || !(loop.getInitialization().get(0) instanceof VariableDeclarationExpr declaration)
                || declaration.getVariables().size() != 1
                || !(loop.getCompare().orElse(null) instanceof BinaryExpr test)
                || !(test.getLeft() instanceof NameExpr name)
                || !(loop.getUpdate().get(0) instanceof UnaryExpr update)
                || !name.equals(update.getExpression())) {
            return UNKNOWN;
        }
        VariableDeclarator counter = declaration.getVariable(0);
        if (!counter.getNameAsString().equals(name.getNameAsString())
                || !Set.of("int", "long").contains(counter.getTypeAsString())) {
            return UNKNOWN;
        }
        long start = counter.getInitializer().map(IterationBounds::nonNegative).orElse(UNKNOWN);
        boolean ascending = update.getOperator() == UnaryExpr.Operator.POSTFIX_INCREMENT
                || update.getOperator() == UnaryExpr.Operator.PREFIX_INCREMENT;
        boolean descending = update.getOperator() == UnaryExpr.Operator.POSTFIX_DECREMENT
                || update.getOperator() == UnaryExpr.Operator.PREFIX_DECREMENT;
        long end = ascending && test.getRight() instanceof FieldAccessExpr field
                        && field.getNameAsString().equals("length")
                ? upperBound(field.getScope(), MAX_STEPS)
                : nonNegative(test.getRight());
        if (ascending && end < 0 && test.getRight() instanceof MethodCallExpr size && size.getArguments().isEmpty()
                && size.getNameAsString().equals("size") && size.getScope().isPresent()) {
            Expression collection = size.getScope().get();
            Node input = LocalTypes.aliasRoot(collection).orElse(null);
            if (input != null && !ConstantValues.isReassigned(input) && LinearSources.isCollection(collection)
                    && loop.getBody().findFirst(MethodCallExpr.class, call -> GuardedSize.grows(call, input)).isEmpty()) {
                end = upperBound(collection, MAX_STEPS);
            }
        }
        if (start == UNKNOWN || end == UNKNOWN) {
            return UNKNOWN;
        }
        long maximum = counter.getTypeAsString().equals("int") ? Integer.MAX_VALUE : Long.MAX_VALUE;
        long bound = switch (test.getOperator()) {
            case LESS -> ascending && end <= maximum ? Math.max(0, end - start) : UNKNOWN;
            case LESS_EQUALS -> ascending && end < maximum ? Math.max(0, end - start + 1) : UNKNOWN;
            case GREATER -> descending ? Math.max(0, start - end) : UNKNOWN;
            case GREATER_EQUALS -> descending && start - end < Long.MAX_VALUE ? Math.max(0, start - end + 1) : UNKNOWN;
            default -> UNKNOWN;
        };
        if (bound < 0 || loop.getBody().findFirst(AssignExpr.class, a -> name.equals(a.getTarget())).isPresent()
                || loop.getBody().findFirst(UnaryExpr.class, u -> name.equals(u.getExpression())).isPresent()) {
            return UNKNOWN;
        }
        return bound;
    }

    public static boolean singleInvocation(MethodCallExpr operation) {
        return invocationSource(operation).filter(IterationBounds::atMostOne).isPresent()
                || PublisherCardinality.atMostOnce(operation);
    }

    public static Optional<Expression> invocationSource(MethodCallExpr operation) {
        // Функцию фабрики коллектора вызывает collect на внешнем потоке.
        if (COLLECTORS.contains(operation.getNameAsString())) {
            if (!(operation.getParentNode().orElse(null) instanceof MethodCallExpr terminal)
                    || !terminal.getNameAsString().equals("collect")
                    || terminal.getArguments().size() != 1 || terminal.getArgument(0) != operation) {
                return Optional.empty();
            }
            operation = terminal;
        }
        return operation.getScope();
    }

    public static long upperBound(Expression expression, int remaining) {
        if (remaining <= 0) {
            return UNKNOWN;
        }
        Expression source = Nodes.unwrap(expression);
        if (source instanceof ArrayInitializerExpr array) {
            return array.getValues().size();
        }
        if (source instanceof ArrayCreationExpr array) {
            if (array.getInitializer().isPresent()) {
                return array.getInitializer().get().getValues().size();
            }
            return array.getLevels().getFirst().flatMap(level -> level.getDimension())
                    .map(IterationBounds::nonNegative).orElse(UNKNOWN);
        }
        if (source.isNameExpr() || source.isFieldAccessExpr()) {
            Node declaration = LocalTypes.findDeclaration(source).orElse(null);
            if (!(declaration instanceof VariableDeclarator variable) || variable.getInitializer().isEmpty()) {
                return UNKNOWN;
            }
            if (variable.getParentNode().orElse(null) instanceof FieldDeclaration field) {
                if (!field.isFinal()) {
                    return UNKNOWN;
                }
            } else if (ConstantValues.isReassigned(variable)) {
                return UNKNOWN;
            }
            return upperBound(variable.getInitializer().get(), remaining - 1);
        }
        if (!(source instanceof MethodCallExpr call)) {
            return UNKNOWN;
        }
        long enumSize = enumSize(call);
        if (enumSize != UNKNOWN || call.getScope().isEmpty()) {
            return enumSize;
        }
        Expression receiver = Nodes.unwrap(call.getScope().get());
        String method = call.getNameAsString();
        int arguments = call.getArguments().size();
        if (arguments == 0 && method.equals("getContent")) {
            Expression page = LocalTypes.initialExpression(receiver);
            return page instanceof MethodCallExpr query ? PageCardinality.rows(query) : UNKNOWN;
        }
        if (arguments > 0 && (method.startsWith("find") || method.startsWith("read")
                || method.startsWith("get") || method.startsWith("query"))) {
            long rows = PageCardinality.rows(call);
            if (rows > 0) {
                return rows;
            }
        }
        if (method.equals("copyOf") && arguments == 1 && (LibrarySymbols.on(call, "java.util.List")
                || LibrarySymbols.on(call, "java.util.Set") || LibrarySymbols.on(call, "java.util.Map"))) {
            return upperBound(call.getArgument(0), remaining - 1);
        }
        if (method.equals("concat") && arguments == 2 && LibrarySymbols.on(call, "java.util.stream.Stream")) {
            int budget = Math.min(remaining - 1, 8);
            long left = upperBound(call.getArgument(0), budget);
            long right = upperBound(call.getArgument(1), budget);
            return left >= 0 && right >= 0 && left <= Long.MAX_VALUE - right ? left + right : UNKNOWN;
        }
        if (method.equals("limit") && arguments == 1 && isStream(receiver)) {
            long limit = PageCardinality.ceiling(call.getArgument(0));
            if (limit == 0 || limit == 1) {
                return limit;
            }
            long input = upperBound(receiver, remaining - 1);
            return limit == UNKNOWN ? input : input == UNKNOWN ? limit : Math.min(limit, input);
        }
        if (method.equals("skip") && arguments == 1 && isStream(receiver)) {
            long input = upperBound(receiver, remaining - 1);
            long skipped = nonNegative(call.getArgument(0));
            return input == UNKNOWN || skipped == UNKNOWN ? input : Math.max(0, input - skipped);
        }
        if (method.equals("subList") && arguments == 2 && LinearSources.isList(receiver)) {
            long left = nonNegative(call.getArgument(0));
            long right = PageCardinality.ceiling(call.getArgument(1));
            if (left >= 0 && right >= left) {
                return right - left;
            }
            return upperBound(receiver, remaining - 1);
        }
        if (arguments == 0 && LinearSources.mapView(call)) {
            return upperBound(receiver, remaining - 1);
        }
        if (PRESERVING.contains(method)
                || arguments == 0 && (method.equals("stream") || method.equals("parallelStream"))) {
            return upperBound(receiver, remaining - 1);
        }
        // flatMap, mapMulti и неизвестные операции могут породить сколько угодно элементов.
        if (receiver instanceof MethodCallExpr) {
            return UNKNOWN;
        }
        String owner = receiver.toString();
        if (owner.startsWith("java.util.stream.")) {
            owner = owner.substring("java.util.stream.".length());
        } else if (owner.startsWith("java.util.")) {
            owner = owner.substring("java.util.".length());
        }
        if (owner.equals("Arrays") && method.equals("stream") && arguments == 1) {
            return upperBound(call.getArgument(0), remaining - 1);
        }
        if (owner.equals("Collections")) {
            return switch (method) {
                case "emptyList", "emptySet", "emptyMap" -> 0;
                case "singletonList", "singleton", "singletonMap" -> 1;
                default -> UNKNOWN;
            };
        }
        if (owner.equals("Map") && method.equals("of") && arguments % 2 == 0) {
            return arguments / 2;
        }
        if (owner.equals("Map") && method.equals("ofEntries")) {
            if (arguments != 1) {
                return arguments;
            }
            Expression entry = Nodes.unwrap(call.getArgument(0));
            return entry instanceof MethodCallExpr factory && factory.getNameAsString().equals("entry")
                    ? 1 : upperBound(entry, remaining - 1);
        }
        if (STREAMS.contains(owner)) {
            if (method.equals("empty")) {
                return 0;
            }
            if (method.equals("ofNullable")) {
                return 1;
            }
            if (arguments == 2 && (method.equals("range") || method.equals("rangeClosed"))) {
                long first = nonNegative(call.getArgument(0));
                long last = nonNegative(call.getArgument(1));
                if (first == UNKNOWN || last == UNKNOWN || last == Long.MAX_VALUE) {
                    return UNKNOWN;
                }
                return Math.max(0, last - first + (method.equals("rangeClosed") ? 1 : 0));
            }
        }
        if (method.equals("of") && (STREAMS.contains(owner) || owner.equals("List") || owner.equals("Set"))
                || method.equals("asList") && owner.equals("Arrays")) {
            // Один аргумент может быть массивом, переданным как varargs.
            if (arguments == 1) {
                Expression argument = Nodes.unwrap(call.getArgument(0));
                if (singleElement(argument)) {
                    return 1;
                }
                if (argument.isArrayCreationExpr() || LocalTypes.typeOf(argument)
                        .map(type -> type.endsWith("[]") || type.equals("var")).orElse(true)) {
                    return upperBound(argument, remaining - 1);
                }
            }
            return arguments;
        }
        return UNKNOWN;
    }

    /** У get() списка массивов varargs разворачивает массив, у списка сущностей передаёт один объект. */
    public static boolean singleElement(Expression value) {
        if (!(value instanceof MethodCallExpr call) || call.getScope().isEmpty()
                || !Evidence.named(call, "get", "getFirst", "getLast")) {
            return false;
        }
        Expression scope = call.getScope().get();
        return LinearSources.isList(scope) && LibraryTypes.declared(scope)
                .flatMap(type -> LibraryTypes.argument(type, 0))
                .flatMap(type -> type.toClassOrInterfaceType())
                .filter(type -> LibraryTypes.parameter(type, type.getNameAsString()).isEmpty()).isPresent();
    }

    /** Проверяем объявление enum. Одноимённый метод values у словаря возвращает живое представление. */
    public static long enumSize(MethodCallExpr call) {
        String method = call.getNameAsString();
        String name;
        if (method.equals("values") && call.getArguments().isEmpty()) {
            if (call.getScope().isEmpty()) {
                for (Node scope = call; scope != null; scope = scope.getParentNode().orElse(null)) {
                    if (scope instanceof TypeDeclaration<?> type) {
                        return type instanceof EnumDeclaration enumeration ? enumeration.getEntries().size() : UNKNOWN;
                    }
                }
                return UNKNOWN;
            }
            Expression receiver = call.getScope().orElseThrow();
            if ((!receiver.isNameExpr() && !receiver.isFieldAccessExpr()) || LocalTypes.findDeclaration(receiver).isPresent()) {
                return UNKNOWN;
            }
            name = Nodes.text(receiver);
        } else if (method.equals("allOf") && call.getArguments().size() == 1 && call.getArgument(0).isClassExpr()
                && LibrarySymbols.on(call, "java.util.EnumSet")) {
            name = call.getArgument(0).asClassExpr().getType().asString();
        } else if (method.equals("getEnumConstants") && call.getArguments().isEmpty()
                && call.getScope().filter(Expression::isClassExpr).isPresent()) {
            name = call.getScope().orElseThrow().asClassExpr().getType().asString();
        } else {
            return UNKNOWN;
        }
        return ProjectDeclarations.of(call).find(name, call).filter(EnumDeclaration.class::isInstance)
                .map(type -> (long) type.asEnumDeclaration().getEntries().size()).orElse(UNKNOWN);
    }

    // У одноимённой операции прикладного объекта нет контракта Stream.limit.
    public static boolean isStream(Expression expression) {
        Expression current = expression;
        for (int step = 0; step < MAX_STEPS && current instanceof MethodCallExpr call; step++) {
            String name = call.getNameAsString();
            if (name.equals("stream") || name.equals("parallelStream") || name.equals("lines")
                    || name.equals("chars") || name.equals("codePoints")) {
                return true;
            }
            if (call.getScope().isEmpty()) {
                break;
            }
            current = Nodes.unwrap(call.getScope().get());
            if (current instanceof NameExpr owner && STREAMS.contains(owner.getNameAsString())) {
                return true;
            }
            if (current instanceof FieldAccessExpr owner && STREAMS.contains(owner.getNameAsString())
                    && owner.getScope().toString().equals("java.util.stream")) {
                return true;
            }
        }
        return LocalTypes.typeOf(expression).filter(STREAMS::contains).isPresent();
    }

    public static long nonNegative(Expression expression) {
        return ConstantValues.evaluate(expression)
                .filter(Long.class::isInstance)
                .map(Long.class::cast)
                .filter(value -> value >= 0)
                .orElse(UNKNOWN);
    }
}
