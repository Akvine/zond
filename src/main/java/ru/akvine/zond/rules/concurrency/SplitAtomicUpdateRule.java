package ru.akvine.zond.rules.concurrency;

import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.Confidence;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.rules.EnterpriseRule;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.support.TaskInterleavings;
import ru.akvine.zond.rules.support.Review;

@Component
public class SplitAtomicUpdateRule extends EnterpriseRule {
    public SplitAtomicUpdateRule() {
        super(RuleCodes.SPLIT_ATOMIC_UPDATE_RULE_CODE,
                "Чтение и зависимая запись выполняются без общей атомарной операции",
                ErrorLevel.MAJOR, ErrorType.CONCURRENCY, Confidence.PROBABLE);
    }

    @Override
    protected void inspect(Review scan) {
        TaskInterleavings.inspect(scan, TaskInterleavings.Kind.ATOMICITY);
    }
}
