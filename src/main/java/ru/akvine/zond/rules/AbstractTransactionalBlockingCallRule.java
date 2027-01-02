package ru.akvine.zond.rules;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.expr.MethodCallExpr;
import ru.akvine.zond.enums.Confidence;
import ru.akvine.zond.models.RuleParameter;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.models.FindingEvidence;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.support.CallChains;
import ru.akvine.zond.rules.support.CallGraph;
import ru.akvine.zond.rules.support.CodeContexts;
import ru.akvine.zond.rules.support.ExecutionSources;
import ru.akvine.zond.rules.support.Nodes;
import ru.akvine.zond.rules.support.TestClasses;
import ru.akvine.zond.rules.support.TransactionCallbacks;
import ru.akvine.zond.rules.support.TransactionScopes;
import ru.akvine.zond.rules.support.OperationIndex;
import ru.akvine.zond.rules.support.OperationReachability;
import ru.akvine.zond.rules.support.SpringContexts;
import ru.akvine.zond.rules.support.SpringContexts.Scope;

import java.util.ArrayList;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Optional;
import java.util.Set;

/**
 * Медленная внешняя операция внутри транзакции: пока она идет, транзакция держит соединение с БД.
 * Операция ищется и в самом транзакционном методе, и в методах, которые он вызывает.
 */
public abstract class AbstractTransactionalBlockingCallRule extends AbstractRule implements ProjectRule {
    private static final RuleParameter MAX_CALL_DEPTH = new RuleParameter(
            "max-call-depth", 3, "На сколько вызовов вглубь от транзакционного метода искать операцию; 0 - не искать");

    /**
     * @return описание операции (например, restTemplate.postForObject), если узел - блокирующий вызов
     */
    protected abstract Optional<String> describeBlockingCall(Node node, Node entry, CallGraph graph);

    protected OperationReachability paths(Node entry) {
        return new OperationReachability(entry);
    }

    /**
     * @return текст нарушения для операции, найденной в транзакционном методе
     */
    protected abstract String message(String location, String call);

    /**
     * @return true, если этот транзакционный метод нужно проверять; по умолчанию проверяются все
     */
    protected boolean applies(MethodDeclaration method) {
        return true;
    }

    @Override
    public List<RuleParameter> parameters() {
        return List.of(MAX_CALL_DEPTH);
    }

    @Override
    public List<Violation> checkProject(List<SourceFile> sourceFiles) {
        CallGraph graph = CallGraph.of(sourceFiles);
        List<Violation> violations = new ArrayList<>();
        for (SpringContexts.Candidate candidate : graph.contexts().transactionalMethods(sourceFiles)) {
            if (applies(candidate.method())) {
                check(candidate.file(), candidate.method(), graph, candidate.context(), violations);
            }
        }
        return violations;
    }

    private void check(SourceFile sourceFile, MethodDeclaration method, CallGraph graph,
                       SpringContexts.Context context, List<Violation> violations) {
        Set<Node> reported = Collections.newSetFromMap(new IdentityHashMap<>());
        OperationIndex operations = graph.operations();
        for (Node node : operations.sitesOf(method)) {
            TransactionCallbacks.Binding binding = context.templates().hasCallbacks()
                    && node instanceof MethodCallExpr invocation ? graph.templateCallbacks().at(invocation).orElse(null) : null;
            if (binding != null && (binding.leavesTransaction()
                    || graph.contexts().of(binding.target()).entry().established() && applies(binding.target()))) {
                continue;
            }
            Scope scope = context.at(binding == null ? node : binding.reference());
            if (scope == Scope.NONE || operations.simulated(node)) {
                continue;
            }
            Optional<String> call = describeBlockingCall(node, node, graph);
            if (call.isPresent() && reported.add(Nodes.outerCall(node))) {
                violations.add(finding(sourceFile, method, node, scope, call.get(), null)
                        .withEvidence(FindingEvidence.at(node, FindingEvidence.Kind.INDIVIDUAL, List.of())));
            } else if (node instanceof MethodCallExpr invocation && call.isEmpty()) {
                CallChains.callbackOperation(graph, invocation, value(MAX_CALL_DEPTH), edge -> skip(edge, graph),
                                site -> operations.simulated(site) ? Optional.empty()
                                        : describeBlockingCall(site, invocation, graph), this::paths)
                        .filter(found -> reported.add(Nodes.outerCall(invocation)))
                        .ifPresent(found -> violations.add(finding(sourceFile, method, node, scope,
                                found.operation() + " (обработчик из " + found.chain() + ")", Confidence.PROBABLE)
                                .withEvidence(found.evidence(node))));
            }
        }

        for (CallGraph.Call call : graph.callsFrom(method)) {
            Scope scope = context.at(call.site());
            if (scope == Scope.NONE || call.target() == method || skip(call, graph)) {
                continue;
            }
            CallChains.operationFrom(graph, paths(call.site()), call.target(), value(MAX_CALL_DEPTH),
                            edge -> skip(edge, graph),
                            node -> operations.simulated(node) ? Optional.empty() : describeBlockingCall(node, call.site(), graph),
                            CodeContexts::isDeferred)
                    .filter(found -> reported.add(Nodes.outerCall(call.site())))
                    .ifPresent(found -> violations.add(finding(sourceFile, method, call.site(), scope,
                            found.operation() + " (через вызов " + found.chain() + ")",
                            found.confidence(graph.isExact(call.site()))).withEvidence(found.evidence(call.site()))));
        }
    }

    protected Optional<String> testCoordination(Node site, String operation) {
        return Optional.empty();
    }

    private Violation finding(SourceFile file, MethodDeclaration method, Node site, Scope scope,
                              String operation, Confidence confidence) {
        if (ExecutionSources.test(file) && TestClasses.isTestMethod(method)) {
            Optional<String> coordination = testCoordination(site, operation);
            if (coordination.isPresent()) {
                return violation(file, site, coordination.get()).withConfidence(Confidence.SUSPICION);
            }
        }
        return violation(file, site, describe(scope, method, operation))
                .withConfidence(scope.conditional() ? Confidence.SUSPICION : confidence);
    }

    private String describe(Scope scope, MethodDeclaration method, String operation) {
        String name = "'" + method.getNameAsString() + "'";
        String location = switch (scope) {
            case CALLBACK, CALLBACK_SUPPORTS, POSSIBLE_CALLBACK -> "транзакционного обратного вызова в методе " + name;
            case MANUAL, POSSIBLE_MANUAL -> "ручной транзакции в методе " + name;
            case TEST -> "тестовой транзакции в методе " + name;
            default -> "@Transactional-метода " + name;
        };
        String condition = switch (scope) {
            case SUPPORTS, CALLBACK_SUPPORTS -> "Только при активной транзакции вызывающего кода (SUPPORTS). ";
            case POSSIBLE_CALLBACK -> "Если выбранный режим TransactionTemplate выполняет код в транзакции. ";
            case POSSIBLE_MANUAL -> "Если транзакция на этом пути ещё открыта. ";
            default -> "";
        };
        return condition + message(location, operation);
    }

    private boolean skip(CallGraph.Call call, CallGraph graph) {
        return TransactionScopes.leavesTransaction(call.site(), call.target())
                || graph.contexts().of(call.target()).entry().established() && applies(call.target());
    }
}
