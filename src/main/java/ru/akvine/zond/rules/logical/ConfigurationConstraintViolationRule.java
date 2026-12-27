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
public class ConfigurationConstraintViolationRule extends EnterpriseRule {
    public ConfigurationConstraintViolationRule() {
        super(RuleCodes.CONFIGURATION_CONSTRAINT_VIOLATION_RULE_CODE,
                "Значение настройки не проходит Bean Validation",
                ErrorLevel.MAJOR, ErrorType.LOGICAL, Confidence.PROBABLE);
    }

    @Override
    public void inspect(Review scan) {
        ConfigurationValidation.inspect(scan, ConfigurationValidation.Kind.VALUE);
    }
}
