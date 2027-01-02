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
import ru.akvine.zond.rules.support.CallbackLoops;
import ru.akvine.zond.rules.support.CodeContexts;
import ru.akvine.zond.rules.support.HttpCalls;
import ru.akvine.zond.rules.support.Lifecycle;
import ru.akvine.zond.rules.support.Loops;
import ru.akvine.zond.rules.support.OperationReachability;
import ru.akvine.zond.rules.support.MethodReferences;
import ru.akvine.zond.rules.support.Nodes;
import ru.akvine.zond.rules.support.ProjectClasses;

import java.util.ArrayList;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.function.Predicate;
import java.util.regex.Pattern;

/**
 * HTTP-запрос на каждый элемент цикла: N+1 по сети. Сетевой вызов дороже запроса к БД, а внешний сервис
 * к тому же может ограничивать частоту запросов.
 */
@Component
public class HttpCallInLoopRule extends AbstractRule implements ProjectRule {
    private final int targetJava;

    public HttpCallInLoopRule() {
        this(0);
    }

    @org.springframework.beans.factory.annotation.Autowired
    public HttpCallInLoopRule(@org.springframework.beans.factory.annotation.Value("${zond.scan.target-java:0}") int targetJava) {
        this.targetJava = targetJava;
    }

    private static final RuleParameter MAX_CALL_DEPTH = new RuleParameter(
            "max-call-depth", 3, "На сколько вызовов вглубь от цикла искать HTTP-вызов; 0 - не искать");

    private static final Set<String> CONFIGURATION_ANNOTATIONS = Set.of(
            "Configuration", "EnableWebSecurity", "EnableAuthorizationServer", "EnableResourceServer");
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
        CallbackLoops callbacks = new CallbackLoops(targetJava);
        ReturnedNetworkCalls returned = new ReturnedNetworkCalls(graph, callbacks, targetJava);
        ProjectClasses classes = ProjectClasses.of(sourceFiles);
        List<Violation> violations = new ArrayList<>();
        for (SourceFile sourceFile : sourceFiles) {
            // webClient.get().uri(...).retrieve() - один запрос, а не три
            Set<Node> requests = Collections.newSetFromMap(new IdentityHashMap<>());
            // ids.stream().map(priceClient::fetch): вызова в коде нет, но запрос уходит на каждый элемент
            for (MethodReferenceExpr reference : sourceFile.nodesOf(MethodReferenceExpr.class)) {
                Optional<MethodCallExpr> operation = callbacks.operation(reference);
                if (operation.isEmpty() || CodeContexts.isInCatch(reference) || isConfigurationCode(operation.get())) {
                    continue;
                }
                describe(reference, graph, classes)
                        .filter(problem -> callbacks.mayRepeat(reference))
                        .filter(problem -> !lifecycle.isAtStartupOrShutdown(reference))
                        .filter(problem -> requests.add(Nodes.outerCall(reference)))
                        .ifPresent(problem -> violations.add(violation(sourceFile, reference, problem.text() + callbacks.advice(reference, advice()))
                                .withEvidence(problem.evidence(reference))
                                .withConfidence(callbacks.confidence(reference, problem.confidence()))));
            }
            for (MethodCallExpr call : sourceFile.nodesOf(MethodCallExpr.class)) {
                // Цикл повторных попыток повторяет один запрос, catch выполняется только при сбое, а вызов,
                // после которого цикл кончается, уходит один раз
                if ((!returned.repeated(call) && !callbacks.overData(call, CodeContexts::isRepeatedOverData))
                        || CodeContexts.isInCatch(call)
                        || Loops.endsIteration(call)
                        || isConfigurationCode(call)) {
                    continue;
                }
                describe(call, graph, classes)
                        .or(() -> returned.describe(call, value(MAX_CALL_DEPTH)))
                        .filter(problem -> callbacks.mayRepeat(call))
                        .filter(problem -> !NetworkLoopContext.storedTask(call, graph))
                        .filter(problem -> !NetworkLoopContext.simulated(call, problem, graph))
                        .filter(problem -> !lifecycle.isAtStartupOrShutdown(call))
                        .filter(problem -> requests.add(Nodes.outerCall(call)))
                        .ifPresent(problem -> violations.add(violation(sourceFile, call, advice(call, problem, callbacks))
                                .withEvidence(problem.evidence(call))
                                .withConfidence(callbacks.confidence(call, problem.confidence()))));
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

    public static String advice(MethodCallExpr call, LoopOperation problem, CallbackLoops callbacks) {
        if (problem.chain().filter(CallChains.Found::unboundInitializer).isPresent()) {
            return problem.text() + ". Для повторных сетевых запросов требуется повторная инициализация бина."
                    + " Проверьте, какой бин получает вызывающий код и какова его область видимости.";
        }
        if (problem.chain().filter(CallChains.Found::uncertainResource).isPresent()) {
            return problem.text() + ". Адрес Spring Resource не определён."
                    + " Проверьте, поступает ли в цикл удалённый ресурс или локальный файл.";
        }
        if (problem.confidence() == Confidence.SUSPICION) {
            return problem.text() + ". За запрос передаётся целая группа записей."
                    + " Проверьте, как растёт число групп и сколько записей обычно приходится на один ключ.";
        }
        if (call != null && NetworkLoopContext.parallelTask(call)) {
            return problem.text() + ". Вызов находится в задаче, переданной исполнителю."
                    + " Проверьте лимиты параллелизма, длину очереди и ограничения внешнего сервиса.";
        }
        return problem.text() + callbacks.advice(call, advice());
    }

    private static String advice() {
        return ". Число запросов может расти с числом итераций."
                + " Проверьте возможность пакетной обработки, лимиты сервиса и число одновременных запросов.";
    }

    public Optional<LoopOperation> describe(MethodCallExpr call, CallGraph graph) {
        return describe(call, graph, null);
    }

    public Optional<LoopOperation> describe(MethodCallExpr call, CallGraph graph, ProjectClasses classes) {
        SpringTestTransport binding = SpringTestTransport.of(call);
        if (binding == SpringTestTransport.IN_PROCESS || binding == SpringTestTransport.PREPARATION) {
            return Optional.empty();
        }
        if (binding == SpringTestTransport.SERVER && !graph.operations().simulated(call)) {
            return direct(call, graph, "Вызов exchange() в цикле обращается к серверу через тестовый HTTP-клиент",
                    Confidence.PROBABLE);
        }
        Optional<String> direct = describeBlocking(call, graph);
        if (direct.isPresent()) {
            return direct(call, graph, "Сетевой вызов '" + direct.get() + "' в цикле", certainty(direct.get()));
        }
        List<MethodDeclaration> targets = graph.repeatedTargets(call);
        if (targets.isEmpty()) {
            return Optional.empty();
        }
        return delegated(call, graph, targets, classes,
                "Вызов '" + call.getNameAsString() + "(...)' в цикле");
    }

    public Optional<LoopOperation> describe(MethodReferenceExpr reference, CallGraph graph, ProjectClasses classes) {
        String operation = reference.getParentNode().filter(MethodCallExpr.class::isInstance)
                .map(MethodCallExpr.class::cast).map(MethodCallExpr::getNameAsString).orElse("обработки данных");
        Optional<String> direct = HttpCalls.describeReference(reference, classes);
        if (direct.isPresent()) {
            return direct(reference, graph, "Сетевой вызов по ссылке '" + direct.get()
                    + "' в операции " + operation + "(...)", Confidence.PROBABLE);
        }
        List<MethodDeclaration> targets = MethodReferences.targets(reference, classes);
        if (targets.isEmpty()) {
            return Optional.empty();
        }
        return delegated(reference, graph, targets, classes,
                "Ссылка на метод '" + Nodes.referenceLabel(reference) + "' в операции " + operation + "(...)");
    }

    public static Optional<LoopOperation> direct(Node site, CallGraph graph, String text, Confidence confidence) {
        return switch (NetworkBatches.direct(site, graph)) {
            case PARTITION -> Optional.empty();
            case GROUP -> Optional.of(new LoopOperation(text, Confidence.SUSPICION));
            case INDIVIDUAL -> Optional.of(new LoopOperation(text, confidence));
        };
    }

    public Optional<LoopOperation> delegated(Node site, CallGraph graph, List<MethodDeclaration> targets,
                                              ProjectClasses classes, String text) {
        LoopOperation grouped = null;
        for (MethodDeclaration target : targets) {
            int depth = value(MAX_CALL_DEPTH);
            NetworkBatches batches = new NetworkBatches(graph, site, target, depth);
            Predicate<Node> outside = ReturnedNetworkCalls.excludeBody(target, site,
                    site instanceof MethodCallExpr call && classes != null
                            ? FreshArgumentGuards.excluded(call, target, classes) : node -> false);
            Set<Node> groups = Collections.newSetFromMap(new IdentityHashMap<>());
            Optional<CallChains.Found> individual = CallChains.operationFrom(graph,
                        OperationReachability.network(site),
                        target, depth, edge -> false,
                    node -> describeBlocking(node, graph, site)
                            .filter(operation -> !(site instanceof MethodCallExpr call)
                                    || !NetworkLoopContext.mockedTransport(call, target, node))
                            .filter(operation -> switch (batches.classify(node)) {
                                case INDIVIDUAL -> true;
                                case PARTITION -> false;
                                case GROUP -> {
                                    groups.add(node);
                                    yield false;
                                }
                            }), outside);
            if (individual.isPresent()) {
                CallChains.Found path = individual.get();
                Confidence confidence = site instanceof MethodCallExpr call && !path.conditional()
                        && !isLocalOrRemote(path.operation()) ? path.confidence(graph.isExact(call)) : Confidence.PROBABLE;
                return Optional.of(describePath(text, path, path.unboundInitializer() || path.uncertainResource()
                        ? Confidence.SUSPICION : confidence));
            }
            // Не даём целой группе скрыть соседний запрос к единственной записи в другом обработчике.
            if (grouped == null && !groups.isEmpty()) {
                grouped = CallChains.operationFrom(graph,
                        OperationReachability.network(site),
                        target, depth, edge -> false,
                                node -> groups.contains(node) ? describeBlocking(node, graph, site) : Optional.empty(), outside)
                        .map(path -> describePath(text, path, Confidence.SUSPICION)).orElse(null);
            }
        }
        return Optional.ofNullable(grouped);
    }

    public static LoopOperation describePath(String text, CallChains.Found path, Confidence confidence) {
        return new LoopOperation(text + " может сделать сетевой вызов '" + path.operation()
                + "' (через вызов " + path.chain() + ")", confidence, Optional.of(path));
    }

    private Confidence certainty(String operation) {
        return isLocalOrRemote(operation) ? Confidence.PROBABLE : Confidence.CONFIRMED;
    }

    // url.openStream() и url.openConnection(): адрес может вести и к файлу, и к ресурсу из jar - тогда это
    // чтение с диска, а не обращение по сети
    private boolean isLocalOrRemote(String operation) {
        return URL_OPENING.matcher(operation).find();
    }

    public static Optional<String> describeBlocking(Node node, CallGraph graph) {
        return describeBlocking(node, graph, node);
    }

    public static Optional<String> describeBlocking(Node node, CallGraph graph, Node site) {
        return NetworkResponse.describe(node, graph, site);
    }

    // Класс настроек выполняется при запуске: clients.inMemory().withClient(id).additionalInformation(...) -
    // построитель настроек, а не запрос. Лямбды в нем (например, тело @Bean-задачи) выполнятся позже
    private boolean isConfigurationCode(MethodCallExpr call) {
        return call.findAncestor(ClassOrInterfaceDeclaration.class)
                .filter(type -> Annotations.hasAny(type, CONFIGURATION_ANNOTATIONS))
                .isPresent()
                && Nodes.enclosingCallable(call).filter(callable -> !Nodes.isInNestedScope(call, callable)).isPresent();
    }
}
