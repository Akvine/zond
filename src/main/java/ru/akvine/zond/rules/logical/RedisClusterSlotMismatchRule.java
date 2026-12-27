package ru.akvine.zond.rules.logical;

import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.Confidence;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.rules.EnterpriseRule;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.support.Review;
import ru.akvine.zond.rules.support.nosql.RedisSlots;

@Component
public class RedisClusterSlotMismatchRule extends EnterpriseRule {
    public RedisClusterSlotMismatchRule() {
        super(RuleCodes.REDIS_CLUSTER_SLOT_MISMATCH_RULE_CODE,
                "Проверяет совместимость ключей неделимых команд Redis Cluster в Lettuce",
                ErrorLevel.MAJOR, ErrorType.LOGICAL, Confidence.PROBABLE);
    }

    @Override
    public void inspect(Review scan) {
        RedisSlots.inspect(scan);
    }
}
