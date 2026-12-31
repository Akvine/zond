package ru.akvine.zond.rules.performance;

import org.springframework.stereotype.Component;
import ru.akvine.zond.rules.RuleCodes;

@Component
public final class RepeatedQueryAcrossCallsRule extends RepeatedReadRule {
    @Override
    public String code() {
        return RuleCodes.REPEATED_QUERY_ACROSS_CALLS_RULE_CODE;
    }

    @Override
    public String description() {
        return "Сканирует код и ищет два вызова подряд, внутри которых выполняется один и тот же запрос с теми же"
                + " аргументами: значение читается из базы повторно в разных методах";
    }

    @Override
    public boolean acrossMethods() {
        return true;
    }
}
