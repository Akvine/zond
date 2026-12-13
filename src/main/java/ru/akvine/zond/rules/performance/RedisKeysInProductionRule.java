package ru.akvine.zond.rules.performance;

import com.github.javaparser.ast.expr.StringLiteralExpr;
import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.Confidence;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.rules.EnterpriseRule;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.support.Review;

import java.util.Set;

import static ru.akvine.zond.rules.support.Evidence.*;

@Component
public class RedisKeysInProductionRule extends EnterpriseRule {
    private static final Set<String> CLIENTS =
            Set.of("StringRedisTemplate", "RedisTemplate", "RedisOperations", "Jedis", "JedisCluster", "RedisCommands");

    public RedisKeysInProductionRule() {
        super(RuleCodes.REDIS_KEYS_IN_PRODUCTION_RULE_CODE,
                "Поиск по маске KEYS может заблокировать сервер Redis",
                ErrorLevel.MAJOR, ErrorType.PERFORMANCE, Confidence.PROBABLE);
    }

    @Override
    protected void inspect(Review scan) {
        scan.calls("keys").filter(c -> CLIENTS.contains(receiverType(c)))
                .filter(c -> c.getArguments().size() == 1 && c.getArgument(0).findFirst(StringLiteralExpr.class,
                        s -> s.asString().contains("*") || s.asString().contains("?")).isPresent())
                .forEach(c -> scan.report(c, "Для обхода большого пространства ключей рассмотрите SCAN"));
    }
}
