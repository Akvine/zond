package ru.akvine.zond.rules.performance;

import org.springframework.stereotype.Component;
import ru.akvine.zond.rules.RuleCodes;

@Component
public final class RepeatedQueryInMethodRule extends RepeatedReadRule {
    @Override
    public String code() {
        return RuleCodes.REPEATED_QUERY_IN_METHOD_RULE_CODE;
    }

    @Override
    public String description() {
        return "Сканирует код и ищет один и тот же запрос к репозиторию, который метод выполняет дважды с одними"
                + " аргументами, ничего не меняя между вызовами";
    }

    @Override
    public boolean acrossMethods() {
        return false;
    }
}
