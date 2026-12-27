package ru.akvine.zond.rules.performance;

import com.github.javaparser.ast.expr.BinaryExpr;
import com.github.javaparser.ast.expr.Expression;
import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.Confidence;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.rules.EnterpriseRule;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.support.ConstantValues;
import ru.akvine.zond.rules.support.Review;
import ru.akvine.zond.rules.support.TestClasses;

import java.util.Set;

import static ru.akvine.zond.rules.support.Evidence.receiverType;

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
    public void inspect(Review scan) {
        scan.calls("keys").filter(call -> CLIENTS.contains(receiverType(call)) && !TestClasses.isInside(call))
                .filter(call -> call.getArguments().size() == 1 && glob(call.getArgument(0)))
                .forEach(call -> scan.report(call, "Для обхода большого пространства ключей рассмотрите SCAN"));
    }

    private boolean glob(Expression argument) {
        Object value = ConstantValues.evaluate(argument).orElse(null);
        if (value instanceof String text) {
            for (int i = 0; i < text.length(); i++) {
                char ch = text.charAt(i);
                if (ch == '\\') {
                    i++;
                } else if (ch == '*' || ch == '?' || ch == '[' && text.indexOf(']', i + 1) > i + 1) {
                    return true;
                }
            }
        }
        if (argument instanceof BinaryExpr binary && binary.getOperator() == BinaryExpr.Operator.PLUS && value == null) {
            return glob(binary.getLeft()) || glob(binary.getRight());
        }
        return false;
    }
}
