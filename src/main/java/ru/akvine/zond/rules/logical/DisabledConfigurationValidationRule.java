package ru.akvine.zond.rules.logical;

import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.Confidence;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.rules.EnterpriseRule;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.support.Review;
import ru.akvine.zond.rules.support.binding.ConfigurationValidation;

@Component
public class DisabledConfigurationValidationRule extends EnterpriseRule {
    public DisabledConfigurationValidationRule() {
        super(RuleCodes.DISABLED_CONFIGURATION_VALIDATION_RULE_CODE,
                "Для настроек с ограничениями не включена стандартная проверка",
                ErrorLevel.MAJOR, ErrorType.LOGICAL, Confidence.SUSPICION);
    }

    @Override
    public void inspect(Review scan) {
        ConfigurationValidation.inspect(scan, ConfigurationValidation.Kind.ROOT);
    }
}
