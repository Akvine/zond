package ru.akvine.zond.rules.logical;

import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.stmt.ThrowStmt;
import com.github.javaparser.ast.stmt.TryStmt;
import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.Confidence;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.rules.EnterpriseRule;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.support.CallGraph;
import ru.akvine.zond.rules.support.CodeContexts;
import ru.akvine.zond.rules.support.Nodes;
import ru.akvine.zond.rules.support.Review;
import ru.akvine.zond.rules.support.TransactionalAnnotations;
import ru.akvine.zond.rules.support.TransactionFacts;
import ru.akvine.zond.rules.support.TransactionScopes;

import java.util.Set;

import static ru.akvine.zond.rules.support.Evidence.*;

@Component
public class UnexpectedRollbackOnlyRule extends EnterpriseRule {
    private static final Set<String> ROLLBACK =
            Set.of("RuntimeException", "Exception", "Throwable", "DataAccessException");

    public UnexpectedRollbackOnlyRule() {
        super(RuleCodes.UNEXPECTED_ROLLBACK_ONLY_RULE_CODE,
                "Перехвачено исключение участника общей транзакции с риском UnexpectedRollbackException",
                ErrorLevel.CRITICAL, ErrorType.LOGICAL, Confidence.PROBABLE);
    }

    @Override
    protected void inspect(Review scan) {
        scan.methods()
                .filter(TransactionScopes::isTransactional)
                .forEach(
                        m -> {
                            for (CallGraph.Call edge : scan.graph().callsFrom(m)) {
                                MethodDeclaration inner = edge.target();
                                if (!TransactionScopes.throughProxy(edge.site(), inner)
                                        || TransactionScopes.isAsync(inner)
                                        || CodeContexts.isDeferred(edge.site())
                                        || !TransactionFacts.manager(m)
                                                .equals(TransactionFacts.manager(inner))
                                        || TransactionalAnnotations.transactionOf(inner)
                                                .filter(
                                                        a ->
                                                                TransactionalAnnotations
                                                                                .findOwnBehaviorPropagation(
                                                                                        a)
                                                                                .isEmpty()
                                                                        && member(
                                                                                        a,
                                                                                        "noRollbackFor")
                                                                                .isEmpty()
                                                                        && member(
                                                                                        a,
                                                                                        "noRollbackForClassName")
                                                                                .isEmpty())
                                                .isEmpty()) {
                                    continue;
                                }
                                edge
                                        .site()
                                        .findAncestor(TryStmt.class)
                                        .filter(t -> Nodes.isInside(edge.site(), t.getTryBlock()))
                                        .stream()
                                        .flatMap(t -> t.getCatchClauses().stream())
                                        .filter(
                                                c ->
                                                        ROLLBACK.contains(
                                                                c.getParameter().getTypeAsString()))
                                        .filter(
                                                c ->
                                                        c.findFirst(ThrowStmt.class).isEmpty()
                                                                && inside(c)
                                                                        .noneMatch(
                                                                                v ->
                                                                                        named(
                                                                                                v,
                                                                                                "setRollbackOnly")))
                                        .forEach(
                                                c ->
                                                        scan.report(
                                                                c,
                                                                inner.getNameAsString()
                                                                        + " участвует в общей транзакции. Проверьте путь отката"));
                            }
                        });
    }
}
