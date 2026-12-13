package ru.akvine.zond.rules.logical;

import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.Confidence;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.rules.EnterpriseRule;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.support.ServiceBoundaries;
import ru.akvine.zond.rules.support.Review;

@Component
public class BeanDependencyBeforeInjectionRule extends EnterpriseRule {
    public BeanDependencyBeforeInjectionRule() {
        super(RuleCodes.BEAN_DEPENDENCY_BEFORE_INJECTION_RULE_CODE,
                "Обращение к внедряемому полю до завершения инъекции",
                ErrorLevel.MAJOR, ErrorType.LOGICAL, Confidence.PROBABLE);
    }

    @Override
    protected void inspect(Review scan) {
        ServiceBoundaries.inspect(scan, ServiceBoundaries.Kind.BEAN_DEPENDENCY_BEFORE_INJECTION);
    }
}
