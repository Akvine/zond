package ru.akvine.zond.rules.logical;

import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.Confidence;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.rules.EnterpriseRule;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.support.Evidence;
import ru.akvine.zond.rules.support.Review;
import ru.akvine.zond.rules.support.cache.CacheAccess;
import ru.akvine.zond.rules.support.cache.CacheCommands;

@Component
public class RedisNonAtomicExpirationRule extends EnterpriseRule {
    public RedisNonAtomicExpirationRule() {
        super(RuleCodes.REDIS_NON_ATOMIC_EXPIRATION_RULE_CODE,
                "Запись Redis и установка срока жизни выполняются раздельно",
                ErrorLevel.MAJOR, ErrorType.LOGICAL, Confidence.PROBABLE);
    }

    @Override
    public void inspect(Review scan) {
        for (CacheCommands flow : CacheCommands.of(scan)) {
            flow.matching("set", "setIfAbsent", "setIfPresent", "getAndSet")
                    .filter(write -> write.redis() && write.site().getArguments().size() == 2)
                    .filter(write -> separate(flow, write))
                    .forEach(write -> scan.report(write.site(),
                            "При сбое до expire останется бессрочный ключ. Передайте срок вместе со значением"));
        }
    }

    private boolean separate(CacheCommands flow, CacheAccess write) {
        return flow.matching("expire", "expireAt").anyMatch(expire ->
                write.sameEntry(expire) && Evidence.before(write.site(), expire.site()) && !flow.atomic(write, expire)
                        && flow.matching("delete", "unlink", "set", "getAndSet").noneMatch(other ->
                        write.sameEntry(other) && Evidence.between(write.site(), other.site(), expire.site())));
    }
}
