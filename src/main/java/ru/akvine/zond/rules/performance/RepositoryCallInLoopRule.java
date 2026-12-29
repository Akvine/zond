package ru.akvine.zond.rules.performance;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.MethodReferenceExpr;
import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.Confidence;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.models.RuleParameter;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.AbstractRule;
import ru.akvine.zond.rules.ProjectRule;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.support.CallChains;
import ru.akvine.zond.rules.support.CallGraph;
import ru.akvine.zond.rules.support.CodeContexts;
import ru.akvine.zond.rules.support.DatabaseExecution;
import ru.akvine.zond.rules.support.DatabaseIterations;
import ru.akvine.zond.rules.support.DatabasePartitions;
import ru.akvine.zond.rules.support.IterationBounds;
import ru.akvine.zond.rules.support.Lifecycle;
import ru.akvine.zond.rules.support.Loops;
import ru.akvine.zond.rules.support.MethodReferences;
import ru.akvine.zond.rules.support.Nodes;
import ru.akvine.zond.rules.support.ProjectClasses;
import ru.akvine.zond.rules.support.Repositories;
import ru.akvine.zond.rules.support.StreamDemand;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.OptionalLong;

@Component
public class RepositoryCallInLoopRule extends AbstractRule implements ProjectRule {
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
    public List<Violation> checkProject(List<SourceFile> sourceFiles) {
        CallGraph graph = CallGraph.of(sourceFiles);
        Lifecycle lifecycle = Lifecycle.of(sourceFiles);
        ProjectClasses classes = ProjectClasses.of(sourceFiles);
        List<Violation> violations = new ArrayList<>();
        for (SourceFile sourceFile : sourceFiles) {
            // ids.stream().map(repository::findById): вызова в коде нет, но запрос уходит на каждый элемент
            for (MethodReferenceExpr reference : sourceFile.nodesOf(MethodReferenceExpr.class)) {
                if (MethodReferences.perElementOperation(reference).isEmpty() || CodeContexts.isInCatch(reference)
                        || Repositories.isRepositoryReference(reference) && DatabasePartitions.consumesBatch(reference)) {
                    continue;
                }
                describe(reference, graph, classes)
                        .filter(problem -> StreamDemand.mayRepeat(reference, targetJava))
                        .filter(problem -> !lifecycle.isAtStartupOrShutdown(reference) && !DatabaseIterations.fixedTestCases(reference))
                        .ifPresent(problem -> violations.add(violation(sourceFile, reference, problem.text()
                                + repetitions(reference) + (DatabasePartitions.consumesBatch(reference) ? PARTITION_ADVICE : BATCH_ADVICE))
                                .withEvidence(problem.evidence(reference))
                                .withConfidence(problem.confidence())));
            }
            for (MethodCallExpr call : sourceFile.nodesOf(MethodCallExpr.class)) {
                // В цикле повторных попыток запрос повторяется по числу попыток, а не по числу элементов
                // Запрос в catch выполняется, только когда обработка элемента сорвалась, а не для каждого
                // Загрузка справочников при запуске выполняется один раз, в том числе из start(), который вызывает
                // @PostConstruct другого бина; вызов, за которым цикл кончается, - тоже
                // Задача, которую в цикле только ставят в расписание, выполняется позже и не по числу элементов
                if (!DatabaseIterations.overData(call) || CodeContexts.isInCatch(call) || Loops.endsIteration(call)
                        || DatabaseIterations.excluded(call) || DatabaseIterations.batchCursor(call, graph)
                        || BatchQueries.covers(call, graph)) {
                    continue;
                }
                describe(call, graph)
                        .filter(problem -> StreamDemand.mayRepeat(call, targetJava))
                        .filter(problem -> !lifecycle.isAtStartupOrShutdown(call) && !DatabaseIterations.fixedTestCases(call))
                        .filter(problem -> problem.chain().isPresent() || !DatabasePartitions.consumesBatch(call)
                                && !DatabasePartitions.bindsChunk(call))
                        .ifPresent(problem -> violations.add(report(sourceFile, call, problem)));
            }
        }
        return violations;
    }

    private Violation report(SourceFile file, MethodCallExpr call, LoopOperation problem) {
        Confidence confidence = problem.confidence();
        String advice = BATCH_ADVICE;
        if (DatabaseExecution.managedChange(call)) {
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

    private String repetitions(Node operation) {
        OptionalLong bound = IterationBounds.repetitionBound(operation);
        return bound.isPresent() ? ". Верхняя граница числа элементов за проход — " + bound.getAsLong() : "";
    }

    public Optional<LoopOperation> describe(MethodCallExpr call, CallGraph graph) {
        if (graph.operations().repositoryAccess(call) || DatabaseIterations.repeatedSql(call, graph.operations())) {
            // Репозиторий, опознанный только по имени объекта (параметр лямбды repository без типа), - не улика
            // уровня "подтверждено"
            return Optional.of(new LoopOperation(
                    operationName(call, graph) + " '" + describeCall(call) + "' в цикле",
                    DatabaseIterations.repeatedSql(call, graph.operations()) || Repositories.isRepositoryByType(call)
                            ? Confidence.CONFIRMED : Confidence.PROBABLE));
        }

        Optional<CallChains.Found> callback = CallChains.callbackOperation(graph, call, value(MAX_CALL_DEPTH),
                edge -> false, node -> describeRepositoryCall(node, graph));
        if (callback.isPresent()) {
            return Optional.of(new LoopOperation(
                    "Вызов '" + call.getNameAsString() + "(...)' в цикле выполняет обработчик из "
                            + callback.get().chain() + " с операцией БД '" + callback.get().operation() + "'",
                    Confidence.PROBABLE, callback));
        }

        // enrich(order) в цикле, а запрос к БД - внутри enrich или еще глубже
        for (MethodDeclaration target : graph.targetsOf(call)) {
            Optional<CallChains.Found> found = findOperation(graph, call, target);
            if (found.isPresent()) {
                return Optional.of(new LoopOperation(
                        "Вызов '" + call.getNameAsString() + "(...)' в цикле приводит к операции с БД '"
                                + found.get().operation() + "' (через вызов " + found.get().chain() + ")",
                        found.get().confidence(graph.isExact(call)), found));
            }
        }
        return Optional.empty();
    }

    public Optional<LoopOperation> describe(MethodReferenceExpr reference, CallGraph graph, ProjectClasses classes) {
        String operation = reference.getParentNode()
                .filter(parent -> parent instanceof MethodCallExpr)
                .map(parent -> ((MethodCallExpr) parent).getNameAsString())
                .orElse("");
        List<MethodDeclaration> targets = MethodReferences.targets(reference, classes);
        if (Repositories.isRepositoryReference(reference) && graph.operations().effects().mayAccessDatabase(targets)) {
            return Optional.of(new LoopOperation(
                    "Обращение к репозиторию по ссылке '" + Nodes.text(reference) + "' в операции " + operation + "(...)",
                    Confidence.PROBABLE));
        }
        for (MethodDeclaration target : targets) {
            Optional<CallChains.Found> found = findOperation(graph, reference, target);
            if (found.isPresent()) {
                return Optional.of(new LoopOperation(
                        "Ссылка на метод '" + Nodes.text(reference) + "' в операции " + operation + "(...) обращается к"
                                + " репозиторию '" + found.get().operation() + "' (через вызов " + found.get().chain() + ")",
                        Confidence.PROBABLE, found));
            }
        }
        return Optional.empty();
    }

    public Optional<CallChains.Found> findOperation(CallGraph graph, Node site, MethodDeclaration target) {
        int depth = value(MAX_CALL_DEPTH);
        ForwardedBatches batches = new ForwardedBatches(graph, site, target, depth);
        return CallChains.operation(graph, target, depth, edge -> BatchQueries.covers(edge.site(), graph),
                node -> describeRepositoryCall(node, graph).filter(operation -> !batches.covers(node)
                        && !(node instanceof MethodCallExpr call && BatchQueries.covers(call, graph))),
                DatabaseIterations::excluded);
    }

    private Optional<String> describeRepositoryCall(Node node, CallGraph graph) {
        return node instanceof MethodCallExpr call
                && (graph.operations().repositoryAccess(call) || DatabaseIterations.repeatedSql(call, graph.operations()))
                ? Optional.of(describeCall(call))
                : Optional.empty();
    }

    private String operationName(MethodCallExpr call, CallGraph graph) {
        return graph.operations().executesSql(call) ? "Операция с БД" : "Обращение к репозиторию";
    }

    public String describeCall(MethodCallExpr call) {
        return call.getScope().map(receiver -> Nodes.text(receiver) + ".").orElse("") + call.getNameAsString();
    }
}
