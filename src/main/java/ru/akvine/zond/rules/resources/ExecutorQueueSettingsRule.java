package ru.akvine.zond.rules.resources;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.FieldDeclaration;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.AssignExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.LambdaExpr;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.ObjectCreationExpr;
import com.github.javaparser.ast.stmt.CatchClause;
import com.github.javaparser.ast.stmt.ReturnStmt;
import com.github.javaparser.ast.stmt.ThrowStmt;
import com.github.javaparser.ast.stmt.TryStmt;
import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.models.ConfigFile;
import ru.akvine.zond.models.ConfigProperty;
import ru.akvine.zond.models.ScanContext;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.AbstractContextRule;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.Nodes;
import ru.akvine.zond.rules.support.TestClasses;
import ru.akvine.zond.rules.support.concurrent.PoolActivity;
import ru.akvine.zond.rules.support.concurrent.PoolLimits;
import ru.akvine.zond.rules.support.concurrent.PoolSettings;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Set;

/**
 * Настройки очереди пула потоков. Пул создает потоки сверх corePoolSize, только когда очередь заполнена. У
 * ThreadPoolTaskExecutor очередь по умолчанию безразмерная, поэтому maxPoolSize без queueCapacity не работает
 * никогда. А у пула с ограниченной очередью лишняя задача отклоняется исключением - если политика отказа
 * не задана.
 */
@Component
public class ExecutorQueueSettingsRule extends AbstractContextRule {
    private static final String TASK_EXECUTOR = "ThreadPoolTaskExecutor";
    private static final String THREAD_POOL_EXECUTOR = "ThreadPoolExecutor";
    private static final String SET_MAX = "setMaxPoolSize";
    private static final String SET_CORE = "setCorePoolSize";
    private static final String SET_QUEUE = "setQueueCapacity";
    private static final String SET_HANDLER = "setRejectedExecutionHandler";
    private static final String UNBOUNDED = "Integer.MAX_VALUE";
    private static final Set<String> BOUNDED_QUEUES = Set.of("ArrayBlockingQueue", "LinkedBlockingQueue", "LinkedBlockingDeque");
    // Без политики отказа у конструктора пять аргументов либо шесть, если шестой - фабрика потоков
    private static final int WITHOUT_OPTIONS = 5;
    private static final int WITH_FACTORY_AND_HANDLER = 7;
    private static final Set<String> HANDLER_HINTS = Set.of("Policy", "Handler", "->");
    // Отказ обрабатывают сами: ловят исключение у отправителя
    private static final Set<String> REJECTION_HANDLING = Set.of("RejectedExecutionException", "RuntimeException",
            "Exception", "Throwable");
    private static final Set<String> SUBMISSION = Set.of("execute", "submit", "submitListenable", "invokeAll", "invokeAny");

    private static final String MAX_SIZE_KEY = "spring.task.execution.pool.max-size";
    private static final String QUEUE_KEY = "spring.task.execution.pool.queue-capacity";
    private static final String MAX_IGNORED = ": пул создает потоки сверх corePoolSize, только когда очередь заполнена,"
            + " а очередь по умолчанию безразмерная (Integer.MAX_VALUE) - она не заполнится никогда. Пул так и"
            + " останется на corePoolSize потоков, а задачи будут копиться в памяти; задайте размер очереди: ";

    @Override
    public String code() {
        return RuleCodes.EXECUTOR_QUEUE_SETTINGS_RULE_CODE;
    }

    @Override
    public String description() {
        return "Сканирует код и настройки и ищет maxPoolSize без queueCapacity у ThreadPoolTaskExecutor (он не"
                + " работает) и пулы с ограниченной очередью без политики отказа";
    }

    @Override
    public List<Violation> checkContext(ScanContext context) {
        List<Violation> violations = new ArrayList<>();
        for (SourceFile sourceFile : context.sources()) {
            RejectionHandling handling = new RejectionHandling(sourceFile, context.sources());
            for (ObjectCreationExpr creation : sourceFile.nodesOf(ObjectCreationExpr.class)) {
                String type = creation.getType().getNameAsString();
                if (!TASK_EXECUTOR.equals(type) && !THREAD_POOL_EXECUTOR.equals(type)) {
                    continue;
                }
                if (TestClasses.isInside(creation) || !PoolSettings.supported(creation)
                        || PoolLimits.invalid(creation).isPresent() || PoolActivity.closedUnused(creation)) {
                    continue;
                }
                if (TASK_EXECUTOR.equals(type)) {
                    checkTaskExecutor(sourceFile, creation, handling, violations);
                } else if (isBoundedWithoutHandler(creation) && !handling.present(creation)) {
                    violations.add(violation(sourceFile, creation,
                            "new ThreadPoolExecutor(...) с ограниченной очередью без явной политики отказа: когда очередь"
                                    + " и все потоки заняты, очередная задача отклоняется - execute() и submit()"
                                    + " бросают RejectedExecutionException (политика по умолчанию - AbortPolicy)."
                                    + " Задайте политику явно последним аргументом - CallerRunsPolicy притормозит"
                                    + " отправителя - либо ловите исключение там, где задачу отправляют")
                            .withLevel(ErrorLevel.MINOR));
                }
            }
        }
        for (ConfigFile config : context.configFiles()) {
            Optional<ConfigProperty> maxSize = config.find(MAX_SIZE_KEY);
            if (maxSize.isPresent() && config.find(QUEUE_KEY).isEmpty()) {
                violations.add(violation(config.path(), maxSize.get().line(),
                        MAX_SIZE_KEY + " без " + QUEUE_KEY + MAX_IGNORED + QUEUE_KEY));
            }
        }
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

    /** Проверяем отказы у конкретного пула. Импорт класса исключения ничего не говорит об обработке. */
    public static final class RejectionHandling {
        private final SourceFile source;

        private final List<SourceFile> files;

        public RejectionHandling(SourceFile source, List<SourceFile> files) {
            this.source = source;
            this.files = files;
        }

        public boolean present(ObjectCreationExpr creation) {
            Node binding = creation.getParentNode().orElse(null);
            if (binding instanceof AssignExpr write && write.getValue() == creation) {
                binding = LocalTypes.findDeclaration(write.getTarget()).orElse(null);
            }
            if (!(binding instanceof VariableDeclarator pool)
                    || pool.getParentNode().orElse(null) instanceof FieldDeclaration field && !field.isPrivate()) {
                return false;
            }
            boolean submits = false;
            boolean spring = TASK_EXECUTOR.equals(creation.getType().getNameAsString());
            String name = pool.getNameAsString();
            for (Expression ref : source.nodesOf(Expression.class)) {
                boolean candidate = ref.isNameExpr() && name.equals(ref.asNameExpr().getNameAsString())
                        || ref.isFieldAccessExpr() && name.equals(ref.asFieldAccessExpr().getNameAsString());
                if (!candidate || LocalTypes.findDeclaration(ref).orElse(null) != pool) {
                    continue;
                }
                Node parent = ref.getParentNode().orElse(null);
                if (parent instanceof AssignExpr write && write.getTarget() == ref && write.getValue() == creation) {
                    continue;
                }
                if (parent instanceof ObjectCreationExpr wrapper && ExecutorConsumers.wrapped(files, wrapper,
                        call -> handled(call, spring))) {
                    submits = true;
                    continue;
                }
                if (parent instanceof ReturnStmt && spring
                        && ExecutorConsumers.batchOnly(files, creation)) {
                    submits = true;
                    continue;
                }
                if (!(parent instanceof MethodCallExpr call) || call.getScope().orElse(null) != ref) {
                    return false;
                }
                if (SUBMISSION.contains(call.getNameAsString())) {
                    if (!handled(call, spring)) {
                        return false;
                    }
                    submits = true;
                }
            }
            return submits;
        }

        private boolean handled(MethodCallExpr call, boolean spring) {
            Node boundary = Nodes.enclosingCallable(call).orElse(null);
            for (Node node = call; node != null && node != boundary; node = node.getParentNode().orElse(null)) {
                if (node instanceof LambdaExpr) {
                    break;
                }
                if (node instanceof TryStmt attempt && Nodes.isInside(call, attempt.getTryBlock())) {
                    for (CatchClause handler : attempt.getCatchClauses()) {
                        String caught = LocalTypes.typeName(handler.getParameter().getType());
                        if (REJECTION_HANDLING.contains(caught) || spring && "TaskRejectedException".equals(caught)) {
                            return !handler.getBody().getStatements().isEmpty()
                                    && handler.getBody().findFirst(ThrowStmt.class, thrown ->
                                    !thrown.getExpression().isObjectCreationExpr()).isEmpty();
                        }
                    }
                }
            }
            return false;
        }
    }

    // ThreadPoolTaskExecutor executor = new ThreadPoolTaskExecutor(); executor.setMaxPoolSize(50); ...
    private void checkTaskExecutor(SourceFile sourceFile, ObjectCreationExpr creation,
                                   RejectionHandling handling, List<Violation> violations) {
        Optional<String> name = creation.getParentNode()
                .filter(parent -> parent instanceof VariableDeclarator)
                .map(parent -> ((VariableDeclarator) parent).getNameAsString());
        Optional<Node> callable = Nodes.enclosingCallable(creation);
        if (name.isEmpty() || callable.isEmpty()) {
            return;
        }
        Node pool = creation.getParentNode().get();
        List<MethodCallExpr> setters = callable.get().findAll(MethodCallExpr.class).stream()
                .filter(call -> call.getScope().flatMap(LocalTypes::findDeclaration).orElse(null) == pool)
                .toList();
        Optional<MethodCallExpr> max = setter(setters, SET_MAX);
        Optional<MethodCallExpr> queue = setter(setters, SET_QUEUE);
        boolean unboundedQueue = queue.isEmpty() || queue.filter(call -> UNBOUNDED.equals(argument(call))).isPresent();
        // setCorePoolSize(8) и setMaxPoolSize(8): пул постоянного размера, расти ему и не нужно
        boolean grows = max.isPresent() && !setter(setters, SET_CORE).map(this::argument).equals(max.map(this::argument));
        if (grows && unboundedQueue) {
            violations.add(violation(sourceFile, max.get(),
                    "'" + Nodes.text(max.get()) + "' без setQueueCapacity(...)" + MAX_IGNORED
                            + name.get() + ".setQueueCapacity(...)"));
        }
        if (!unboundedQueue && setter(setters, SET_HANDLER).isEmpty() && !handling.present(creation)) {
            violations.add(violation(sourceFile, queue.get(),
                    "'" + Nodes.text(queue.get()) + "' без setRejectedExecutionHandler(...): когда очередь и все"
                            + " потоки заняты, очередная задача отклоняется - отправитель получает"
                            + " TaskRejectedException (политика по умолчанию - AbortPolicy). Задайте политику явно -"
                            + " CallerRunsPolicy притормозит отправителя - либо ловите исключение там, где задачу"
                            + " отправляют").withLevel(ErrorLevel.MINOR));
        }
    }

    private Optional<MethodCallExpr> setter(List<MethodCallExpr> setters, String name) {
        return setters.stream().filter(call -> name.equals(call.getNameAsString()) && call.getArguments().size() == 1).findFirst();
    }

    private String argument(MethodCallExpr setter) {
        return Nodes.text(Nodes.unwrap(setter.getArgument(0)));
    }

    // new ThreadPoolExecutor(4, 16, 60, SECONDS, new ArrayBlockingQueue<>(100)) - отказ по умолчанию бросает исключение
    private boolean isHandler(Expression option) {
        Expression value = LocalTypes.initialExpression(option);
        return LocalTypes.typeOf(option).filter("RejectedExecutionHandler"::equals).isPresent()
                || value.isLambdaExpr() && value.asLambdaExpr().getParameters().size() == 2
                || !value.isLambdaExpr() && HANDLER_HINTS.stream().anyMatch(value.toString()::contains);
    }

    private boolean isBoundedWithoutHandler(ObjectCreationExpr creation) {
        List<Expression> arguments = creation.getArguments();
        if (arguments.size() < WITHOUT_OPTIONS || arguments.size() >= WITH_FACTORY_AND_HANDLER) {
            return false;
        }
        Expression queue = LocalTypes.initialExpression(arguments.get(WITHOUT_OPTIONS - 1));
        boolean bounded = queue.isObjectCreationExpr() && !PoolSettings.unbounded(queue)
                && BOUNDED_QUEUES.contains(queue.asObjectCreationExpr().getType().getNameAsString())
                && !queue.asObjectCreationExpr().getArguments().isEmpty();
        boolean handler = arguments.size() > WITHOUT_OPTIONS && isHandler(arguments.get(WITHOUT_OPTIONS));
        return bounded && !handler;
    }
}
