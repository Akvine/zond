package ru.akvine.zond.rules.logical;

import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.Confidence;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.rules.EnterpriseRule;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.support.Review;
import ru.akvine.zond.rules.support.nosql.HazelcastChecks;

@Component
public class HazelcastBackupCountRule extends EnterpriseRule {
    public HazelcastBackupCountRule() {
        super(RuleCodes.HAZELCAST_BACKUP_COUNT_RULE_CODE,
                "Проверяет число резервных копий Hazelcast с учётом порядка вызовов",
                ErrorLevel.MAJOR, ErrorType.LOGICAL, Confidence.PROBABLE);
    }

    @Override
    public void inspect(Review scan) {
        HazelcastChecks.inspect(scan, HazelcastChecks.Kind.BACKUPS);
    }
}
