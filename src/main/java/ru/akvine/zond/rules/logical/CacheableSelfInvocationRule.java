package ru.akvine.zond.rules.logical;

import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.rules.AbstractSelfInvocationRule;
import ru.akvine.zond.rules.RuleCodes;

import ru.akvine.zond.rules.support.ProxyAnnotations.SelfInvocation;
import ru.akvine.zond.rules.support.SelfTransactions;

import java.util.Optional;
import java.util.Set;

@Component
public class CacheableSelfInvocationRule extends AbstractSelfInvocationRule {

    @Override
    public String code() {
        return RuleCodes.CACHEABLE_SELF_INVOCATION_RULE_CODE;
    }

    @Override
    public String description() {
        return "Сканирует код и ищет вызовы @Cacheable / @CachePut / @CacheEvict-методов из того же класса";
    }

    @Override
    public ErrorLevel errorLevel() {
        return ErrorLevel.MAJOR;
    }

    @Override
    public ErrorType errorType() {
        return ErrorType.LOGICAL;
    }

    @Override
    public Set<String> annotations() {
        return Set.of("Cacheable", "CachePut", "CacheEvict", "Caching");
    }

    @Override
    public Optional<String> consequence(SelfInvocation invocation, SelfTransactions transactions) {
        return Optional.of("кэш не будет ни прочитан, ни обновлен, метод выполнится как обычный");
    }
}
