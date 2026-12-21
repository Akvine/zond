package ru.akvine.zond.rules.performance;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.ClassOrInterfaceDeclaration;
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
import ru.akvine.zond.rules.support.Annotations;
import ru.akvine.zond.rules.support.CallChains;
import ru.akvine.zond.rules.support.CallGraph;
import ru.akvine.zond.rules.support.CodeContexts;
import ru.akvine.zond.rules.support.DatabasePartitions;
import ru.akvine.zond.rules.support.HttpCalls;
import ru.akvine.zond.rules.support.Lifecycle;
import ru.akvine.zond.rules.support.Loops;
import ru.akvine.zond.rules.support.MethodReferences;
import ru.akvine.zond.rules.support.Nodes;
import ru.akvine.zond.rules.support.ProjectClasses;

import java.util.ArrayList;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * HTTP-запрос на каждый элемент цикла: N+1 по сети. Сетевой вызов дороже запроса к БД, а внешний сервис
 * к тому же может ограничивать частоту запросов.
 */
@Component
public class HttpCallInLoopRule extends AbstractRule implements ProjectRule {
    private static final RuleParameter MAX_CALL_DEPTH = new RuleParameter(
            "max-call-depth", 3, "На сколько вызовов вглубь от цикла искать HTTP-вызов; 0 - не искать");

    // Асинхронный ответ WebClient: Flux.fromIterable(ids).flatMap(id -> webClient...bodyToMono(...)) отправляет
    // запросы одновременно, и это осознанный выбор. Синхронным его делает только block()
    private static final Set<String> ASYNC_RESULTS = Set.of("bodyToMono", "bodyToFlux", "exchangeToMono", "exchangeToFlux");
    private static final Set<String> BLOCKING_WAITS = Set.of("block", "blockFirst", "blockLast", "blockOptional");
    private static final Set<String> CONFIGURATION_ANNOTATIONS = Set.of(
            "Configuration", "EnableWebSecurity", "EnableAuthorizationServer", "EnableResourceServer");
    // Ответ придет в обработчик: client.execute(action, request, listener) в Elasticsearch, sendAsync, enqueue.
    // Цикл ответа не ждет - запросы уходят одновременно
    private static final Pattern LISTENER = Pattern.compile("listener", Pattern.CASE_INSENSITIVE);
    private static final Pattern ASYNC_METHOD = Pattern.compile(".*Async$|^enqueue$");

    @Override
    public List<RuleParameter> parameters() {
        return List.of(MAX_CALL_DEPTH);
    }

    @Override
    public String code() {
        return RuleCodes.HTTP_CALL_IN_LOOP_RULE_CODE;
    }

    @Override
    public String description() {
        return "Сканирует код и ищет HTTP-вызовы в цикле и в поэлементных операциях стримов (в лямбдах и по"
                + " ссылкам на методы), в том числе спрятанные в методах, которые вызываются из цикла";
    }

    @Override
    public List<Violation> checkProject(List<SourceFile> sourceFiles) {
        CallGraph graph = CallGraph.of(sourceFiles);
        Lifecycle lifecycle = Lifecycle.of(sourceFiles);
        ProjectClasses classes = ProjectClasses.of(sourceFiles);
        List<Violation> violations = new ArrayList<>();
        for (SourceFile sourceFile : sourceFiles) {
            // webClient.get().uri(...).retrieve() - один запрос, а не три
            Set<Node> requests = Collections.newSetFromMap(new IdentityHashMap<>());
            // ids.stream().map(priceClient::fetch): вызова в коде нет, но запрос уходит на каждый элемент
            for (MethodReferenceExpr reference : sourceFile.nodesOf(MethodReferenceExpr.class)) {
                Optional<MethodCallExpr> operation = MethodReferences.perElementOperation(reference);
                if (operation.isEmpty() || DatabasePartitions.consumesBatch(reference)
                        || CodeContexts.isInCatch(reference) || isConfigurationCode(operation.get())) {
                    continue;
                }
                describe(reference, graph, classes)
                        .filter(problem -> !lifecycle.isAtStartupOrShutdown(reference))
                        .filter(problem -> requests.add(Nodes.outerCall(reference)))
                        .ifPresent(problem -> violations.add(violation(sourceFile, reference, problem.text() + advice())
                                .withEvidence(problem.evidence(reference))
                                .withConfidence(problem.confidence())));
            }
            for (MethodCallExpr call : sourceFile.nodesOf(MethodCallExpr.class)) {
                // Цикл повторных попыток повторяет один запрос, catch выполняется только при сбое, а вызов,
                // после которого цикл кончается, уходит один раз
                if (!CodeContexts.isRepeatedOverData(call) || CodeContexts.isInCatch(call) || Loops.endsIteration(call)
                        || isAsyncResponse(call) || isConfigurationCode(call)) {
                    continue;
                }
                describe(call, graph, classes)
                        .filter(problem -> !NetworkLoopContext.batch(call) && !NetworkLoopContext.storedTask(call, graph))
                        .filter(problem -> !NetworkLoopContext.simulated(call, problem, graph))
                        .filter(problem -> !lifecycle.isAtStartupOrShutdown(call))
                        .filter(problem -> requests.add(Nodes.outerCall(call)))
                        .ifPresent(problem -> violations.add(violation(sourceFile, call, advice(call, problem))
                                .withEvidence(problem.evidence(call))
                                .withConfidence(problem.confidence())));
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
        return ErrorType.PERFORMANCE;
    }

    /**
     * @param confidence вызов стоит прямо в цикле - это видно в коде; путь через вызовы установлен точно, только
     *                   если каждый вызов в нем найден по типам
     */
    private static final Pattern URL_OPENING = Pattern.compile("\\.open(Stream|Connection)$");

    private static String advice(MethodCallExpr call, LoopOperation problem) {
        if (NetworkLoopContext.parallelTask(call)) {
            return problem.text() + ". Вызов находится в задаче, переданной исполнителю."
                    + " Проверьте лимиты параллелизма, длину очереди и ограничения внешнего сервиса.";
        }
        return problem.text() + advice();
    }

    private static String advice() {
        return ". Число запросов может расти с числом итераций."
                + " Проверьте возможность пакетной обработки, лимиты сервиса и число одновременных запросов.";
    }

    public Optional<LoopOperation> describe(MethodCallExpr call, CallGraph graph) {
        return describe(call, graph, null);
    }

    private Optional<LoopOperation> describe(MethodCallExpr call, CallGraph graph, ProjectClasses classes) {
        Optional<String> direct = describeBlocking(call, graph);
        if (direct.isPresent()) {
            return Optional.of(new LoopOperation("Сетевой вызов '" + direct.get() + "' в цикле", certainty(direct.get())));
        }

        // enrich(order) в цикле, а запрос к внешнему сервису - внутри enrich или еще глубже
        for (MethodDeclaration target : graph.targetsOf(call)) {
            Optional<CallChains.Found> found = CallChains.operation(
                    graph, target, value(MAX_CALL_DEPTH), edge -> false, node -> describeBlocking(node, graph)
                            .filter(operation -> !NetworkLoopContext.mockedTransport(call, target, node)),
                    classes == null ? node -> false : FreshArgumentGuards.excluded(call, target, classes));
            if (found.isPresent()) {
                return Optional.of(new LoopOperation(
                        "Вызов '" + call.getNameAsString() + "(...)' в цикле может сделать сетевой вызов '"
                                + found.get().operation() + "' (через вызов " + found.get().chain() + ")",
                        found.get().conditional() || isLocalOrRemote(found.get().operation())
                                ? Confidence.PROBABLE
                                : found.get().confidence(graph.isExact(call)), found));
            }
        }
        return Optional.empty();
    }

    public Optional<LoopOperation> describe(MethodReferenceExpr reference, CallGraph graph, ProjectClasses classes) {
        String operation = reference.getParentNode()
                .filter(parent -> parent instanceof MethodCallExpr)
                .map(parent -> ((MethodCallExpr) parent).getNameAsString())
                .orElse("");
        Optional<String> direct = HttpCalls.describeReference(reference, classes);
        if (direct.isPresent()) {
            return Optional.of(new LoopOperation(
                    "Сетевой вызов по ссылке '" + direct.get() + "' в операции " + operation + "(...)", Confidence.PROBABLE));
        }
        for (MethodDeclaration target : MethodReferences.targets(reference, classes)) {
            Optional<CallChains.Found> found = CallChains.operation(
                    graph, target, value(MAX_CALL_DEPTH), edge -> false, node -> describeBlocking(node, graph),
                    node -> false);
            if (found.isPresent()) {
                return Optional.of(new LoopOperation(
                        "Ссылка на метод '" + Nodes.text(reference) + "' в операции " + operation + "(...) может сделать сетевой вызов '"
                                + found.get().operation() + "' (через вызов " + found.get().chain() + ")",
                        Confidence.PROBABLE, found));
            }
        }
        return Optional.empty();
    }

    private Confidence certainty(String operation) {
        return isLocalOrRemote(operation) ? Confidence.PROBABLE : Confidence.CONFIRMED;
    }

    // url.openStream() и url.openConnection(): адрес может вести и к файлу, и к ресурсу из jar - тогда это
    // чтение с диска, а не обращение по сети
    private boolean isLocalOrRemote(String operation) {
        return URL_OPENING.matcher(operation).find();
    }

    private static Optional<String> describeBlocking(Node node, CallGraph graph) {
        return node instanceof MethodCallExpr call && isAnsweredByListener(call) ? Optional.empty() : graph.operations().network(node);
    }

    // projectClient.admin().indices().rolloverIndex(request, listener): обработчик стоит в любом звене цепочки
    private static boolean isAnsweredByListener(MethodCallExpr call) {
        Node current = call;
        while (current instanceof MethodCallExpr step) {
            if (ASYNC_METHOD.matcher(step.getNameAsString()).matches()
                    || step.getArguments().stream().anyMatch(argument -> LISTENER.matcher(argument.toString()).find())) {
                return true;
            }
            current = step.getParentNode().filter(parent -> parent instanceof MethodCallExpr).orElse(null);
        }
        return false;
    }

    // Класс настроек выполняется при запуске: clients.inMemory().withClient(id).additionalInformation(...) -
    // построитель настроек, а не запрос. Лямбды в нем (например, тело @Bean-задачи) выполнятся позже
    private boolean isConfigurationCode(MethodCallExpr call) {
        return call.findAncestor(ClassOrInterfaceDeclaration.class)
                .filter(type -> Annotations.hasAny(type, CONFIGURATION_ANNOTATIONS))
                .isPresent()
                && Nodes.enclosingCallable(call).filter(callable -> !Nodes.isInNestedScope(call, callable)).isPresent();
    }

    // Цепочка WebClient, которая возвращает Mono или Flux и не ждет ответа на месте
    private boolean isAsyncResponse(MethodCallExpr call) {
        boolean async = false;
        Node current = call;
        while (current instanceof MethodCallExpr step) {
            if (BLOCKING_WAITS.contains(step.getNameAsString())) {
                return false;
            }
            async |= ASYNC_RESULTS.contains(step.getNameAsString());
            current = step.getParentNode().filter(parent -> parent instanceof MethodCallExpr).orElse(null);
        }
        return async;
    }
}
