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
public class InvalidLibraryArgumentRule extends EnterpriseRule {
    public InvalidLibraryArgumentRule() {
        super(RuleCodes.INVALID_LIBRARY_ARGUMENT_RULE_CODE,
                "Аргумент нарушает контракт стандартной библиотеки",
                ErrorLevel.MAJOR, ErrorType.LOGICAL, Confidence.PROBABLE);
    }

    @Override
    protected void inspect(Review scan) {
        ServiceBoundaries.inspect(scan, ServiceBoundaries.Kind.INVALID_LIBRARY_ARGUMENT);
    }
}
