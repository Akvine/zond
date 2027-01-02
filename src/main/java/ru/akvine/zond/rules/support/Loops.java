package ru.akvine.zond.rules.support;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.BodyDeclaration;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.TypeDeclaration;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.LambdaExpr;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.stmt.BlockStmt;
import com.github.javaparser.ast.stmt.BreakStmt;
import com.github.javaparser.ast.stmt.DoStmt;
import com.github.javaparser.ast.stmt.ForEachStmt;
import com.github.javaparser.ast.stmt.ForStmt;
import com.github.javaparser.ast.stmt.IfStmt;
import com.github.javaparser.ast.stmt.LabeledStmt;
import com.github.javaparser.ast.stmt.ReturnStmt;
import com.github.javaparser.ast.stmt.Statement;
import com.github.javaparser.ast.stmt.SwitchStmt;
import com.github.javaparser.ast.stmt.TryStmt;
import com.github.javaparser.ast.stmt.WhileStmt;
import lombok.experimental.UtilityClass;

import java.util.ArrayDeque;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Код, который выполняется многократно: тело цикла либо лямбда поэлементной операции (forEach, map, filter)
 */
@UtilityClass
public class Loops {
    private static final Set<String> WEB_FILTERS = Set.of(
            "org.springframework.web.reactive.function.client.ExchangeFilterFunction",
            "org.springframework.web.reactive.function.server.HandlerFilterFunction",
            "org.springframework.web.servlet.function.HandlerFilterFunction",
            "org.springframework.web.server.WebFilter");
    // Операции, которые выполняют лямбду для каждого элемента
    private final static Set<String> ITERATING_METHODS = Set.of(
            "forEach", "forEachOrdered", "map", "flatMap", "filter", "peek", "anyMatch", "allMatch", "noneMatch",
            "mapToInt", "mapToLong", "mapToDouble", "mapToObj", "flatMapToInt", "flatMapToLong", "flatMapToDouble",
            "mapMulti", "mapMultiToInt", "mapMultiToLong", "mapMultiToDouble", "removeIf", "replaceAll",
            // Функции коллекторов: Collectors.toMap(s -> UUID.randomUUID(), identity()) - ключ на каждый элемент
            "toMap", "toConcurrentMap", "toUnmodifiableMap", "groupingBy", "groupingByConcurrent", "partitioningBy",
            "mapping", "filtering", "flatMapping", "reduce",
            // Операции, которые есть только у потока Reactor (Flux): лямбда выполняется для каждого элемента
            "concatMap", "flatMapSequential", "switchMap");

    // Методы, которые есть и у стрима, и у Optional
    private final static Set<String> OPTIONAL_METHODS = Set.of("map", "flatMap", "filter");
    private final static Set<String> OPTIONAL_SOURCES =
            Set.of("findById", "findFirst", "findAny", "findOne", "ofNullable", "max", "min");
    // Методы, которые есть у Optional и которых нет у стрима
    private final static Set<String> OPTIONAL_ENDINGS = Set.of(
            "orElse", "orElseGet", "orElseThrow", "isPresent", "ifPresent", "ifPresentOrElse", "isEmpty", "or", "get");
    private final static String OPTIONAL = "Optional";
    private final static Set<String> OPTIONAL_TYPES = Set.of("Optional", "OptionalInt", "OptionalLong", "OptionalDouble");
    private final static Pattern OPTIONAL_NAME = Pattern.compile("(?i).*optional$|^(optional|maybe).*|.*Opt$");

    // Обертки над одним значением: их map, flatMap и filter выполняют лямбду не больше одного раза
    private final static Set<String> SINGLE_VALUE_TYPES = Set.of(
            "Mono", "CompletableFuture", "CompletionStage", "Single", "Maybe", "Uni", "Try", "Either", "Option",
            "Validation", "ListenableFuture");
    // Операции Reactor, после которых от потока остается одно значение (Mono): flux.collectList().map(list -> ...)
    private final static Set<String> SINGLE_VALUE_SOURCES = Set.of(
            "collectList", "collectSortedList", "collectMap", "collectMultimap", "next", "single", "singleOrEmpty",
            "last", "elementAt", "count", "hasElements", "hasElement", "then", "thenReturn", "bodyToMono", "toEntity",
            "toBodilessEntity", "exchangeToMono", "justOrEmpty", "fromCallable", "fromSupplier", "fromFuture");
    // Операции, после которых Mono остается Mono
    private final static Set<String> SINGLE_VALUE_PRESERVING = Set.of(
            "map", "flatMap", "filter", "filterWhen", "doOnNext", "doOnSuccess", "doOnError", "doOnSubscribe",
            "doOnTerminate", "doFinally", "doOnCancel", "onErrorResume", "onErrorReturn", "onErrorMap", "switchIfEmpty",
            "defaultIfEmpty", "log", "timeout", "retry", "retryWhen", "subscribeOn", "publishOn", "cache", "checkpoint",
            "contextWrite", "zipWith", "zipWhen", "delayElement", "cast", "ofType", "handle", "tap", "hide", "name",
            "tag");

    /**
     * @return цикл или лямбда, внутри которых узел выполняется на каждой итерации
     */
    public Optional<Node> enclosingIteration(Node node) {
        Node child = node;
        Node current = node.getParentNode().orElse(null);
        while (current != null && !(current instanceof BodyDeclaration<?>)) {
            // for (User user : repository.findAll()) - источник цикла вычисляется один раз
            if (current instanceof ForEachStmt loop && loop.getBody() == child
                    && !IterationBounds.atMostOne(loop.getIterable())) {
                return Optional.of(current);
            }
            // Инициализация for выполняется один раз, условие, шаг и тело - на каждой итерации
            Node part = child;
            if (current instanceof ForStmt loop && loop.getInitialization().stream().noneMatch(init -> init == part)) {
                // Сравнение счётчика с границей выполняется и на выходе из цикла.
                if (loop.getCompare().orElse(null) == child || !IterationBounds.atMostOne(loop)) {
                    return Optional.of(current);
                }
            }
            if (current instanceof WhileStmt || current instanceof DoStmt loop
                    && !(loop.getCondition().isBooleanLiteralExpr()
                            && !loop.getCondition().asBooleanLiteralExpr().getValue())) {
                return Optional.of(current);
            }
            if (current instanceof LambdaExpr lambda) {
                if (lambda.getParentNode().orElse(null) instanceof MethodCallExpr call && LazyPipeline.dormant(call)) {
                    return Optional.empty();
                }
                if (isIteratingLambda(lambda)) {
                    return Optional.of(current);
                }
            }
            child = current;
            current = current.getParentNode().orElse(null);
        }
        return Optional.empty();
    }

    public boolean isRepeated(Node node) {
        return enclosingIteration(node).isPresent();
    }

    /**
     * restartClaimedTask(task); return; - после вызова цикл заканчивается, операция выполняется один раз
     */
    public boolean endsIteration(Node node) {
        Optional<Statement> statement = node.findAncestor(Statement.class);
        if (statement.isEmpty()) {
            return false;
        }
        // Вызов в условии или шаге цикла может повторяться, даже если за всем циклом стоит return.
        if (statement.get() instanceof ForStmt || statement.get() instanceof WhileStmt
                || statement.get() instanceof DoStmt) {
            return false;
        }
        if (statement.get().isReturnStmt() || statement.get().isThrowStmt()) {
            return exitsRepeatedScope(statement.get()) && !canResume(statement.get());
        }
        return exitsAfter(statement.get());
    }

    /** Проверяет выход из внешнего цикла после целого оператора, включая вложенный for или while. */
    public boolean exitsAfter(Statement statement) {
        Optional<Node> parent = statement.getParentNode();
        if (parent.isEmpty() || !(parent.get() instanceof BlockStmt block)) {
            return false;
        }
        Statement current = statement;
        BlockStmt enclosing = block;
        for (int step = 0; step < 8; step++) {
            if (endsAfter(current, enclosing)) {
                return true;
            }
            Node container = enclosing.getParentNode().orElse(null);
            if (container instanceof TryStmt attempt && attempt.getTryBlock() == enclosing
                    && attempt.getCatchClauses().isEmpty() && attempt.getFinallyBlock().isEmpty()) {
                current = attempt;
            } else if (container instanceof IfStmt branch) {
                current = branch;
            } else {
                return false;
            }
            if (!(current.getParentNode().orElse(null) instanceof BlockStmt outer)) {
                return false;
            }
            enclosing = outer;
        }
        return false;
    }

    /** Несколько вычислений между вызовом и безусловным выходом не образуют следующей итерации. */
    public boolean endsAfter(Statement current, BlockStmt block) {
        boolean found = false;
        for (Statement next : block.getStatements()) {
            if (!found) {
                found = next == current;
                continue;
            }
            if (alwaysExits(next, 0)) {
                return true;
            }
            if (!current.isExpressionStmt() || !(next.isExpressionStmt() || next.isEmptyStmt())
                    || block.findAncestor(TryStmt.class).isPresent()) {
                return false;
            }
        }
        return false;
    }

    /** Выход также возможен через постоянное условие или обе ветви if. */
    public boolean alwaysExits(Statement statement, int depth) {
        if (depth >= 8) {
            return false;
        }
        if (statement instanceof BreakStmt stop) {
            return exitsOuterLoop(stop) && !canResume(stop);
        }
        if (statement.isThrowStmt() || statement.isReturnStmt()) {
            return exitsRepeatedScope(statement) && !canResume(statement);
        }
        if (statement instanceof BlockStmt block && block.getStatements().size() == 1) {
            return alwaysExits(block.getStatement(0), depth + 1);
        }
        if (statement instanceof IfStmt branch && branch.findAncestor(TryStmt.class).filter(Loops::isRepeated).isEmpty()) {
            Boolean condition = ConstantValues.condition(branch.getCondition())
                    .or(() -> IterationNulls.condition(branch.getCondition())).orElse(null);
            if (!Boolean.FALSE.equals(condition) && !alwaysExits(branch.getThenStmt(), depth + 1)) {
                return false;
            }
            return Boolean.TRUE.equals(condition)
                    || branch.getElseStmt().filter(other -> alwaysExits(other, depth + 1)).isPresent();
        }
        return false;
    }

    // Внутренний catch или finally с continue может вернуть управление к месту выхода.
    public boolean canResume(Statement exit) {
        BlockStmt body = null;
        boolean hasHandler = false;
        for (Node owner = exit; owner != null && !(owner instanceof BodyDeclaration<?>)
                && !(owner instanceof LambdaExpr); owner = owner.getParentNode().orElse(null)) {
            if (owner instanceof TryStmt attempt) {
                hasHandler |= attempt.getFinallyBlock().isPresent() || exit.isThrowStmt()
                        && !attempt.getCatchClauses().isEmpty() && Nodes.isInside(exit, attempt.getTryBlock());
            }
            if (owner instanceof BlockStmt block) {
                body = block;
            }
        }
        if (!hasHandler || body == null) {
            return false;
        }
        ControlFlow flow = new ControlFlow(body);
        if (!flow.complete()) {
            return true;
        }
        ArrayDeque<ControlFlow.Block> queue = new ArrayDeque<>();
        Set<ControlFlow.Block> seen = new HashSet<>();
        for (ControlFlow.Block start : flow.blocks(exit)) {
            queue.addAll(start.next());
        }
        while (!queue.isEmpty()) {
            ControlFlow.Block next = queue.removeFirst();
            if (next.node() == exit) {
                return true;
            }
            if (seen.add(next)) {
                queue.addAll(next.next());
            }
        }
        return false;
    }

    // return внутри map завершает обработку текущего элемента, сам поток продолжает работу.
    public boolean exitsRepeatedScope(Statement exit) {
        return exit.findAncestor(LambdaExpr.class)
                .map(lambda -> !isIteratingLambda(lambda) && !isRepeated(lambda))
                .orElse(true);
    }

    // Выход из switch или внутреннего for не мешает вызову на следующей внешней итерации.
    public boolean exitsOuterLoop(BreakStmt stop) {
        Node enclosing = stop.getParentNode().orElse(null);
        while (enclosing != null && !(enclosing instanceof BodyDeclaration<?>)
                && !(enclosing instanceof LambdaExpr)) {
            if (stop.getLabel().isPresent()) {
                if (enclosing instanceof LabeledStmt label
                        && label.getLabel().asString().equals(stop.getLabel().get().asString())) {
                    return !isRepeated(label);
                }
            } else if (enclosing instanceof ForStmt || enclosing instanceof ForEachStmt
                    || enclosing instanceof WhileStmt || enclosing instanceof DoStmt || enclosing instanceof SwitchStmt) {
                return !isRepeated(enclosing);
            }
            enclosing = enclosing.getParentNode().orElse(null);
        }
        return false;
    }

    /**
     * @return true, если переменная объявлена до цикла, а не заново на каждой итерации
     */
    public boolean isDeclaredOutside(Node iteration, Node declaration) {
        return !Nodes.isInside(declaration, iteration);
    }

    // optional.map(value -> ...) выполняет лямбду не больше одного раза - это не перебор
    private boolean isOnOptional(MethodCallExpr call) {
        return OPTIONAL_METHODS.contains(call.getNameAsString())
                && (call.getScope().filter(Loops::isOptional).isPresent() || endsAsOptional(call));
    }

    /**
     * mono.flatMap(post -> findPrevious(post)), client.fetch(name).filter(...).map(...): у Mono, CompletableFuture
     * и других оберток над одним значением лямбда выполняется не больше одного раза - это не перебор. Обертка
     * узнается по типу, по началу цепочки (Mono.just(...), flux.collectList()) либо по тому, что цепочку
     * без сворачивающих операций возвращает метод с результатом Mono
     */
    private boolean isOnSingleValue(MethodCallExpr call) {
        return OPTIONAL_METHODS.contains(call.getNameAsString())
                && (call.getScope().filter(Loops::isSingleValue).isPresent() || endsAsSingleValue(call));
    }

    private boolean isSingleValue(Expression expression) {
        Expression value = Nodes.unwrap(expression);
        if (LocalTypes.typeOf(value).filter(SINGLE_VALUE_TYPES::contains).isPresent()) {
            return true;
        }
        if (!value.isMethodCallExpr()) {
            return false;
        }
        MethodCallExpr source = value.asMethodCallExpr();
        if (SINGLE_VALUE_SOURCES.contains(source.getNameAsString())
                || source.getScope().map(MethodCalls::receiverName).filter(SINGLE_VALUE_TYPES::contains).isPresent()) {
            return true;
        }
        return SINGLE_VALUE_PRESERVING.contains(source.getNameAsString())
                && source.getScope().filter(Loops::isSingleValue).isPresent();
    }

    private boolean endsAsSingleValue(MethodCallExpr call) {
        MethodCallExpr last = call;
        for (MethodCallExpr next : StreamChains.callsAfter(call)) {
            // flux.map(...).collectList(): результат - Mono, но лямбду выполнили для каждого элемента потока
            if (!SINGLE_VALUE_PRESERVING.contains(next.getNameAsString())) {
                return false;
            }
            last = next;
        }
        Node holder = last.getParentNode().orElse(null);
        if (holder instanceof ReturnStmt) {
            return Nodes.enclosingCallable(last)
                    .filter(callable -> callable instanceof MethodDeclaration)
                    .map(callable -> LocalTypes.typeName(((MethodDeclaration) callable).getType()))
                    .filter(SINGLE_VALUE_TYPES::contains)
                    .isPresent();
        }
        return holder instanceof VariableDeclarator variable
                && SINGLE_VALUE_TYPES.contains(LocalTypes.typeName(variable.getType()));
    }

    /**
     * Чем цепочка кончается: found.flatMap(...).map(...).orElse(...), ...isPresent(), return ...map(...) из метода
     * с результатом Optional. У стрима таких продолжений нет, поэтому источник цепочки можно и не знать
     */
    private boolean endsAsOptional(MethodCallExpr call) {
        MethodCallExpr last = call;
        for (MethodCallExpr next : StreamChains.callsAfter(call)) {
            if (!OPTIONAL_METHODS.contains(next.getNameAsString())) {
                return OPTIONAL_ENDINGS.contains(next.getNameAsString());
            }
            last = next;
        }
        Node holder = last.getParentNode().orElse(null);
        if (holder instanceof ReturnStmt) {
            return Nodes.enclosingCallable(last)
                    .filter(callable -> callable instanceof MethodDeclaration)
                    .map(callable -> LocalTypes.typeName(((MethodDeclaration) callable).getType()))
                    .filter(OPTIONAL_TYPES::contains)
                    .isPresent();
        }
        return holder instanceof VariableDeclarator variable && OPTIONAL_TYPES.contains(LocalTypes.typeName(variable.getType()));
    }

    private boolean isOptional(Expression expression) {
        Expression value = Nodes.unwrap(expression);
        if (value.isNameExpr() && OPTIONAL_NAME.matcher(value.asNameExpr().getNameAsString()).matches()) {
            return true;
        }
        if (value.isMethodCallExpr()) {
            MethodCallExpr source = value.asMethodCallExpr();
            // repository.findById(id), stream.findFirst(), Optional.ofNullable(x)
            boolean returnsOptional = OPTIONAL_SOURCES.contains(source.getNameAsString())
                    || source.getScope().map(MethodCalls::receiverName).filter(OPTIONAL::equals).isPresent();
            // optional.filter(...).map(...): цепочка остается Optional
            boolean chained = OPTIONAL_METHODS.contains(source.getNameAsString())
                    && source.getScope().filter(Loops::isOptional).isPresent();
            if (returnsOptional || chained) {
                return true;
            }
        }
        return LocalTypes.typeOf(value).filter(OPTIONAL_TYPES::contains).isPresent();
    }

    // Второй аргумент web-фильтра продолжает обработку текущего запроса. В Stream.filter аргумент один.
    private boolean webFilter(MethodCallExpr call) {
        if (!call.getNameAsString().equals("filter") || call.getArguments().size() != 2) {
            return false;
        }
        Expression scope = call.getScope().orElse(null);
        if (scope == null || scope.isThisExpr()) {
            return call.findAncestor(TypeDeclaration.class).flatMap(type -> type.getFullyQualifiedName())
                    .filter(WEB_FILTERS::contains).isPresent();
        }
        return WEB_FILTERS.stream().anyMatch(type -> LibraryTypes.isType(scope, type));
    }

    // items.forEach(item -> ...), stream.map(item -> ...)
    private boolean isIteratingLambda(LambdaExpr lambda) {
        return lambda.getParentNode()
                .filter(parent -> parent instanceof MethodCallExpr)
                .map(parent -> (MethodCallExpr) parent)
                .filter(call -> ITERATING_METHODS.contains(call.getNameAsString()) && !webFilter(call) && !isOnOptional(call)
                        && !isOnSingleValue(call) && !IterationBounds.singleInvocation(call))
                .isPresent();
    }

    public static boolean skipsRest(Statement statement) {
        Statement exit = statement;
        if (exit instanceof BlockStmt block && block.getStatements().size() == 1) {
            exit = block.getStatement(0);
        }
        return exit.isContinueStmt() || alwaysExits(exit, 0);
    }
}
