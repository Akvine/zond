package ru.akvine.zond.rules.logical;

import com.github.javaparser.ast.expr.AnnotationExpr;
import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.rules.AbstractSelfInvocationRule;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.support.ProxyAnnotations.SelfInvocation;
import ru.akvine.zond.rules.support.SelfTransactions;
import ru.akvine.zond.rules.support.TransactionalAnnotations;

import java.util.Optional;
import java.util.Set;

@Component
public class TransactionalSelfInvocationRule extends AbstractSelfInvocationRule {
    @Override
    public String code() {
        return RuleCodes.TRANSACTIONAL_SELF_INVOCATION_RULE_CODE;
    }

    @Override
    public String description() {
        return "Сканирует код и ищет вызовы @Transactional-методов из того же класса (self-invocation)";
    }

    @Override
    public Set<String> annotations() {
        return Set.of("Transactional");
    }

    @Override
    public ErrorLevel errorLevel() {
        return ErrorLevel.CRITICAL;
    }

    @Override
    public ErrorType errorType() {
        return ErrorType.LOGICAL;
    }

    @Override
    public Optional<String> consequence(SelfInvocation invocation, SelfTransactions transactions) {
        SelfTransactions.Activity state = invocation.deferred() ? SelfTransactions.Activity.INACTIVE
                : transactions.at(invocation.caller(), invocation.call());
        AnnotationExpr annotation = invocation.annotation();
        if (state == SelfTransactions.Activity.BOTH) {
            if (TransactionalAnnotations.supportsOnly(annotation)) {
                return Optional.empty();
            }
            String behavior = TransactionalAnnotations.findOwnBehaviorPropagation(annotation)
                    .orElseGet(() -> TransactionalAnnotations.mandatory(annotation) ? "MANDATORY" : "REQUIRED");
            return Optional.of("поведение зависит от того, была ли открыта транзакция в точке вызова."
                    + " Условие " + behavior + " не будет применено прокси.");
        }
        if (state == SelfTransactions.Activity.ACTIVE) {
            return TransactionalAnnotations.findOwnBehaviorPropagation(annotation)
                    .map(mode -> mode + " не сработает, метод выполнится в транзакции вызывающего");
        }
        if (TransactionalAnnotations.excludesTransaction(annotation) || TransactionalAnnotations.supportsOnly(annotation)) {
            return Optional.empty();
        }
        if (TransactionalAnnotations.mandatory(annotation)) {
            return Optional.of("прокси не проверит наличие обязательной транзакции (MANDATORY)");
        }
        return Optional.of("транзакция не будет открыта");
    }
}
