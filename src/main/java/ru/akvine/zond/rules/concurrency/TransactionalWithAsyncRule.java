package ru.akvine.zond.rules.concurrency;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.MethodReferenceExpr;
import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.Confidence;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.AbstractRule;
import ru.akvine.zond.rules.ProjectRule;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.support.Annotations;
import ru.akvine.zond.rules.support.CallChains;
import ru.akvine.zond.rules.support.CallGraph;
import ru.akvine.zond.rules.support.CodeContexts;
import ru.akvine.zond.rules.support.ConstantValues;
import ru.akvine.zond.rules.support.LocalTypes;
import ru.akvine.zond.rules.support.MethodReferences;
import ru.akvine.zond.rules.support.Nodes;
import ru.akvine.zond.rules.support.ParallelPipelines;
import ru.akvine.zond.rules.support.ProjectClasses;
import ru.akvine.zond.rules.support.Repositories;
import ru.akvine.zond.rules.support.SpringContexts;
import ru.akvine.zond.rules.support.TransactionScopes;
import ru.akvine.zond.rules.support.TransactionalAnnotations;

import java.util.ArrayList;
import java.util.IdentityHashMap;
import java.util.Map;
import java.util.List;
import java.util.Optional;
import java.util.Set;

@Component
public class TransactionalWithAsyncRule extends AbstractRule implements ProjectRule {
    private static final String ASYNC = "Async";
    private static final String START = "start";
    private static final String EXECUTE = "execute";
    private static final String THREAD = "Thread";

    // Запускают работу в другом потоке
    private static final Set<String> ASYNC_STARTS = Set.of("submit", "schedule", "runAsync", "supplyAsync");
    // На сколько вызовов вглубь от лямбды искать обращение к репозиторию
    private static final int CALL_DEPTH = 3;

    @Override
    public String code() {
        return RuleCodes.TRANSACTIONAL_WITH_ASYNC_RULE_CODE;
    }

    @Override
    public String description() {
        return "Сканирует код и ищет асинхронный запуск внутри транзакции - в том числе вызов @Async-метода"
                + " другого бина и параллельный стрим с обращением к базе - и сочетание @Transactional с @Async";
    }

    @Override
    public List<Violation> checkProject(List<SourceFile> sourceFiles) {
        CallGraph graph = CallGraph.of(sourceFiles);
        ProjectClasses classes = ProjectClasses.of(sourceFiles);
        List<Violation> violations = new ArrayList<>();
        Map<MethodCallExpr, ParallelPipelines.Pipeline> pipelines = new IdentityHashMap<>();
        for (SourceFile source : sourceFiles) {
            for (ParallelPipelines.Pipeline pipeline : ParallelPipelines.of(source).pipelines()) {
                pipelines.put(pipeline.terminal(), pipeline);
            }
        }
        for (SpringContexts.Candidate candidate : graph.contexts().transactionalMethods(sourceFiles)) {
            if (candidate.context().entry() != SpringContexts.Scope.TEST) {
                check(candidate, graph, classes, pipelines, violations);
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
        return ErrorType.CONCURRENCY;
    }

    public void check(SpringContexts.Candidate candidate, CallGraph graph, ProjectClasses classes,
                      Map<MethodCallExpr, ParallelPipelines.Pipeline> pipelines, List<Violation> violations) {
        MethodDeclaration method = candidate.method();
        SourceFile sourceFile = candidate.file();
        String boundary = TransactionalAnnotations.transactionOf(method).isPresent()
                ? "@Transactional-метода" : "транзакции метода";
        if (candidate.context().entry().established() && Annotations.has(method, ASYNC)) {
            violations.add(violation(sourceFile, method,
                    "@Transactional вместе с @Async на методе '" + method.getNameAsString() + "': метод"
                            + " выполнится в другом потоке и в собственной транзакции - транзакция вызывающего"
                            + " кода на него не распространяется, ее откат этот метод не затронет"));
        }

        for (Node node : graph.operations().sitesOf(method)) {
            if (!(node instanceof MethodCallExpr call) || ConstantValues.isUnreachable(call, method)
                    || !candidate.context().at(call).established()) {
                continue;
            }
            ParallelPipelines.Pipeline pipeline = pipelines.get(call);
            Optional<String> storage = pipeline == null ? Optional.empty() : storageInParallel(pipeline, graph, classes);
            if (storage.isPresent()) {
                violations.add(violation(sourceFile, pipeline.mode().getName(),
                        "Параллельный стрим внутри " + boundary + " '" + method.getNameAsString()
                                + "' обращается к базе ('" + storage.get() + "'). Обработчик может выполняться"
                                + " в другом потоке без транзакции вызывающего метода. Откат не затронет"
                                + " уже зафиксированную там запись, а чтение ленивой связи может вызвать"
                                + " LazyInitializationException. Обрабатывайте данные последовательно"
                                + " или явно разделяйте транзакции"));
                continue;
            }
            if (isAsyncStart(call)) {
                violations.add(violation(sourceFile, call,
                        "Асинхронный запуск '" + call.getNameAsString() + "(...)' внутри " + boundary + " '"
                                + method.getNameAsString() + "': транзакция привязана к потоку и в задачу не"
                                + " передается - задача не увидит незафиксированных изменений и не откатится"
                                + " вместе с транзакцией; запускайте ее после фиксации"));
                continue;
            }
            asyncTarget(call, graph).ifPresent(target -> violations.add(violation(sourceFile, call,
                    "Вызов @Async-метода '" + call.getScope().map(scope -> scope + ".").orElse("")
                            + call.getNameAsString() + "(...)' внутри " + boundary + " '"
                            + method.getNameAsString() + "': транзакция на него не распространяется - он"
                            + " выполнится в другом потоке, не увидит незафиксированных изменений (например,"
                            + " только что сохраненную запись) и не откатится вместе с транзакцией, а его"
                            + " ошибка ее не откатит; запускайте его после фиксации:"
                            + " @TransactionalEventListener(phase = AFTER_COMMIT) либо"
                            + " TransactionSynchronization.afterCommit()")
                    .withConfidence(graph.isExact(call) ? Confidence.CONFIRMED : Confidence.PROBABLE)));
        }
    }

    /**
     * @return обращение к репозиторию в операциях параллельного стрима: в лямбде, по ссылке на метод либо в
     * методе, который из лямбды вызывают
     */
    public Optional<String> storageInParallel(ParallelPipelines.Pipeline pipeline, CallGraph graph,
                                              ProjectClasses classes) {
        for (ParallelPipelines.Callback callback : pipeline.callbacks()) {
            Expression argument = callback.action();
            // orderRepository::save либо this::enrich, где enrich сам ходит в репозиторий
            Optional<String> reference = argument.findAll(MethodReferenceExpr.class).stream()
                    .map(found -> Repositories.isRepositoryReference(found)
                            ? Optional.of(Nodes.text(found))
                            : MethodReferences.targets(found, classes).stream()
                            .map(target -> CallChains.find(graph, target, CALL_DEPTH, skipped -> false, this::describeStorage))
                            .flatMap(Optional::stream)
                            .map(CallChains.Found::operation)
                            .findFirst())
                    .flatMap(Optional::stream)
                    .findFirst();
            if (reference.isPresent()) {
                return reference;
            }
            for (MethodCallExpr inner : argument.findAll(MethodCallExpr.class)) {
                Optional<String> found = describeStorage(inner).or(() -> graph.targetsOf(inner).stream()
                        .map(target -> CallChains.find(graph, target, CALL_DEPTH, skipped -> false, this::describeStorage))
                        .flatMap(Optional::stream)
                        .map(CallChains.Found::operation)
                        .findFirst());
                if (found.isPresent()) {
                    return found;
                }
            }
        }
        return Optional.empty();
    }

    public Optional<String> describeStorage(Node node) {
        return node instanceof MethodCallExpr call && Repositories.isRepositoryCall(call)
                ? Optional.of(call.getScope().map(scope -> Nodes.text(scope) + ".").orElse("") + call.getNameAsString())
                : Optional.empty();
    }

    /**
     * @return @Async-метод другого бина, который вызывают отсюда. Вызов своего же метода идет мимо прокси и
     * выполняется в том же потоке - о нем сообщает отдельное правило
     */
    public Optional<MethodDeclaration> asyncTarget(MethodCallExpr call, CallGraph graph) {
        Optional<Expression> scope = call.getScope().map(Nodes::unwrap);
        if (scope.isEmpty() || scope.get().isThisExpr() || scope.get().isSuperExpr()) {
            return Optional.empty();
        }
        List<MethodDeclaration> targets = graph.targetsOf(call);
        // Вызов может вести в несколько реализаций: асинхронным его делает только то, что таковы они все
        boolean async = !targets.isEmpty() && targets.stream().allMatch(target ->
                TransactionScopes.throughProxy(call, target) && TransactionScopes.isAsync(target));
        return async ? Optional.of(targets.get(0)) : Optional.empty();
    }

    public boolean isAsyncStart(MethodCallExpr call) {
        String name = call.getNameAsString();
        if (ASYNC_STARTS.contains(name)) {
            return call.getScope().isPresent() && !call.getArguments().isEmpty();
        }
        // execute есть и у JdbcTemplate, и у Statement, поэтому берем только execute с лямбдой или ссылкой на метод
        if (EXECUTE.equals(name) && CodeContexts.isExecutorCall(call)) {
            return call.getArguments().stream()
                    .anyMatch(argument -> argument.isLambdaExpr() || argument.isMethodReferenceExpr());
        }
        return START.equals(name)
                && call.getScope().flatMap(LocalTypes::typeOf).filter(THREAD::equals).isPresent();
    }
}
