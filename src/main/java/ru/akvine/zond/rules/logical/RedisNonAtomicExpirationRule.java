package ru.akvine.zond.rules.logical;

import com.github.javaparser.ast.expr.MethodCallExpr;
import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.Confidence;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.rules.EnterpriseRule;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.support.Evidence;
import ru.akvine.zond.rules.support.Review;

import java.util.Set;

import static ru.akvine.zond.rules.support.Evidence.*;

@Component
public class RedisNonAtomicExpirationRule extends EnterpriseRule {
    private static final Set<String> REDIS = Set.of("StringRedisTemplate", "RedisTemplate", "RedisOperations");

    public RedisNonAtomicExpirationRule() {
        super(RuleCodes.REDIS_NON_ATOMIC_EXPIRATION_RULE_CODE,
                "Запись Redis и установка срока жизни выполняются раздельно",
                ErrorLevel.MAJOR, ErrorType.LOGICAL, Confidence.PROBABLE);
    }

    @Override
    protected void inspect(Review scan) {
        scan.calls("set")
                .filter(c -> c.getArguments().size() == 2)
                .forEach(
                        set -> {
                            if (!(set.getScope().orElse(null) instanceof MethodCallExpr ops)
                                    || !named(ops, "opsForValue")
                                    || !REDIS.contains(receiverType(ops))) {
                                return;
                            }
                            method(set)
                                    .filter(
                                            m ->
                                                    inside(m)
                                                            .noneMatch(
                                                                    c ->
                                                                            named(
                                                                                            c,
                                                                                            "multi",
                                                                                            "exec")
                                                                                    && receiver(c)
                                                                                            .equals(
                                                                                                    receiver(
                                                                                                            ops))))
                                    .stream()
                                    .flatMap(Evidence::inside)
                                    .filter(
                                            c ->
                                                    named(c, "expire", "expireAt")
                                                            && before(set, c)
                                                            && receiver(c).equals(receiver(ops))
                                                            && !c.getArguments().isEmpty()
                                                            && same(
                                                                    set.getArgument(0),
                                                                    c.getArgument(0)))
                                    .findFirst()
                                    .ifPresent(
                                            c ->
                                                    scan.report(
                                                            set,
                                                            "При сбое до expire останется бессрочный ключ. Передайте срок в set"));
                        });
    }
}
