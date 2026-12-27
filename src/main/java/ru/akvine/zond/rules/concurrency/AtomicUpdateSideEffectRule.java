package ru.akvine.zond.rules.concurrency;

import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.Confidence;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.rules.EnterpriseRule;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.support.Review;
import ru.akvine.zond.rules.support.concurrent.AtomicEffects;

@Component
public class AtomicUpdateSideEffectRule extends EnterpriseRule {
    public AtomicUpdateSideEffectRule() {
        super(RuleCodes.ATOMIC_UPDATE_SIDE_EFFECT_RULE_CODE,
                "Повторяемая функция атомарного обновления изменяет внешнее состояние",
                ErrorLevel.MAJOR, ErrorType.CONCURRENCY, Confidence.PROBABLE);
    }

    @Override
    public void inspect(Review scan) {
        AtomicEffects.inspect(scan);
    }
}
