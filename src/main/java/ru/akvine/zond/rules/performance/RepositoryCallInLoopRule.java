package ru.akvine.zond.rules.performance;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.MethodReferenceExpr;
import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.Confidence;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.models.RuleParameter;
import ru.akvine.zond.models.ScanContext;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.AbstractRule;
import ru.akvine.zond.rules.ContextRule;
import ru.akvine.zond.rules.ProjectRule;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.support.CallChains;
import ru.akvine.zond.rules.support.CallGraph;
import ru.akvine.zond.rules.support.CallbackLoops;
import ru.akvine.zond.rules.support.CodeContexts;
import ru.akvine.zond.rules.support.DatabaseExecution;
import ru.akvine.zond.rules.support.DatabaseIterations;
import ru.akvine.zond.rules.support.DatabasePartitions;
import ru.akvine.zond.rules.support.IterationBounds;
import ru.akvine.zond.rules.support.Lifecycle;
import ru.akvine.zond.rules.support.Loops;
import ru.akvine.zond.rules.support.MapperCalls;
import ru.akvine.zond.rules.support.MapperStatements;
import ru.akvine.zond.rules.support.Repositories;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.OptionalLong;

@Component
public class RepositoryCallInLoopRule extends AbstractRule implements ProjectRule, ContextRule {
    private final int targetJava;

    public RepositoryCallInLoopRule() {
        this(0);
    }

    @org.springframework.beans.factory.annotation.Autowired
    public RepositoryCallInLoopRule(@org.springframework.beans.factory.annotation.Value("${zond.scan.target-java:0}") int targetJava) {
        this.targetJava = targetJava;
    }

    private static final String BATCH_ADVICE = ". При обработке нескольких элементов возможны отдельные "
            + "запросы к БД (N+1). Проверьте число запросов и возможность пакетной обработки "
            + "через findAllById, saveAll или запрос с IN.";
    private static final String PARTITION_ADVICE = ". Цикл обрабатывает пакеты. Для этой операции не удалось "
            + "подтвердить передачу текущего пакета целиком. Сверьте её аргументы и количество запросов на пакет.";
    private static final RuleParameter MAX_CALL_DEPTH = new RuleParameter(
            "max-call-depth", 3, "На сколько вызовов вглубь от цикла искать обращение к репозиторию; 0 - не искать");

    @Override
    public List<RuleParameter> parameters() {
        return List.of(MAX_CALL_DEPTH);
    }

    @Override
    public String code() {
        return RuleCodes.REPOSITORY_CALL_IN_LOOP_RULE_CODE;
    }

    @Override
    public String description() {
        return "Сканирует код и ищет обращения к репозиторию в цикле и в поэлементных операциях стримов (в лямбдах"
                + " и по ссылкам на методы), в том числе спрятанные в методах, которые вызываются из цикла";
    }

    @Override
    public List<Violation> check(SourceFile source) {
        return checkProject(List.of(source));
    }

    @Override
    public List<Violation> checkProject(List<SourceFile> sourceFiles) {
        return checkContext(new ScanContext(Path.of("."), sourceFiles, List.of(), List.of()));
    }

    @Override
    public List<Violation> checkContext(ScanContext context) {
        List<SourceFile> sourceFiles = context.sources();
        CallGraph graph = CallGraph.of(sourceFiles);
        Lifecycle lifecycle = Lifecycle.of(sourceFiles);
        DatabaseCost cost = new DatabaseCost(context, graph);
        CallbackLoops callbacks = new CallbackLoops(targetJava);
        MapperCalls mappers = new MapperCalls(graph, new MapperStatements(context, graph.classes()), targetJava);
        int depth = value(MAX_CALL_DEPTH);
        boolean explain = explainPaths();
        List<Violation> violations = new ArrayList<>();
        for (SourceFile sourceFile : sourceFiles) {
            // ids.stream().map(repository::findById): вызова в коде нет, но запрос уходит на каждый элемент
            for (MethodReferenceExpr reference : sourceFile.nodesOf(MethodReferenceExpr.class)) {
                if (callbacks.operation(reference).isEmpty() || CodeContexts.isInCatch(reference)
                        || (Repositories.isRepositoryReference(reference) || mappers.find(reference) != null)
                        && DatabasePartitions.consumesBatch(reference)) {
                    continue;
                }
                RepositoryOperation operation = new RepositoryOperation(graph, mappers, depth);
                operation.describe(reference)
                        .filter(problem -> callbacks.mayRepeat(reference))
                        .filter(problem -> !lifecycle.isAtStartupOrShutdown(reference) && !DatabaseIterations.fixedTestCases(reference))
                        .ifPresent(problem -> {
                            String advice = DatabasePartitions.consumesBatch(reference)
                                    ? PARTITION_ADVICE : operation.advice(BATCH_ADVICE);
                            Violation issue = violation(sourceFile, reference, problem.text() + repetitions(reference)
                                    + callbacks.advice(reference, advice)).withEvidence(problem.evidence(reference))
                                    .withConfidence(callbacks.confidence(reference, problem.confidence()));
                            violations.add(operation.complete(issue, explain));
                        });
            }
            for (MethodCallExpr call : sourceFile.nodesOf(MethodCallExpr.class)) {
                // В цикле повторных попыток запрос повторяется по числу попыток, а не по числу элементов
                // Запрос в catch выполняется, только когда обработка элемента сорвалась, а не для каждого
                // Загрузка справочников при запуске выполняется один раз, в том числе из start(), который вызывает
                // @PostConstruct другого бина; вызов, за которым цикл кончается, - тоже
                // Задача, которую в цикле только ставят в расписание, выполняется позже и не по числу элементов
                if (!callbacks.overData(call, DatabaseIterations::overData) || CodeContexts.isInCatch(call)
                        || Loops.endsIteration(call)
                        || DatabaseIterations.excluded(call) || DatabaseIterations.batchCursor(call, graph)
                        || BatchQueries.covers(call, graph)) {
                    continue;
                }
                RepositoryOperation operation = new RepositoryOperation(graph, mappers, depth);
                operation.describe(call)
                        .filter(problem -> callbacks.mayRepeat(call))
                        .filter(problem -> !lifecycle.isAtStartupOrShutdown(call) && !DatabaseIterations.fixedTestCases(call))
                        .filter(problem -> problem.chain().isPresent() || !DatabasePartitions.consumesBatch(call)
                                && !DatabasePartitions.bindsChunk(call))
                        .ifPresent(problem -> {
                            Violation issue = report(sourceFile, call, problem, callbacks, operation.advice(BATCH_ADVICE));
                            violations.add(cost.assess(operation.complete(issue, explain), call));
                        });
            }
        }
        return violations;
    }

    public Violation report(SourceFile file, MethodCallExpr call, LoopOperation problem, CallbackLoops callbacks,
                            String batchAdvice) {
        Confidence confidence = problem.confidence();
        String advice = callbacks.advice(call, batchAdvice);
        if (problem.chain().filter(CallChains.Found::unboundInitializer).isPresent()) {
            confidence = Confidence.SUSPICION;
            advice = ". Контейнер может выбрать разные инициализаторы. Проверьте тип и область видимости бина."
                    + " Повторное получение готового singleton не запускает его инициализацию.";
        } else if (callbacks.count(call).conditional()) {
            confidence = Confidence.SUSPICION;
        } else if (DatabaseExecution.managedChange(call)) {
            confidence = Confidence.SUSPICION;
            advice = ". Контекст персистентности может отложить запись до flush или объединить несколько изменений."
                    + " Проверьте фактическое число команд SQL и настройки пакетной записи.";
        } else if (DatabaseIterations.insideTestAssertion(call)) {
            confidence = Confidence.SUSPICION;
            advice = ". Запрос выполняется внутри тестовой проверки. Оцените число итераций на тестовых данных.";
        } else if (DatabasePartitions.sourceOf(call) != null) {
            confidence = confidence == Confidence.CONFIRMED ? Confidence.PROBABLE : confidence;
            advice = PARTITION_ADVICE;
        } else if (problem.chain().filter(CallChains.Found::conditional).isPresent()) {
            confidence = confidence == Confidence.CONFIRMED ? Confidence.PROBABLE : confidence;
            advice = ". Путь к операции зависит от ветвления или вызова обработчика."
                    + " Проверьте, как часто выполняется запрос и есть ли риск N+1.";
        }
        // Каждый элемент отдан пулу отдельной задачей, возможно, со своей транзакцией.
        if (CodeContexts.isInExecutorTask(call)) {
            confidence = Confidence.SUSPICION;
        }
        return violation(file, call, problem.text() + repetitions(call) + advice)
                .withEvidence(problem.evidence(call)).withConfidence(confidence);
    }

    @Override
    public ErrorLevel errorLevel() {
        return ErrorLevel.MAJOR;
    }

    @Override
    public ErrorType errorType() {
        return ErrorType.PERFORMANCE;
    }

    public String repetitions(Node operation) {
        OptionalLong bound = IterationBounds.repetitionBound(operation);
        return bound.isPresent() ? ". Верхняя граница числа элементов за проход — " + bound.getAsLong() : "";
    }
}
