package ru.akvine.zond.rules.logical;

import com.github.javaparser.ast.expr.LambdaExpr;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.stmt.ContinueStmt;
import com.github.javaparser.ast.stmt.ThrowStmt;
import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.Confidence;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.rules.EnterpriseRule;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.support.CodeContexts;
import ru.akvine.zond.rules.support.Evidence;
import ru.akvine.zond.rules.support.Nodes;
import ru.akvine.zond.rules.support.Review;
import ru.akvine.zond.rules.support.TransactionScopes;

import static ru.akvine.zond.rules.support.Evidence.*;

@Component
public class RetryInsideFailedTransactionRule extends EnterpriseRule {
    public RetryInsideFailedTransactionRule() {
        super(RuleCodes.RETRY_INSIDE_FAILED_TRANSACTION_RULE_CODE,
                "Повтор операции использует транзакцию после отметки rollback-only",
                ErrorLevel.CRITICAL, ErrorType.LOGICAL, Confidence.PROBABLE);
    }

    @Override
    protected void inspect(Review scan) {
        scan.methods()
                .filter(TransactionScopes::isTransactional)
                .forEach(
                        m ->
                                inside(m)
                                        .filter(c -> named(c, "setRollbackOnly"))
                                        .forEach(
                                                mark -> {
                                                    if (CodeContexts.isDeferred(mark)
                                                            || TransactionScopes.enclosingCallback(
                                                                            mark)
                                                                    .isPresent()) {
                                                        return;
                                                    }
                                                    boolean retry =
                                                            mark.findAncestor(
                                                                            MethodCallExpr.class,
                                                                            c ->
                                                                                    named(
                                                                                                    c,
                                                                                                    "execute")
                                                                                            && receiverType(
                                                                                                            c)
                                                                                                    .equals(
                                                                                                            "RetryTemplate"))
                                                                    .isPresent();
                                                    boolean loop =
                                                            Nodes.enclosingLoop(mark)
                                                                    .filter(
                                                                            l ->
                                                                                    inside(l)
                                                                                                    .anyMatch(
                                                                                                            Evidence
                                                                                                                    ::writes)
                                                                                            && l.findFirst(
                                                                                                            ContinueStmt
                                                                                                                    .class,
                                                                                                            s ->
                                                                                                                    before(
                                                                                                                            mark,
                                                                                                                            s))
                                                                                                    .isPresent())
                                                                    .isPresent();
                                                    if (retry
                                                                    && mark.findAncestor(
                                                                                    LambdaExpr
                                                                                            .class)
                                                                            .filter(
                                                                                    l ->
                                                                                            l.findFirst(
                                                                                                            ThrowStmt
                                                                                                                    .class,
                                                                                                            t ->
                                                                                                                    before(
                                                                                                                            mark,
                                                                                                                            t))
                                                                                                    .isPresent())
                                                                            .isPresent()
                                                            || loop) {
                                                        scan.report(
                                                                mark,
                                                                "Начинайте отдельную транзакцию внутри каждой попытки");
                                                    }
                                                }));
    }
}
