package ru.akvine.zond.rules.concurrency;

import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.Confidence;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.rules.EnterpriseRule;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.support.ConcurrentProtocols;
import ru.akvine.zond.rules.support.Review;

@Component
public class AtomicReferenceAbaRule extends EnterpriseRule {
    public AtomicReferenceAbaRule() {
        super(RuleCodes.ATOMIC_REFERENCE_ABA_RULE_CODE,
                "Ссылка может вернуться к исходному значению между чтением и CAS",
                ErrorLevel.MAJOR, ErrorType.CONCURRENCY, Confidence.SUSPICION);
    }

    @Override
    protected void inspect(Review scan) {
        ConcurrentProtocols.inspect(scan, ConcurrentProtocols.Kind.ATOMIC_REFERENCE_ABA);
    }
}
