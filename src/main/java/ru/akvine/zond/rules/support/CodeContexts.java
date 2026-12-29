package ru.akvine.zond.rules.support;

import com.github.javaparser.ast.DataKey;
import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.BodyDeclaration;
import com.github.javaparser.ast.body.ClassOrInterfaceDeclaration;
import com.github.javaparser.ast.body.ConstructorDeclaration;
import com.github.javaparser.ast.body.EnumDeclaration;
import com.github.javaparser.ast.body.FieldDeclaration;
import com.github.javaparser.ast.body.InitializerDeclaration;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.TypeDeclaration;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.AnnotationExpr;
import com.github.javaparser.ast.expr.AssignExpr;
import com.github.javaparser.ast.expr.ConditionalExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.LambdaExpr;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.MethodReferenceExpr;
import com.github.javaparser.ast.expr.NameExpr;
import com.github.javaparser.ast.expr.NullLiteralExpr;
import com.github.javaparser.ast.expr.ObjectCreationExpr;
import com.github.javaparser.ast.expr.UnaryExpr;
import com.github.javaparser.ast.nodeTypes.NodeWithArguments;
import com.github.javaparser.ast.stmt.BlockStmt;
import com.github.javaparser.ast.stmt.CatchClause;
import com.github.javaparser.ast.stmt.DoStmt;
import com.github.javaparser.ast.stmt.ForStmt;
import com.github.javaparser.ast.stmt.IfStmt;
import com.github.javaparser.ast.stmt.Statement;
import com.github.javaparser.ast.stmt.SwitchEntry;
import com.github.javaparser.ast.stmt.ThrowStmt;
import com.github.javaparser.ast.stmt.TryStmt;
import com.github.javaparser.ast.stmt.WhileStmt;
import com.github.javaparser.ast.type.ClassOrInterfaceType;
import com.github.javaparser.ast.type.Type;
import lombok.experimental.UtilityClass;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.Predicate;
import java.util.regex.Pattern;

/**
 * Обстоятельства, в которых выполняется код: запуск приложения, обработка ошибки, цикл повторных попыток,
 * граница задачи. Одно и то же действие в них значит разное: запись в лог в цикле - поток записей, а в catch
 * внутри цикла - сообщение об ошибке; падение на повторе ключа в обычном методе - авария, а при запуске -
 * вовремя найденная ошибка настройки. Правила спрашивают об этом здесь, чтобы отвечать одинаково.
 */
@UtilityClass
public class CodeContexts {
    // Методы, которые контейнер вызывает один раз, пока приложение запускается
    // lock.unlock(), stampedLock.unlockWrite(stamp), stampedLock.unlockRead(stamp)
    private static final Pattern UNLOCK = Pattern.compile("unlock(Write|Read)?");
    private static final Set<String> STARTUP_ANNOTATIONS = Set.of("PostConstruct", "Bean", "Autowired", "Inject");
    private static final String EVENT_LISTENER = "EventListener";
    // Аннотации методов из библиотек: свое объявление в исходниках проекта бывает только у аннотаций проекта
    private static final Set<String> LIBRARY_METHOD_ANNOTATIONS = Set.of(
            "Override", "Deprecated", "SuppressWarnings", "SafeVarargs", "Transactional", "Bean", "Autowired", "Value",
            "Scheduled", "Async", "EventListener", "PostConstruct", "PreDestroy", "Test", "ParameterizedTest",
            "GetMapping", "PostMapping", "PutMapping", "DeleteMapping", "PatchMapping", "RequestMapping", "ResponseBody",
            "PreAuthorize", "Cacheable", "CacheEvict", "Nullable", "NonNull", "Nonnull", "Primary",
            "KafkaListener", "RabbitListener", "JsonProperty", "JsonIgnore", "Getter", "Setter", "Builder", "Lazy");
    private static final Pattern STARTUP_EVENT = Pattern.compile(
            "Application(Ready|Started|Starting|Prepared|EnvironmentPrepared)Event|Context(Refreshed|Started)Event");
    private static final String AFTER_PROPERTIES_SET = "afterPropertiesSet";
    private static final String ON_APPLICATION_EVENT = "onApplicationEvent";
    private static final String RUN = "run";
    private static final Set<String> RUNNER_INTERFACES = Set.of("CommandLineRunner", "ApplicationRunner");
    private static final String SETTER = "set";
    private static final String AWARE = "Aware";
    // Методы запуска считаются по классу целиком, а спрашивают о них про каждый вызов в классе: ответ запоминается
    // на самом классе. Правила работают в нескольких потоках, поэтому пометка читается и пишется под замком
    private static final DataKey<Set<MethodDeclaration>> STARTUP_METHODS = new DataKey<>() {
    };
    private static final Object STARTUP_LOCK = new Object();

    // Счетчик или предел цикла назван попыткой: attempt, retry, retries, maxTries.
    // "tries" берется только отдельным словом: иначе подошли бы entries и countries
    private static final Pattern RETRY_NAME = Pattern.compile("(?i:attempt|retry|retries)|(?<![a-zA-Z])tries|Tries");

    // Пауза в бесконечном цикле: цикл ждет события, а не перебирает данные
    private static final Set<String> SLEEP_METHODS = Set.of("sleep", "await", "wait", "park", "parkNanos");
    // Ожидание следующего события из очереди и проверка, что работа еще идет
    private static final String TAKE = "take";
    private static final String POLL = "poll";
    // Проверка, что очередная пачка пуста
    private static final Set<String> BATCH_EMPTINESS_CHECKS = Set.of("isEmpty", "isNullOrEmpty", "size");
    private static final Pattern RUNNING_CHECK = Pattern.compile(
            "get|is(Running|Interrupted|Alive|Active|Started|Stopped|Stopping|Shutdown|Terminated|Closed)");
    // Шаг вверх по цепочке: класс - его родитель, исключение - его причина
    private static final Set<String> CHAIN_STEPS = Set.of(
            "getSuperclass", "getEnclosingClass", "getDeclaringClass", "getCause", "getParent", "getParentFile",
            "getParentNode");
    // Переменная, которой листают страницы: offset, page, pageNumber, cursor, lastId; continuationToken,
    // nextToken, marker и scrollId - у листинга S3 / OSS и прокрутки Elasticsearch
    private static final Pattern PAGING_NAME = Pattern.compile(
            "(?i)offset|page|cursor|lastId|chunk|continuation|nextToken|marker|scrollId");

    // Метод, с которого начинается самостоятельная задача: выше него исключение ловить уже некому
    private static final Set<String> BOUNDARY_ANNOTATIONS = Set.of(
            "Scheduled", "Schedules", "Async", "EventListener", "TransactionalEventListener", "KafkaListener",
            "RabbitListener", "JmsListener", "SqsListener", "StreamListener", "ExceptionHandler", "PreDestroy");
    // Аннотации методов, которые вызывает библиотека: веб, сообщения, расписание, аспекты, жизненный цикл
    private static final Set<String> FRAMEWORK_CALLED = Set.of(
            "ExceptionHandler", "InitBinder", "ModelAttribute", "MessageMapping", "SubscribeMapping",
            "MessageExceptionHandler", "QueryMapping", "MutationMapping", "SubscriptionMapping", "SchemaMapping",
            "BatchMapping", "GraphQlExceptionHandler", "GET", "POST", "PUT", "DELETE", "PATCH", "HEAD", "OPTIONS",
            "Scheduled", "Schedules", "Async", "XxlJob", "Recurring", "EventListener", "TransactionalEventListener",
            "ApplicationModuleListener", "KafkaListener", "KafkaHandler", "RabbitListener", "RabbitHandler",
            "JmsListener", "SqsListener", "StreamListener", "PulsarListener", "ServiceActivator", "Around", "Before",
            "After", "AfterReturning", "AfterThrowing", "PostConstruct", "PreDestroy", "Bean", "Recover",
            "ShellMethod", "ReadOperation", "WriteOperation", "DeleteOperation", "ManagedOperation", "BeforeStep",
            "AfterStep", "BeforeJob", "AfterJob", "OnOpen", "OnMessage", "OnClose", "OnError", "Tool");
    // Чем проверяют, полна ли пачка и есть ли следующая
    private static final Set<String> BATCH_MEASURES = Set.of(
            "size", "isEmpty", "isNotEmpty", "hasNext", "isLast", "hasContent", "getNumberOfElements", "length",
            "getTotalHits", "getTotalElements", "getTotalPages", "getTotal", "getTotalCount", "totalHits");
    // Курсор следующей пачки, который отдает ответ: response.nextToken(), page.getNextPageToken(),
    // result.nextShardIterator(), listing.getNextMarker(), response.getScrollId(), result.lastEvaluatedKey()
    private static final Pattern BATCH_CURSOR = Pattern.compile(
            "(get)?[nN]ext\\w+|\\w*(Token|Cursor|Marker|ScrollId|[lL]astEvaluatedKey)");
    private static final Set<String> BOUNDARY_METHODS =
            Set.of("main", "doFilter", "doFilterInternal", "onMessage", "executeInternal");
    // run() и call() - вход в задачу, только когда метод реализует Runnable, Callable и подобные
    private static final Set<String> TASK_METHODS = Set.of("run", "call");
    private static final Set<String> TASK_TYPES = Set.of(
            "Runnable", "Callable", "Thread", "TimerTask", "CommandLineRunner", "ApplicationRunner", "Job", "Tasklet");
    // Вызовы, которые отдают лямбду на выполнение другому потоку
    private static final Set<String> EXECUTOR_METHODS = Set.of(
            "submit", "execute", "schedule", "scheduleAtFixedRate", "scheduleWithFixedDelay", "runAsync",
            "supplyAsync", "invokeLater", "start", "startVirtualThread", "thenApplyAsync", "thenAcceptAsync",
            "thenComposeAsync", "thenRunAsync", "whenCompleteAsync", "handleAsync");
    private static final Pattern EXECUTOR = Pattern.compile(".*(executor(service)?|pool)$",
            Pattern.CASE_INSENSITIVE);
    // Вызовы, которые ставят задачу в расписание: тело лямбды выполняется позже и по расписанию, а не по числу
    // элементов цикла, из которого задачу регистрируют
    private static final Set<String> SCHEDULING_METHODS = Set.of(
            "addFixedDelayTask", "addFixedRateTask", "addCronTask", "addTriggerTask", "scheduleAtFixedRate",
            "scheduleWithFixedDelay");
    private static final String THREAD = "Thread";
    private static final String FUNCTIONAL_INTERFACE = "FunctionalInterface";
    // throws Exception: метод заявляет, что может упасть с чем угодно
    private static final Set<String> BROAD_EXCEPTIONS = Set.of("Exception", "Throwable");
    private static final int MAX_CALLER_DEPTH = 3;

    /**
     * @return true, если метод с узлом объявлен как "может упасть с чем угодно" (throws Exception) либо его
     * внутри класса вызывают только такие методы: decodePosition(...) из decode(...) throws Exception в декодере
     * протокола. Ошибка разбора неверного ввода здесь - часть объявленного поведения: ее получит вызывающий
     */
    public boolean isDeclaredToFail(Node node) {
        return node.findAncestor(MethodDeclaration.class)
                .filter(method -> isDeclaredToFail(method, MAX_CALLER_DEPTH, new HashSet<>()))
                .isPresent();
    }

    private boolean isDeclaredToFail(MethodDeclaration method, int depth, Set<MethodDeclaration> visited) {
        if (method.getThrownExceptions().stream().map(LocalTypes::typeName).anyMatch(BROAD_EXCEPTIONS::contains)) {
            return true;
        }
        if (depth <= 0 || method.isPublic() || !visited.add(method)) {
            return false;
        }
        Optional<TypeDeclaration<?>> owner = method.findAncestor(TypeDeclaration.class)
                .map(type -> (TypeDeclaration<?>) type);
        if (owner.isEmpty()) {
            return false;
        }
        List<MethodDeclaration> callers = owner.get().findAll(MethodCallExpr.class).stream()
                .filter(call -> call.getNameAsString().equals(method.getNameAsString()))
                .filter(call -> call.getScope().filter(scope -> !scope.isThisExpr()).isEmpty())
                .map(call -> call.findAncestor(MethodDeclaration.class).orElse(null))
                .toList();
        return !callers.isEmpty() && callers.stream()
                .allMatch(caller -> caller != null && caller != method && isDeclaredToFail(caller, depth - 1, visited));
    }

    /**
     * @return true, если узел выполняется один раз при запуске приложения или загрузке класса: статическая
     * инициализация, создание бина-одиночки, {@code @PostConstruct}, {@code @Bean} и методы, вызываемые только из них
     */
    public boolean isStartup(Node node) {
        Optional<TypeDeclaration<?>> type = enclosingType(node);
        if (type.isEmpty()) {
            return false;
        }
        Optional<Node> callable = Nodes.enclosingCallable(node).filter(found -> Nodes.isInside(found, type.get()));
        if (callable.isEmpty()) {
            // Значение поля: статическое вычисляется при загрузке класса, обычное - при создании объекта
            return node.findAncestor(FieldDeclaration.class)
                    .filter(field -> field.isStatic() || isCreatedAtStartup(type.get()))
                    .isPresent();
        }
        if (callable.get() instanceof InitializerDeclaration initializer) {
            return initializer.isStatic() || isCreatedAtStartup(type.get());
        }
        if (callable.get() instanceof ConstructorDeclaration) {
            return isCreatedAtStartup(type.get());
        }
        return type.get() instanceof ClassOrInterfaceDeclaration declaration
                && startupMethods(declaration).contains(callable.get());
    }

    /**
     * @return true для метода, который контейнер вызывает при запуске, и для закрытого метода, вызываемого
     * только из таких
     */
    public boolean isStartupMethod(MethodDeclaration method) {
        return method.getParentNode()
                .filter(parent -> parent instanceof ClassOrInterfaceDeclaration)
                .map(parent -> (ClassOrInterfaceDeclaration) parent)
                .filter(type -> startupMethods(type).contains(method))
                .isPresent();
    }

    /**
     * @return методы класса, которые выполняются при запуске: помеченные для контейнера и закрытые методы,
     * которые вызываются только из них, из конструктора бина или из блока инициализации
     */
    public Set<MethodDeclaration> startupMethods(ClassOrInterfaceDeclaration type) {
        synchronized (STARTUP_LOCK) {
            if (type.containsData(STARTUP_METHODS)) {
                return type.getData(STARTUP_METHODS);
            }
        }
        Set<MethodDeclaration> startup = Collections.unmodifiableSet(findStartupMethods(type));
        synchronized (STARTUP_LOCK) {
            type.setData(STARTUP_METHODS, startup);
        }
        return startup;
    }

    private Set<MethodDeclaration> findStartupMethods(ClassOrInterfaceDeclaration type) {
        Set<MethodDeclaration> startup = new HashSet<>();
        for (MethodDeclaration method : type.getMethods()) {
            if (isStartupEntry(method, type)) {
                startup.add(method);
            }
        }
        // Вызовы своих методов (без объекта либо через this) по имени: класс обходится один раз, а не заново
        // для каждого закрытого метода на каждом круге
        Map<String, List<Node>> ownCalls = new HashMap<>();
        for (MethodCallExpr call : type.findAll(MethodCallExpr.class)) {
            if (call.getScope().filter(scope -> !scope.isThisExpr()).isEmpty()) {
                ownCalls.computeIfAbsent(call.getNameAsString(), name -> new ArrayList<>()).add(call);
            }
        }
        // allowedBanks.forEach(this::initServicesForBank) - тоже вызов своего метода
        for (MethodReferenceExpr reference : type.findAll(MethodReferenceExpr.class)) {
            if (reference.getScope().isThisExpr()) {
                ownCalls.computeIfAbsent(reference.getIdentifier(), name -> new ArrayList<>()).add(reference);
            }
        }
        boolean createdAtStartup = isCreatedAtStartup(type);
        boolean added = true;
        while (added) {
            added = false;
            for (MethodDeclaration method : type.getMethods()) {
                if (method.isPrivate() && !startup.contains(method) && isCalledOnlyAtStartup(
                        ownCalls.getOrDefault(method.getNameAsString(), List.of()), createdAtStartup, startup)) {
                    startup.add(method);
                    added = true;
                }
            }
        }
        return startup;
    }

    /**
     * @return true, если узел стоит в catch: это путь ошибки, а не обычная работа
     */
    public boolean isInCatch(Node node) {
        return findWithinCallable(node, CatchClause.class).isPresent();
    }

    /**
     * @param exceptions простые имена исключений: само исключение и его предки
     * @return true, если узел стоит в блоке try, у которого есть catch для одного из этих исключений: отказ
     * в этом месте код уже ждет и обрабатывает. Блоки catch и finally того же try не считаются
     */
    public boolean isCaught(Node node, Set<String> exceptions) {
        return catchingClause(node, exceptions).isPresent();
    }

    /** Исключение перехвачено в том же вычислении. Внешний try не охватывает отложенный вызов лямбды. */
    public static boolean handlesRuntimeFailure(Node site, String failure) {
        Set<String> names = Set.of(failure, "RuntimeException", "Exception", "Throwable");
        CatchClause clause = catchingClause(site, names).orElse(null);
        if (clause == null || clause.getBody().findFirst(ThrowStmt.class,
                statement -> !Nodes.isInNestedScope(statement, clause)).isPresent()) {
            return false;
        }
        Node attempt = clause.getParentNode().orElse(null);
        if (attempt == null || Nodes.isInNestedScope(site, attempt)) {
            return false;
        }
        return catchesAny(clause, Set.of(failure)) || !clause.getBody().getStatements().isEmpty();
    }

    /** Первая подходящая ветка catch. Инициализация ресурса тоже защищена этим try. */
    public Optional<CatchClause> catchingClause(Node node, Set<String> exceptions) {
        Node child = node;
        Node current = node.getParentNode().orElse(null);
        while (current != null && !(current instanceof BodyDeclaration<?>)) {
            if (current instanceof TryStmt attempt
                    && (attempt.getTryBlock() == child || resourceOf(attempt, child))) {
                for (CatchClause clause : attempt.getCatchClauses()) {
                    if (catchesAny(clause, exceptions)) {
                        return Optional.of(clause);
                    }
                }
            }
            child = current;
            current = current.getParentNode().orElse(null);
        }
        return Optional.empty();
    }

    /**
     * @return true, если узел стоит в блоке try, в finally которого замок отпускают: lock.unlock(),
     * lock.unlockWrite(stamp). Такой код выполняется под явным замком из java.util.concurrent.locks - это та же
     * защита, что и synchronized
     */
    public boolean isUnderExplicitLock(Node node) {
        Node child = node;
        Node current = node.getParentNode().orElse(null);
        while (current != null && !(current instanceof BodyDeclaration<?>)) {
            if (current instanceof TryStmt tryStatement && tryStatement.getTryBlock() == child
                    && tryStatement.getFinallyBlock().filter(CodeContexts::releasesLock).isPresent()) {
                return true;
            }
            child = current;
            current = current.getParentNode().orElse(null);
        }
        return false;
    }

    private boolean releasesLock(BlockStmt finallyBlock) {
        return finallyBlock.findAll(MethodCallExpr.class).stream()
                .anyMatch(call -> UNLOCK.matcher(call.getNameAsString()).matches());
    }

    private boolean resourceOf(TryStmt attempt, Node node) {
        return !attempt.getResources().isEmpty() && attempt.getResources().stream().anyMatch(resource -> resource == node);
    }

    private boolean catchesAny(CatchClause clause, Set<String> exceptions) {
        Type type = clause.getParameter().getType();
        if (type.isUnionType()) {
            return type.asUnionType().getElements().stream().map(LocalTypes::typeName).anyMatch(exceptions::contains);
        }
        return exceptions.contains(LocalTypes.typeName(type));
    }

    /**
     * @return true, если узел выполняется не на каждой итерации, а при условии: внутри if, catch, switch
     * или условного выражения, которые лежат в теле цикла
     */
    public boolean isConditionalInIteration(Node node) {
        Optional<Node> iteration = Loops.enclosingIteration(node);
        if (iteration.isEmpty()) {
            return false;
        }
        Node current = node.getParentNode().orElse(null);
        while (current != null && current != iteration.get()) {
            if (current instanceof IfStmt || current instanceof CatchClause || current instanceof SwitchEntry
                    || current instanceof ConditionalExpr) {
                return true;
            }
            current = current.getParentNode().orElse(null);
        }
        return false;
    }

    /**
     * Цикл повторных попыток: одно действие повторяют, пока не получится. Число его итераций - это число
     * попыток, а не объем данных, поэтому запрос или запись в лог внутри него не умножаются на число элементов.
     */
    public boolean isRetryLoop(Node iteration) {
        String header;
        Statement body;
        if (iteration instanceof ForStmt loop) {
            header = loop.getInitialization().toString() + loop.getCompare().map(Node::toString).orElse("")
                    + loop.getUpdate().toString();
            body = loop.getBody();
        } else if (iteration instanceof WhileStmt loop) {
            header = loop.getCondition().toString();
            body = loop.getBody();
        } else if (iteration instanceof DoStmt loop) {
            header = loop.getCondition().toString();
            body = loop.getBody();
        } else {
            // for-each и лямбда стрима перебирают данные
            return false;
        }
        return RETRY_NAME.matcher(header).find() || repeatsUntilSuccess(body) || isPolling(iteration);
    }

    /**
     * Постраничное чтение: цикл идет по страницам, сдвигая смещение, номер страницы или курсор. Запрос на каждую
     * страницу - то, ради чего такой цикл пишут, а не запрос на каждый элемент.
     */
    public boolean isPagingLoop(Node iteration) {
        if (!(iteration instanceof ForStmt || iteration instanceof WhileStmt || iteration instanceof DoStmt)) {
            return false;
        }
        boolean assigned = iteration.findAll(AssignExpr.class).stream()
                .anyMatch(assignment -> PAGING_NAME.matcher(assignment.getTarget().toString()).find());
        return assigned || iteration.findAll(UnaryExpr.class).stream()
                .filter(unary -> unary.getOperator() != UnaryExpr.Operator.LOGICAL_COMPLEMENT
                        && unary.getOperator() != UnaryExpr.Operator.MINUS)
                .anyMatch(unary -> PAGING_NAME.matcher(unary.getExpression().toString()).find())
                || isBatchLoop(iteration);
    }

    // while (true) { batch = dao.query(code, 100); if (CollectionUtils.isEmpty(batch)) break; ... }: выборка
    // пачками, пока данные не кончатся. Запрос и запись в лог - на каждую пачку, а не на каждый элемент
    private boolean isBatchLoop(Node iteration) {
        if (isFlaggedBatchLoop(iteration)) {
            return true;
        }
        Statement body;
        if (iteration instanceof WhileStmt loop && isTrue(loop.getCondition())) {
            body = loop.getBody();
        } else if (iteration instanceof DoStmt loop && isTrue(loop.getCondition())) {
            body = loop.getBody();
        } else if (iteration instanceof ForStmt loop && loop.getCompare().isEmpty()) {
            body = loop.getBody();
        } else {
            return false;
        }
        if (!body.isBlockStmt()) {
            return false;
        }
        List<Statement> statements = body.asBlockStmt().getStatements();
        for (int index = 0; index + 1 < statements.size(); index++) {
            Optional<String> batch = fetchedVariable(statements.get(index));
            if (batch.isPresent() && isExitWhenEmpty(statements.get(index + 1), batch.get())) {
                return true;
            }
        }
        return false;
    }

    /**
     * Цикл идет, пока очередная пачка полна или не пуста: условие продолжения - размер того, что выбрано в теле.
     * <pre>
     * do { cards = client.load(cursor); size = cards.size(); ... } while (size >= LIMIT);
     * while (hasMore) { batch = repository.findNext(lastId); ...; hasMore = batch.size() == 500; }
     * do { page = repository.findAll(pageable); ... } while (page.hasNext());
     * while (token != null) { response = client.list(token); ...; token = response.nextToken(); }
     * </pre>
     * Цикл, который берет по одному элементу ({@code while ((line = reader.readLine()) != null)},
     * {@code while (!queue.isEmpty()) queue.poll()}), сюда не попадает: в нем размер выборки не проверяют
     */
    private boolean isFlaggedBatchLoop(Node iteration) {
        Expression condition;
        Statement body;
        if (iteration instanceof WhileStmt loop) {
            condition = loop.getCondition();
            body = loop.getBody();
        } else if (iteration instanceof DoStmt loop) {
            condition = loop.getCondition();
            body = loop.getBody();
        } else {
            return false;
        }
        // Все, что в теле цикла получено вызовом: сама пачка, ответ клиента, страница
        Set<String> fetched = new HashSet<>();
        Map<String, List<Expression>> assigned = new HashMap<>();
        for (VariableDeclarator variable : body.findAll(VariableDeclarator.class)) {
            variable.getInitializer().ifPresent(value -> assigned
                    .computeIfAbsent(variable.getNameAsString(), name -> new ArrayList<>())
                    .add(value));
        }
        for (AssignExpr assignment : body.findAll(AssignExpr.class)) {
            assigned.computeIfAbsent(assignment.getTarget().toString(), name -> new ArrayList<>())
                    .add(assignment.getValue());
        }
        assigned.forEach((name, values) -> {
            if (values.stream().anyMatch(value -> !value.findAll(MethodCallExpr.class).isEmpty())) {
                fetched.add(name);
            }
        });
        if (fetched.isEmpty()) {
            return false;
        }
        // int scanned = batch.size(); boolean last = page.isLast()
        Set<String> measures = new HashSet<>();
        assigned.forEach((name, values) -> {
            if (values.stream().anyMatch(value -> measuresBatch(value, fetched))) {
                measures.add(name);
            }
        });
        if (measuresBatch(condition, fetched) || mentionsAny(condition, measures)) {
            return true;
        }
        // hasMore = scanned == 500
        return condition.findAll(NameExpr.class).stream()
                .flatMap(flag -> assigned.getOrDefault(flag.getNameAsString(), List.of()).stream())
                .anyMatch(value -> measuresBatch(value, fetched) || mentionsAny(value, measures));
    }

    // batch.size(), page.hasNext(), response.getBody().isEmpty(): размер или исчерпанность выбранного.
    // response.nextToken(): курсор следующей пачки - его берут у ответа, полученного в этом же проходе
    private boolean measuresBatch(Expression expression, Set<String> fetched) {
        return expression.findAll(MethodCallExpr.class).stream().anyMatch(call -> {
            boolean ofFetched = call.getScope().filter(scope -> mentionsAny(scope, fetched)).isPresent();
            if (BATCH_MEASURES.contains(call.getNameAsString())) {
                return ofFetched || call.getArguments().stream().anyMatch(argument -> mentionsAny(argument, fetched));
            }
            return ofFetched && BATCH_CURSOR.matcher(call.getNameAsString()).matches();
        });
    }

    private boolean mentionsAny(Expression expression, Set<String> names) {
        return expression.findAll(NameExpr.class).stream().anyMatch(name -> names.contains(name.getNameAsString()));
    }

    private boolean isTrue(Expression condition) {
        return condition.isBooleanLiteralExpr() && condition.asBooleanLiteralExpr().getValue();
    }

    // List<Row> batch = dao.query(...) либо batch = dao.query(...)
    private Optional<String> fetchedVariable(Statement statement) {
        if (!statement.isExpressionStmt()) {
            return Optional.empty();
        }
        Expression expression = statement.asExpressionStmt().getExpression();
        if (expression.isVariableDeclarationExpr() && expression.asVariableDeclarationExpr().getVariables().size() == 1) {
            VariableDeclarator variable = expression.asVariableDeclarationExpr().getVariable(0);
            return variable.getInitializer().filter(Expression::isMethodCallExpr).map(value -> variable.getNameAsString());
        }
        if (expression.isAssignExpr() && expression.asAssignExpr().getTarget().isNameExpr()
                && expression.asAssignExpr().getValue().isMethodCallExpr()) {
            return Optional.of(expression.asAssignExpr().getTarget().asNameExpr().getNameAsString());
        }
        return Optional.empty();
    }

    // if (batch.isEmpty()) break; if (CollectionUtils.isEmpty(batch)) { return; } if (batch == null) break;
    private boolean isExitWhenEmpty(Statement statement, String batch) {
        if (!statement.isIfStmt() || statement.asIfStmt().getElseStmt().isPresent()) {
            return false;
        }
        Statement then = statement.asIfStmt().getThenStmt();
        Statement exit = then.isBlockStmt() && then.asBlockStmt().getStatements().size() == 1
                ? then.asBlockStmt().getStatement(0)
                : then;
        if (!exit.isBreakStmt() && !exit.isReturnStmt()) {
            return false;
        }
        Expression condition = statement.asIfStmt().getCondition();
        boolean mentionsBatch = condition.findAll(NameExpr.class).stream()
                .anyMatch(name -> name.getNameAsString().equals(batch));
        boolean checksEmptiness = condition.findAll(MethodCallExpr.class).stream()
                .anyMatch(call -> BATCH_EMPTINESS_CHECKS.contains(call.getNameAsString()))
                || !condition.findAll(NullLiteralExpr.class).isEmpty();
        return mentionsBatch && checksEmptiness;
    }

    /**
     * Подъем по цепочке: {@code for (Class<?> c = type; c != null; c = c.getSuperclass())}, от исключения к
     * причине, от узла к родителю. Итераций столько, какова глубина иерархии, а не объем данных.
     */
    public boolean isChainWalk(Node iteration) {
        if (!(iteration instanceof ForStmt || iteration instanceof WhileStmt || iteration instanceof DoStmt)) {
            return false;
        }
        return iteration.findAll(AssignExpr.class).stream()
                .filter(assignment -> assignment.getValue().isMethodCallExpr())
                .anyMatch(assignment -> {
                    MethodCallExpr step = assignment.getValue().asMethodCallExpr();
                    return CHAIN_STEPS.contains(step.getNameAsString()) && step.getScope()
                            .filter(scope -> scope.toString().equals(assignment.getTarget().toString()))
                            .isPresent();
                });
    }

    /**
     * @return true, если узел повторяется по числу элементов данных: он лежит в цикле или в поэлементной
     * лямбде, и это не цикл повторных попыток
     */
    public boolean isRepeatedOverData(Node node) {
        return isRepeatedOverData(node, loop -> false);
    }

    public boolean isRepeatedOverData(Node node, Predicate<ForStmt> readsByIndex) {
        Optional<Node> iteration = Loops.enclosingIteration(node);
        while (iteration.isPresent()) {
            Node current = iteration.get();
            if (!isRetryLoop(current) && (!isPagingLoop(current) || current instanceof ForStmt loop && readsByIndex.test(loop))
                    && !isChainWalk(current)) {
                return true;
            }
            iteration = Loops.enclosingIteration(iteration.get());
        }
        return false;
    }

    /**
     * Ищет цикл по данным, в котором заново используется коллекция, объявленная до него: на каждой
     * итерации это одна и та же коллекция, а не новая короткая. Циклы повторных попыток пропускаются.
     *
     * @param usage       место, где коллекцией пользуются
     * @param declaration объявление коллекции
     */
    public Optional<Node> loopOverOuter(Node usage, Node declaration) {
        Optional<Node> loop = Loops.enclosingIteration(usage);
        while (loop.isPresent()) {
            if (Loops.isDeclaredOutside(loop.get(), declaration) && !isRetryLoop(loop.get())
                    && !isChainWalk(loop.get())) {
                return loop;
            }
            loop = Loops.enclosingIteration(loop.get());
        }
        return Optional.empty();
    }

    /**
     * Граница задачи: выше этого catch исключение ловить некому либо незачем. Это метод, с которого задача
     * начинается ({@code @Scheduled}, слушатель, run() потока), лямбда, отданная исполнителю, и обработка одного
     * элемента в цикле, где ошибка одного не должна останавливать остальные, и уборка в блоке finally.
     */
    public boolean isTaskBoundary(CatchClause clause) {
        Optional<TryStmt> tryStatement = clause.getParentNode()
                .filter(parent -> parent instanceof TryStmt)
                .map(parent -> (TryStmt) parent);
        if (tryStatement.isEmpty()) {
            return false;
        }
        if (isItemBoundary(tryStatement.get()) || isInExecutorLambda(clause) || isCleanup(tryStatement.get())) {
            return true;
        }
        return Nodes.enclosingCallable(clause)
                .filter(callable -> callable instanceof MethodDeclaration)
                .map(callable -> (MethodDeclaration) callable)
                .filter(CodeContexts::isTaskEntry)
                .isPresent();
    }

    /**
     * @return true, если catch передает пойманное исключение дальше - в лог, обработчику, в результат:
     * ошибка не проглочена. Обращение только к его тексту (e.getMessage()) не считается: стек при этом теряется
     */
    public boolean passesExceptionOn(CatchClause clause) {
        String exception = clause.getParameter().getNameAsString();
        return clause.getBody().findAll(Node.class).stream()
                .filter(node -> node instanceof NodeWithArguments<?>)
                .map(node -> (NodeWithArguments<?>) node)
                .flatMap(call -> call.getArguments().stream())
                .map(Nodes::unwrap)
                .anyMatch(argument -> argument.isNameExpr() && argument.asNameExpr().getNameAsString().equals(exception));
    }

    /**
     * @return true, если catch записывает в лог само пойманное исключение: его стек уже сохранен
     */
    public boolean logsException(CatchClause clause) {
        String exception = clause.getParameter().getNameAsString();
        return clause.getBody().findAll(MethodCallExpr.class).stream()
                .filter(Loggers::isLogCall)
                .flatMap(call -> call.getArguments().stream())
                .map(Nodes::unwrap)
                .anyMatch(argument -> argument.isNameExpr() && argument.asNameExpr().getNameAsString().equals(exception));
    }

    /**
     * @return true, если catch выбрасывает пойманное исключение дальше - само либо причиной нового:
     * стек уходит вместе с ним и не теряется
     */
    public boolean rethrowsWithCause(CatchClause clause) {
        String exception = clause.getParameter().getNameAsString();
        return clause.getBody().findAll(ThrowStmt.class).stream()
                .map(ThrowStmt::getExpression)
                .map(Nodes::unwrap)
                .anyMatch(thrown -> thrown.isNameExpr() && thrown.asNameExpr().getNameAsString().equals(exception)
                        || thrown.isObjectCreationExpr() && thrown.asObjectCreationExpr().getArguments().stream()
                        .map(Nodes::unwrap)
                        .anyMatch(argument -> argument.isNameExpr()
                                && argument.asNameExpr().getNameAsString().equals(exception)));
    }

    /**
     * @return true для метода функционального интерфейса: его сигнатура подстраивается под лямбды, которые
     * в него передадут
     */
    public boolean isFunctionalInterfaceMethod(MethodDeclaration method) {
        return method.getParentNode()
                .filter(parent -> parent instanceof ClassOrInterfaceDeclaration)
                .map(parent -> (ClassOrInterfaceDeclaration) parent)
                .filter(ClassOrInterfaceDeclaration::isInterface)
                .filter(type -> Annotations.has(type, FUNCTIONAL_INTERFACE) || type.getMethods().stream()
                        .filter(candidate -> candidate.getBody().isEmpty() && !candidate.isStatic())
                        .count() == 1)
                .isPresent() && method.getBody().isEmpty();
    }

    private boolean isStartupEntry(MethodDeclaration method, ClassOrInterfaceDeclaration type) {
        if (Annotations.hasAny(method, STARTUP_ANNOTATIONS) || AFTER_PROPERTIES_SET.equals(method.getNameAsString())) {
            return true;
        }
        // Слушатель считается запуском, только если слушает событие запуска: остальные события приходят во время работы
        boolean listensToStartup = method.getParameters().stream()
                .anyMatch(parameter -> STARTUP_EVENT.matcher(parameter.getType().asString()).find())
                || Annotations.find(method, EVENT_LISTENER)
                .filter(annotation -> STARTUP_EVENT.matcher(annotation.toString()).find())
                .isPresent();
        if (listensToStartup && (Annotations.has(method, EVENT_LISTENER) || ON_APPLICATION_EVENT.equals(method.getNameAsString()))) {
            return true;
        }
        if (isAwareCallback(method, type) || method.getAnnotations().stream().anyMatch(CodeContexts::isStartupAnnotation)) {
            return true;
        }
        return RUN.equals(method.getNameAsString()) && type.getImplementedTypes().stream()
                .anyMatch(implemented -> RUNNER_INTERFACES.contains(implemented.getNameAsString()));
    }

    // @AfterStartUp, объявленная в проекте с @EventListener(ApplicationReadyEvent.class) либо @PostConstruct:
    // помеченный ею метод выполняется при запуске. Известные аннотации библиотек не разрешаются - их объявления
    // в исходниках нет
    private boolean isStartupAnnotation(AnnotationExpr annotation) {
        return !LIBRARY_METHOD_ANNOTATIONS.contains(annotation.getNameAsString())
                && Types.projectAnnotation(annotation)
                .filter(declaration -> declaration.getAnnotations().stream().anyMatch(meta ->
                        STARTUP_ANNOTATIONS.contains(meta.getNameAsString())
                                || EVENT_LISTENER.equals(meta.getNameAsString()) && STARTUP_EVENT.matcher(meta.toString()).find()))
                .isPresent();
    }

    // setApplicationContext у ApplicationContextAware, setBeanFactory у BeanFactoryAware: контейнер вызывает их
    // один раз, пока создает бин
    private boolean isAwareCallback(MethodDeclaration method, ClassOrInterfaceDeclaration type) {
        String name = method.getNameAsString();
        return name.startsWith(SETTER) && type.getImplementedTypes().stream()
                .map(ClassOrInterfaceType::getNameAsString)
                .filter(implemented -> implemented.endsWith(AWARE))
                .map(implemented -> SETTER + implemented.substring(0, implemented.length() - AWARE.length()))
                .anyMatch(name::equals);
    }

    private boolean isCalledOnlyAtStartup(List<Node> calls, boolean createdAtStartup, Set<MethodDeclaration> startup) {
        return !calls.isEmpty() && calls.stream().allMatch(call -> Nodes.enclosingCallable(call)
                .filter(callable -> callable instanceof MethodDeclaration ? startup.contains(callable) : createdAtStartup)
                .isPresent());
    }

    // Бин-одиночку контейнер создает при запуске; константы перечисления - при загрузке класса
    private boolean isCreatedAtStartup(TypeDeclaration<?> type) {
        return type instanceof EnumDeclaration
                || type instanceof ClassOrInterfaceDeclaration declaration && BeanScopes.isSingletonBean(declaration);
    }

    private Optional<TypeDeclaration<?>> enclosingType(Node node) {
        Node current = node.getParentNode().orElse(null);
        while (current != null) {
            if (current instanceof TypeDeclaration<?> type) {
                return Optional.of(type);
            }
            current = current.getParentNode().orElse(null);
        }
        return Optional.empty();
    }

    // while (true) { if (tryLock(id)) return; Thread.sleep(100); }: бесконечный цикл с паузой ждет события,
    // и итераций в нем столько, сколько длится ожидание. while (running.get()) { event = queue.take(); ... } -
    // цикл обработки событий: итерация на каждое пришедшее событие, а не на элемент коллекции
    private boolean isPolling(Node iteration) {
        boolean conditional = iteration instanceof WhileStmt || iteration instanceof DoStmt
                || iteration instanceof ForStmt forLoop && forLoop.getCompare().isEmpty();
        boolean endless = iteration instanceof WhileStmt whileLoop && isRunningCondition(whileLoop.getCondition())
                || iteration instanceof DoStmt doLoop && isRunningCondition(doLoop.getCondition())
                || iteration instanceof ForStmt forLoop && forLoop.getCompare().isEmpty();
        List<MethodCallExpr> calls = iteration.findAll(MethodCallExpr.class);
        // while (WAITING.contains(state)) { sleep(10); state = getStatus(); }: пауза в цикле с условием -
        // ожидание при любом условии. Очередь без паузы - ожидание, только пока работа идет
        return conditional && calls.stream().anyMatch(call -> SLEEP_METHODS.contains(call.getNameAsString()))
                || endless && calls.stream().anyMatch(CodeContexts::isBlockingTake);
    }

    // true, running, !stopped, runningFlag.get(), !Thread.currentThread().isInterrupted(): условие - признак
    // работы, а не остаток данных. !queue.isEmpty() сюда не подходит - такой цикл разбирает очередь до конца
    private boolean isRunningCondition(Expression condition) {
        Expression value = Nodes.unwrap(condition);
        if (value.isUnaryExpr() && value.asUnaryExpr().getOperator() == UnaryExpr.Operator.LOGICAL_COMPLEMENT) {
            value = Nodes.unwrap(value.asUnaryExpr().getExpression());
        }
        if (value.isBooleanLiteralExpr() || value.isNameExpr()
                || value.isFieldAccessExpr() && value.asFieldAccessExpr().getScope().isThisExpr()) {
            return true;
        }
        return value.isMethodCallExpr() && value.asMethodCallExpr().getArguments().isEmpty()
                && RUNNING_CHECK.matcher(value.asMethodCallExpr().getNameAsString()).matches();
    }

    // queue.take(), queue.poll(1, SECONDS), consumer.poll(timeout): ждет следующего события. poll() без
    // аргументов не ждет - им вычерпывают то, что уже лежит в очереди
    private boolean isBlockingTake(MethodCallExpr call) {
        return call.getScope().isPresent() && (TAKE.equals(call.getNameAsString())
                || POLL.equals(call.getNameAsString()) && !call.getArguments().isEmpty());
    }

    // while (true) { try { ...; return result; } catch (...) { подождать } }: выход из цикла - последней строкой try
    private boolean repeatsUntilSuccess(Statement body) {
        if (!body.isBlockStmt()) {
            return false;
        }
        return body.asBlockStmt().getStatements().stream()
                .filter(Statement::isTryStmt)
                .map(Statement::asTryStmt)
                .anyMatch(tryStatement -> !tryStatement.getCatchClauses().isEmpty()
                        && last(tryStatement.getTryBlock())
                        .filter(last -> last.isReturnStmt() || last.isBreakStmt())
                        .isPresent()
                        && tryStatement.getCatchClauses().stream().anyMatch(clause -> !endsWithThrow(clause.getBody())));
    }

    private boolean endsWithThrow(BlockStmt block) {
        return last(block).filter(last -> last instanceof ThrowStmt).isPresent();
    }

    private Optional<Statement> last(BlockStmt block) {
        return block.getStatements().isEmpty()
                ? Optional.empty()
                : Optional.of(block.getStatement(block.getStatements().size() - 1));
    }

    // try стоит прямо в теле цикла или поэлементной лямбды: каждый элемент обрабатывается под своей защитой
    private boolean isItemBoundary(TryStmt tryStatement) {
        Optional<Node> holder = tryStatement.getParentNode()
                .filter(parent -> parent instanceof BlockStmt)
                .flatMap(Node::getParentNode);
        return holder.isPresent()
                && Loops.enclosingIteration(tryStatement).filter(iteration -> iteration == holder.get()).isPresent();
    }

    // finally { try { lock.unlock(); } catch (Exception e) { ... } }: сбой уборки не должен заслонить
    // исходное исключение, поэтому ловят все
    private boolean isCleanup(TryStmt tryStatement) {
        Optional<Node> block = tryStatement.getParentNode().filter(parent -> parent instanceof BlockStmt);
        return block.flatMap(Node::getParentNode)
                .filter(parent -> parent instanceof TryStmt outer
                        && outer.getFinallyBlock().filter(finallyBlock -> finallyBlock == block.get()).isPresent())
                .isPresent();
    }

    // executor.submit(() -> { try { ... } catch (Exception e) { ... } }), new Thread(() -> ...)
    private boolean isInExecutorLambda(Node node) {
        return findWithinCallable(node, LambdaExpr.class)
                .flatMap(Node::getParentNode)
                .filter(parent -> parent instanceof MethodCallExpr call && isExecutorCall(call)
                        || parent instanceof ObjectCreationExpr creation && THREAD.equals(creation.getType().getNameAsString()))
                .isPresent();
    }

    /**
     * @return true, если узел стоит в теле задачи, которую метод только ставит в расписание:
     * {@code registrar.addFixedDelayTask(() -> job.process(bank), delay)} либо то же через локальную переменную.
     * Такой код выполняется позже и по расписанию, а не по числу элементов цикла, из которого задачу регистрируют
     */
    public boolean isInScheduledTask(Node node) {
        return isInsideTask(node, null, call -> SCHEDULING_METHODS.contains(call.getNameAsString()), false);
    }

    /**
     * @return true, если узел стоит в теле задачи, отданной пулу потоков или новому потоку:
     * {@code executor.submit(() -> handle(order))} либо то же через локальную переменную
     */
    public boolean isInExecutorTask(Node node) {
        return isInsideTask(node, null, CodeContexts::isExecutorCall, true);
    }

    // У TransactionTemplate, JdbcTemplate и RetryTemplate тоже есть execute с синхронной лямбдой.
    public boolean isExecutorCall(MethodCallExpr call) {
        if (!EXECUTOR_METHODS.contains(call.getNameAsString())) {
            return false;
        }
        return !"execute".equals(call.getNameAsString()) || call.getScope().filter(scope ->
                EXECUTOR.matcher(LocalTypes.typeOf(scope).orElseGet(() -> MethodCalls.receiverName(scope))).matches()
                        || Types.isKindOf(scope, Set.of("Executor", "TaskExecutor")).orElse(false)).isPresent();
    }

    public boolean isDeferred(Node node) {
        return isDeferred(node, null);
    }

    public static boolean isDeferred(Node node, Node boundary) {
        return isInsideTask(node, boundary, call -> isExecutorCall(call)
                || SCHEDULING_METHODS.contains(call.getNameAsString()), true)
                || ReturnedCallbacks.deferred(node, boundary);
    }

    private boolean isInsideTask(Node node, Node boundary, Predicate<MethodCallExpr> accepts, boolean threads) {
        Node current = node.getParentNode().orElse(null);
        while (current != null && current != boundary && !(current instanceof BodyDeclaration<?>)) {
            if (current instanceof LambdaExpr lambda && isHandedTo(lambda, accepts, threads)) {
                return true;
            }
            current = current.getParentNode().orElse(null);
        }
        return false;
    }

    // executor.submit(() -> ...) либо Runnable task = () -> ...; executor.submit(task)
    private boolean isHandedTo(LambdaExpr lambda, Predicate<MethodCallExpr> accepts, boolean threads) {
        Node parent = lambda.getParentNode().orElse(null);
        if (parent instanceof MethodCallExpr call) {
            return accepts.test(call);
        }
        if (threads && parent instanceof ObjectCreationExpr creation) {
            return THREAD.equals(creation.getType().getNameAsString());
        }
        if (!(parent instanceof VariableDeclarator variable)) {
            return false;
        }
        String name = variable.getNameAsString();
        return Nodes.enclosingCallable(lambda).stream()
                .flatMap(callable -> callable.findAll(MethodCallExpr.class).stream())
                .anyMatch(call -> accepts.test(call) && call.getArguments().stream()
                        .anyMatch(argument -> argument.isNameExpr()
                                && argument.asNameExpr().getNameAsString().equals(name)
                                && LocalTypes.findDeclaration(argument).orElse(null) == variable));
    }

    /**
     * @return true, если метод вызывает не код проекта, а Spring или другая библиотека: обработчик запроса,
     * слушатель, задача по расписанию, совет аспекта, метод жизненного цикла. Ловить его исключения некому,
     * кроме самой библиотеки, и вызовов в проекте у него нет
     */
    public boolean isCalledByFramework(MethodDeclaration method) {
        return Mappings.find(method).isPresent() || Annotations.hasAny(method, FRAMEWORK_CALLED) || isTaskEntry(method);
    }

    private boolean isTaskEntry(MethodDeclaration method) {
        String name = method.getNameAsString();
        if (Annotations.hasAny(method, BOUNDARY_ANNOTATIONS) || BOUNDARY_METHODS.contains(name)) {
            return true;
        }
        if (!TASK_METHODS.contains(name)) {
            return false;
        }
        boolean implementsTask = method.getParentNode()
                .filter(parent -> parent instanceof ClassOrInterfaceDeclaration)
                .map(parent -> (ClassOrInterfaceDeclaration) parent)
                .filter(type -> type.getImplementedTypes().stream().anyMatch(implemented -> TASK_TYPES.contains(implemented.getNameAsString()))
                        || type.getExtendedTypes().stream().anyMatch(extended -> TASK_TYPES.contains(extended.getNameAsString())))
                .isPresent();
        // Анонимный new Runnable() { @Override public void run() {...} }
        boolean anonymousTask = method.getParentNode()
                .filter(parent -> parent instanceof ObjectCreationExpr creation && TASK_TYPES.contains(creation.getType().getNameAsString()))
                .isPresent();
        return implementsTask || anonymousTask;
    }

    // Ближайший предок нужного вида в пределах текущего метода
    private <T extends Node> Optional<T> findWithinCallable(Node node, Class<T> kind) {
        Node current = node.getParentNode().orElse(null);
        while (current != null && !(current instanceof BodyDeclaration<?>)) {
            if (kind.isInstance(current)) {
                return Optional.of(kind.cast(current));
            }
            current = current.getParentNode().orElse(null);
        }
        return Optional.empty();
    }
}
