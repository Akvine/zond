package ru.akvine.zond.rules.resources;

import com.github.javaparser.ast.body.ClassOrInterfaceDeclaration;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.NameExpr;
import com.github.javaparser.ast.expr.ObjectCreationExpr;
import com.github.javaparser.ast.CompilationUnit;
import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.FieldDeclaration;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.AssignExpr;
import com.github.javaparser.ast.nodeTypes.NodeWithArguments;
import com.github.javaparser.ast.stmt.ReturnStmt;
import com.github.javaparser.ast.stmt.TryStmt;
import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.Confidence;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.AbstractRule;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.support.Annotations;
import ru.akvine.zond.rules.support.CodeContexts;
import ru.akvine.zond.rules.support.ExecutionSources;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.MethodCalls;
import ru.akvine.zond.rules.support.Nodes;
import ru.akvine.zond.rules.support.ValueOrigins;
import ru.akvine.zond.rules.support.concurrent.PoolLimits;
import ru.akvine.zond.rules.support.concurrent.PoolSettings;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Optional;
import java.util.Set;

@Component
public class UnboundedExecutorRule extends AbstractRule {
    private static final String EXECUTORS = "Executors";
    private static final String THREAD_POOL_EXECUTOR = "ThreadPoolExecutor";
    private static final String MAX_VALUE = "Integer.MAX_VALUE";

    // Создают поток на каждую задачу, если свободных нет
    private static final Set<String> UNBOUNDED_THREADS_FACTORIES = Set.of("newCachedThreadPool");

    // Число потоков ограничено, но очередь задач - LinkedBlockingQueue без предела
    private static final Set<String> UNBOUNDED_QUEUE_FACTORIES = Set.of(
            "newFixedThreadPool", "newSingleThreadExecutor", "newScheduledThreadPool",
            "newSingleThreadScheduledExecutor");

    private static final Set<String> SCHEDULED_FACTORIES =
            Set.of("newScheduledThreadPool", "newSingleThreadScheduledExecutor");
    // Повторяющаяся задача ставится в очередь один раз и сама себя переставляет
    private static final Set<String> PERIODIC = Set.of("scheduleAtFixedRate", "scheduleWithFixedDelay");
    private static final Set<String> ONE_SHOT = Set.of("schedule", "submit", "execute", "invokeAll", "invokeAny");

    private static final Set<String> SHUTDOWN_METHODS = Set.of("shutdown", "shutdownNow", "close");

    @Override
    public String code() {
        return RuleCodes.UNBOUNDED_EXECUTOR_RULE_CODE;
    }

    @Override
    public String description() {
        return "Сканирует код и ищет пулы потоков без ограничения числа потоков или размера очереди";
    }

    @Override
    public List<Violation> check(SourceFile sourceFile) {
        List<Violation> violations = new ArrayList<>();

        for (MethodCallExpr call : sourceFile.nodesOf(MethodCallExpr.class)) {
            String name = call.getNameAsString();
            if (!MethodCalls.isCallOn(call, EXECUTORS, name)) {
                continue;
            }
            if (UNBOUNDED_THREADS_FACTORIES.contains(name)) {
                violations.add(violation(sourceFile, call,
                        "Executors." + name + "(): число потоков не ограничено, под нагрузкой пул создаст их"
                                + " столько, сколько придет задач; используйте ThreadPoolExecutor с явными пределами"));
            }
            if (UNBOUNDED_QUEUE_FACTORIES.contains(name) && isQueueGrowing(call, name)) {
                if (ExecutionSources.test(sourceFile) && closedAfterEachTest(call)) {
                    violations.add(violation(sourceFile, call, "Очередь пула не ограничена."
                            + " Пул закрывается после каждого теста. Проверьте объём задач внутри одного теста,"
                            + " если их число зависит от входных данных").withConfidence(Confidence.SUSPICION));
                    continue;
                }
                violations.add(violation(sourceFile, call,
                        "Executors." + name + "(...): очередь задач не ограничена, при медленной обработке задачи"
                                + " копятся до OutOfMemoryError; используйте ThreadPoolExecutor с ограниченной"
                                + " очередью и политикой отказа"));
            }
        }

        for (ObjectCreationExpr creation : sourceFile.nodesOf(ObjectCreationExpr.class)) {
            if (THREAD_POOL_EXECUTOR.equals(creation.getType().getNameAsString())
                    && PoolSettings.supported(creation) && PoolLimits.invalid(creation).isEmpty()
                    && (PoolSettings.unbounded(creation.getArgument(4))
                    || MAX_VALUE.equals(Nodes.text(creation.getArgument(1)))
                    || ValueOrigins.number(creation.getArgument(1)) == Integer.MAX_VALUE)) {
                boolean queue = PoolSettings.unbounded(creation.getArgument(4));
                String reason = queue
                        ? "Очередь ThreadPoolExecutor фактически не ограничена. При перегрузке задачи накапливаются,"
                        + " пул обычно не растёт сверх corePoolSize, а политика отказа не ограничивает поток задач"
                        : "Число потоков ThreadPoolExecutor ограничено только Integer.MAX_VALUE";
                violations.add(violation(sourceFile, creation,
                        reason + ". Установите конечные пределы очереди и числа потоков"));
            }
        }

        violations.sort(Comparator.comparingInt(Violation::line));
        return violations;
    }

    @Override
    public ErrorLevel errorLevel() {
        return ErrorLevel.MAJOR;
    }

    @Override
    public ErrorType errorType() {
        return ErrorType.RESOURCE;
    }

    /**
     * Планировщик, которому только расписывают повторяющиеся задачи: его очередь не растет. Разовые задачи
     * (schedule, submit, execute) могут копиться, как и в обычном пуле.
     */
    private boolean isOnlyPeriodic(MethodCallExpr creation) {
        Optional<String> name = creation.getParentNode()
                .flatMap(parent -> parent instanceof VariableDeclarator variable
                        ? Optional.of(variable.getNameAsString())
                        : parent instanceof AssignExpr assign ? Optional.of(MethodCalls.receiverName(assign.getTarget()))
                        : Optional.empty());
        Optional<CompilationUnit> unit = creation.findCompilationUnit();
        if (name.isEmpty() || unit.isEmpty()) {
            return false;
        }
        List<String> used = unit.get().findAll(MethodCallExpr.class).stream()
                .filter(call -> call.getScope().filter(scope -> MethodCalls.receiverName(scope).equals(name.get())).isPresent())
                .map(MethodCallExpr::getNameAsString)
                .toList();
        return used.stream().anyMatch(PERIODIC::contains) && used.stream().noneMatch(ONE_SHOT::contains);
    }

    private boolean isQueueGrowing(MethodCallExpr creation, String factory) {
        return !(SCHEDULED_FACTORIES.contains(factory) && isOnlyPeriodic(creation)) && !isBatchPool(creation)
                && !isFedOnlyAtStartup(creation);
    }

    /**
     * watcher = Executors.newSingleThreadExecutor(); @PostConstruct void init() { watcher.submit(this::watchFiles); }
     * Пулу отдают работу только при запуске: это выделенный поток под вечный цикл, и очередь у него не растет
     */
    private boolean isFedOnlyAtStartup(MethodCallExpr creation) {
        Optional<String> name = creation.getParentNode()
                .flatMap(parent -> parent instanceof VariableDeclarator variable
                        ? Optional.of(variable.getNameAsString())
                        : parent instanceof AssignExpr assign ? Optional.of(MethodCalls.receiverName(assign.getTarget()))
                        : Optional.empty());
        Optional<CompilationUnit> unit = creation.findCompilationUnit();
        if (name.isEmpty() || unit.isEmpty()) {
            return false;
        }
        List<MethodCallExpr> tasks = unit.get().findAll(MethodCallExpr.class).stream()
                .filter(call -> ONE_SHOT.contains(call.getNameAsString()) || PERIODIC.contains(call.getNameAsString()))
                .filter(call -> call.getScope().filter(scope -> MethodCalls.receiverName(scope).equals(name.get())).isPresent())
                .toList();
        // Пул, который отдают другим объектам (return executor, new Worker(executor)), наполняют уже не здесь
        boolean isHandedOver = unit.get().findAll(NameExpr.class).stream()
                .filter(usage -> usage.getNameAsString().equals(name.get()))
                .anyMatch(usage -> usage.getParentNode()
                        .filter(parent -> parent instanceof ReturnStmt
                                || parent instanceof NodeWithArguments<?> call && call.getArguments().contains(usage))
                        .isPresent());
        return !tasks.isEmpty() && !isHandedOver && tasks.stream().allMatch(this::isInStartupEntry);
    }

    // Прямо в конструкторе либо в методе, который вызывает контейнер (@PostConstruct, afterPropertiesSet), а не
    // в закрытом методе по цепочке от него: тот может оказаться вечным циклом, который ставит задачи все время
    private boolean isInStartupEntry(MethodCallExpr task) {
        Optional<Node> callable = Nodes.enclosingCallable(task);
        if (callable.isEmpty() || Nodes.isInNestedScope(task, callable.get()) || !CodeContexts.isStartup(task)) {
            return false;
        }
        return !(callable.get() instanceof MethodDeclaration method)
                || !method.isPrivate() || !method.getAnnotations().isEmpty();
    }

    /**
     * ExecutorService executor = Executors.newFixedThreadPool(threads); try { ... } finally { executor.shutdown(); }
     * Пул создан и остановлен в одном методе: в его очереди только задачи этого вызова, и их столько, сколько
     * элементов в уже загруженной коллекции. Под нагрузкой копится очередь пула, который живет в поле
     */
    private boolean isBatchPool(MethodCallExpr creation) {
        Optional<VariableDeclarator> variable = creation.getParentNode()
                .filter(parent -> parent instanceof VariableDeclarator)
                .map(parent -> (VariableDeclarator) parent);
        Optional<Node> declaration = variable.flatMap(Node::getParentNode);
        Optional<Node> callable = Nodes.enclosingCallable(creation);
        boolean field = declaration.filter(node -> node instanceof FieldDeclaration).isPresent();
        if (variable.isEmpty() || callable.isEmpty() || field) {
            return false;
        }
        // try (ExecutorService executor = Executors.newFixedThreadPool(4)) { ... }
        boolean resource = declaration.flatMap(Node::getParentNode).filter(owner -> owner instanceof TryStmt).isPresent();
        String name = variable.get().getNameAsString();
        return resource || callable.get().findAll(MethodCallExpr.class).stream()
                .anyMatch(call -> SHUTDOWN_METHODS.contains(call.getNameAsString())
                        && call.getScope().filter(scope -> scope.toString().equals(name)).isPresent());
    }

    private boolean closedAfterEachTest(MethodCallExpr creation) {
        if (!(creation.getParentNode().orElse(null) instanceof AssignExpr assignment)
                || assignment.getValue() != creation || assignment.getOperator() != AssignExpr.Operator.ASSIGN
                || !(LocalTypes.findDeclaration(assignment.getTarget()).orElse(null) instanceof VariableDeclarator pool)
                || !(pool.getParentNode().orElse(null) instanceof FieldDeclaration field) || field.isStatic()
                || !(field.getParentNode().orElse(null) instanceof ClassOrInterfaceDeclaration type)
                || creation.findAncestor(MethodDeclaration.class)
                .filter(method -> Annotations.hasAny(method, Set.of("Before", "BeforeEach"))).isEmpty()) {
            return false;
        }
        return type.getMethods().stream()
                .filter(method -> Annotations.hasAny(method, Set.of("After", "AfterEach")))
                .flatMap(method -> method.getBody().stream())
                .flatMap(body -> body.getStatements().stream())
                .filter(statement -> statement.isExpressionStmt()
                        && statement.asExpressionStmt().getExpression() instanceof MethodCallExpr)
                .map(statement -> statement.asExpressionStmt().getExpression().asMethodCallExpr())
                .anyMatch(call -> SHUTDOWN_METHODS.contains(call.getNameAsString())
                        && call.getScope().flatMap(LocalTypes::findDeclaration).orElse(null) == pool);
    }
}
