package ru.akvine.zond.rules;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.MethodDeclaration;
import ru.akvine.zond.models.RuleParameter;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.models.FindingEvidence;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.support.CallChains;
import ru.akvine.zond.rules.support.CallGraph;
import ru.akvine.zond.rules.support.CodeContexts;
import ru.akvine.zond.rules.support.Nodes;
import ru.akvine.zond.rules.support.TransactionScopes;
import ru.akvine.zond.rules.support.TransactionalAnnotations;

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
    protected abstract Optional<String> describeBlockingCall(Node node);

    /**
     * @return текст нарушения для операции, найденной в транзакционном методе
     */
    protected abstract String message(String method, String call);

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
        for (SourceFile sourceFile : sourceFiles) {
            for (MethodDeclaration method : sourceFile.nodesOf(MethodDeclaration.class)) {
                if (isTransactional(method) && applies(method)) {
                    check(sourceFile, method, graph, violations);
                }
            }
        }
        return violations;
    }

    private void check(SourceFile sourceFile, MethodDeclaration method, CallGraph graph, List<Violation> violations) {
        // webClient.get().uri(...).retrieve() - одна операция, а не три
        Set<Node> reported = Collections.newSetFromMap(new IdentityHashMap<>());
        for (Node node : method.getBody().get().findAll(Node.class)) {
            Optional<String> call = describeBlockingCall(node);
            if (call.isPresent() && Nodes.enclosingCallable(node).orElse(null) == method
                    && !CodeContexts.isDeferred(node) && reported.add(Nodes.outerCall(node))) {
                violations.add(violation(sourceFile, node, message(method.getNameAsString(), call.get()))
                        .withEvidence(FindingEvidence.at(node, FindingEvidence.Kind.INDIVIDUAL, List.of())));
            }
        }

        // Операция спрятана в вызванном методе: транзакция при этом та же. Сообщаем о вызове, который к ней ведет
        for (CallGraph.Call call : graph.callsFrom(method)) {
            if (call.target() == method) {
                continue;
            }
            CallChains.findFrom(graph, call, value(MAX_CALL_DEPTH), this::runsOutsideTransaction,
                            this::describeBlockingCall, CodeContexts::isDeferred)
                    .filter(found -> reported.add(Nodes.outerCall(call.site())))
                    .ifPresent(found -> violations.add(violation(sourceFile, call.site(), message(
                            method.getNameAsString(),
                            found.operation() + " (через вызов " + found.chain() + ")"))
                            .withEvidence(found.evidence(call.site()))
                            .withConfidence(found.confidence(graph.isExact(call.site())))));
        }
    }

    // На приватных методах @Transactional не работает в принципе, это ловит отдельное правило
    private boolean isTransactional(MethodDeclaration method) {
        return method.getBody().isPresent() && TransactionalAnnotations.transactionOf(method).isPresent();
    }

    // @Async-метод выполняется в другом потоке, вне транзакции вызывающего; о транзакционном методе
    // правило сообщит отдельно, когда дойдет до него самого
    private boolean runsOutsideTransaction(CallGraph.Call call) {
        return TransactionScopes.leavesTransaction(call.site(), call.target())
                || isTransactional(call.target()) && applies(call.target());
    }
}
