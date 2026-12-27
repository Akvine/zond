package ru.akvine.zond.rules.resources;

import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.Confidence;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.rules.EnterpriseRule;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.support.Review;
import ru.akvine.zond.rules.support.binding.HikariPools;
import ru.akvine.zond.rules.support.binding.HikariPools.Pool;
import ru.akvine.zond.rules.support.binding.HikariPools.Setting;

@Component
public class ConflictingHikariLimitsRule extends EnterpriseRule {
    public ConflictingHikariLimitsRule() {
        super(RuleCodes.CONFLICTING_HIKARI_LIMITS_RULE_CODE,
                "Параметры пула HikariCP противоречат друг другу",
                ErrorLevel.MINOR, ErrorType.RESOURCE, Confidence.SUSPICION);
    }

    @Override
    public void inspect(Review scan) {
        for (Pool pool : HikariPools.of(scan)) {
            long connection = pool.get("connectionTimeout").map(Setting::value).orElse(0L);
            if (connection >= 250) {
                pool.get("validationTimeout").filter(timeout -> timeout.value() >= connection).ifPresent(timeout ->
                        pool.report(scan, timeout, "Проверка соединения может занять всё время ожидания выдачи."
                                + " Укажите validationTimeout меньше connectionTimeout", "connectionTimeout"));
            }
            long minimum = pool.get("minimumIdle").map(Setting::value).orElse(-1L);
            long maximum = pool.get("maximumPoolSize").map(Setting::value).orElse(-1L);
            if (maximum > 0 && minimum == maximum) {
                pool.get("idleTimeout").filter(idle -> idle.value() > 0).ifPresent(idle ->
                        pool.report(scan, idle, "При minimumIdle = maximumPoolSize пул фиксированного размера."
                                + " idleTimeout не уменьшит число соединений", "minimumIdle", "maximumPoolSize"));
            }
        }
    }
}
