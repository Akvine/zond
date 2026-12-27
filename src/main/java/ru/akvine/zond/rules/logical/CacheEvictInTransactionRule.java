package ru.akvine.zond.rules.logical;

import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.expr.AnnotationExpr;
import com.github.javaparser.ast.expr.MethodCallExpr;
import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.Confidence;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.models.ScanContext;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.EnterpriseRule;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.support.CallGraph;
import ru.akvine.zond.rules.support.CodeContexts;
import ru.akvine.zond.rules.support.Review;
import ru.akvine.zond.rules.support.TransactionFacts;
import ru.akvine.zond.rules.support.TransactionScopes;
import ru.akvine.zond.rules.support.TransactionalAnnotations;
import ru.akvine.zond.rules.support.cache.CacheOperations;
import ru.akvine.zond.rules.support.cache.CacheOperations.Operation;

import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Set;

@Component
public class CacheEvictInTransactionRule extends EnterpriseRule {
    private static final int CALL_DEPTH = 6;

    public CacheEvictInTransactionRule() {
        super(RuleCodes.CACHE_EVICT_IN_TRANSACTION_RULE_CODE,
                "Изменение кеша может произойти до коммита транзакции",
                ErrorLevel.MAJOR, ErrorType.LOGICAL, Confidence.PROBABLE);
    }

    public List<Violation> checkProject(List<SourceFile> sources) {
        if (sources.isEmpty()) {
            return List.of();
        }
        return checkContext(new ScanContext(sources.getFirst().path(), sources, List.of(), List.of()));
    }

    @Override
    public void inspect(Review scan) {
        Set<MethodDeclaration> reported = Collections.newSetFromMap(new IdentityHashMap<>());
        for (Operation op : CacheOperations.of(scan).all()) {
            if (op.kind().equals(CacheOperations.READ) || !op.active() || op.customResolver()
                    || op.manager().ambiguous() || op.manager().deferred() && !op.early()) {
                continue;
            }
            MethodDeclaration method = op.method();
            if (!reported.add(method)) {
                continue;
            }
            AnnotationExpr tx = TransactionalAnnotations.transactionOf(method).orElse(null);
            if (tx != null && writing(tx)) {
                scan.report(method, message(op, "в методе '" + method.getNameAsString() + "'"));
            } else if (!TransactionScopes.isAsync(method) && !TransactionFacts.afterCommit(method)
                    && !TransactionFacts.requiresNew(method)
                    && TransactionalAnnotations.findEffective(method)
                            .filter(TransactionalAnnotations::excludesTransaction).isEmpty()) {
                inspectCallers(scan, op);
            }
        }
    }

    private void inspectCallers(Review scan, Operation op) {
        for (CallGraph.Call call : scan.graph().callsTo(op.method())) {
            if (!TransactionScopes.throughProxy(call.site(), op.method())) {
                continue;
            }
            Set<MethodDeclaration> path = Collections.newSetFromMap(new IdentityHashMap<>());
            if (writingCaller(scan.graph(), call, path, CALL_DEPTH)) {
                scan.report(call.site(), message(op, "при вызове '" + op.method().getNameAsString()
                        + "' из '" + call.caller().getNameAsString() + "'"));
            }
        }
    }

    private boolean writingCaller(CallGraph graph, CallGraph.Call call, Set<MethodDeclaration> path, int remaining) {
        MethodDeclaration method = call.caller();
        MethodCallExpr site = call.site();
        if (remaining <= 0 || !path.add(method)) {
            return false;
        }
        if (TransactionScopes.enclosingCallback(site).isPresent()) {
            return graph.contexts().of(method).at(site).established();
        }
        if (CodeContexts.isDeferred(site) || TransactionFacts.afterCommit(method)) {
            return false;
        }
        AnnotationExpr tx = TransactionalAnnotations.findEffective(method).orElse(null);
        if (tx != null && !method.isPrivate() && !method.isStatic()
                && !TransactionalAnnotations.supportsOnly(tx)) {
            return !TransactionalAnnotations.excludesTransaction(tx) && writing(tx);
        }
        if (TransactionScopes.isAsync(method)) {
            return false;
        }
        for (CallGraph.Call parent : graph.callsTo(method)) {
            if (writingCaller(graph, parent, path, remaining - 1)) {
                return true;
            }
        }
        return false;
    }

    private boolean writing(AnnotationExpr transaction) {
        return !TransactionalAnnotations.isReadOnly(transaction) && !TransactionalAnnotations.supportsOnly(transaction);
    }

    private String message(Operation op, String location) {
        String timing = op.early()
                ? "beforeInvocation=true запрашивает немедленную очистку, даже у транзакционного кеша"
                : "завершение метода ещё не гарантирует коммит внешней транзакции";
        return "@" + op.kind() + " " + location + ". " + timing
                + ". Проверьте порядок аспектов либо перенесите изменение кеша в AFTER_COMMIT.";
    }
}
