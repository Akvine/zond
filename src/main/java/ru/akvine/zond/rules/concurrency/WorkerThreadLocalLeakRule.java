package ru.akvine.zond.rules.concurrency;

import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.Confidence;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.rules.EnterpriseRule;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.support.ProtocolFlow;
import ru.akvine.zond.rules.support.Review;

@Component
public class WorkerThreadLocalLeakRule extends EnterpriseRule {
    public WorkerThreadLocalLeakRule() {
        super(RuleCodes.WORKER_THREAD_LOCAL_LEAK_RULE_CODE,
                "Значение ThreadLocal остаётся в потоке пула на пути выхода из задачи",
                ErrorLevel.MAJOR, ErrorType.CONCURRENCY, Confidence.PROBABLE);
    }

    @Override
    protected void inspect(Review scan) {
        ProtocolFlow.inspect(scan, ProtocolFlow.Kind.WORKER_THREAD_LOCAL_LEAK);
    }
}
