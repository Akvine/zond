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
public class RejectedHikariParameterRule extends EnterpriseRule {
    public RejectedHikariParameterRule() {
        super(RuleCodes.REJECTED_HIKARI_PARAMETER_RULE_CODE,
                "Параметр пула HikariCP выходит за допустимые границы",
                ErrorLevel.MAJOR, ErrorType.RESOURCE, Confidence.PROBABLE);
    }

    @Override
    public void inspect(Review scan) {
        for (Pool pool : HikariPools.of(scan)) {
            for (Setting setting : pool.assignments()) {
                String reason = rejection(setting);
                if (reason != null) {
                    setting.report(scan, reason);
                }
            }
        }
    }

    private String rejection(Setting setting) {
        long value = setting.value();
        return switch (setting.name()) {
            case "maximumPoolSize" -> value < 1 ? "Размер пула должен быть не меньше единицы" : null;
            case "minimumIdle", "idleTimeout" -> value < 0 ? "Недопустимо отрицательное значение" : null;
            case "connectionTimeout" -> value != 0 && value < 250
                    ? "По умолчанию ожидание подключения задаётся от 250 мс, 0 имеет специальное значение" : null;
            case "validationTimeout" -> value < 250 ? "Стандартный минимум проверки соединения равен 250 мс" : null;
            default -> null;
        };
    }
}
