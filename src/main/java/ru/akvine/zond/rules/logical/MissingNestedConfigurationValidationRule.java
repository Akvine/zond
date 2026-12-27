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
public class MissingNestedConfigurationValidationRule extends EnterpriseRule {
    public MissingNestedConfigurationValidationRule() {
        super(RuleCodes.MISSING_NESTED_CONFIGURATION_VALIDATION_RULE_CODE,
                "У вложенной настройки отсутствует каскадная проверка",
                ErrorLevel.MAJOR, ErrorType.LOGICAL, Confidence.PROBABLE);
    }

    @Override
    public void inspect(Review scan) {
        ConfigurationValidation.inspect(scan, ConfigurationValidation.Kind.CASCADE);
    }
}
