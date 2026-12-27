package ru.akvine.zond.rules.logical;

import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.Confidence;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.rules.EnterpriseRule;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.support.Review;
import ru.akvine.zond.rules.support.testing.DynamicTestProperties;

@Component
public class InstanceDynamicPropertySourceRule extends EnterpriseRule {
    public InstanceDynamicPropertySourceRule() {
        super(RuleCodes.INSTANCE_DYNAMIC_PROPERTY_SOURCE_RULE_CODE,
                "Проверяет статический модификатор метода @DynamicPropertySource",
                ErrorLevel.CRITICAL, ErrorType.LOGICAL, Confidence.PROBABLE);
    }

    @Override
    public boolean appliesToTests() {
        return true;
    }

    @Override
    public void inspect(Review scan) {
        DynamicTestProperties.inspect(scan, DynamicTestProperties.Kind.STATIC);
    }
}
