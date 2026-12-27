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
public class NullDynamicPropertySupplierRule extends EnterpriseRule {
    public NullDynamicPropertySupplierRule() {
        super(RuleCodes.NULL_DYNAMIC_PROPERTY_SUPPLIER_RULE_CODE,
                "Ищет null вместо поставщика динамического свойства Spring",
                ErrorLevel.MAJOR, ErrorType.LOGICAL, Confidence.PROBABLE);
    }

    @Override
    public boolean appliesToTests() {
        return true;
    }

    @Override
    public void inspect(Review scan) {
        DynamicTestProperties.inspect(scan, DynamicTestProperties.Kind.SUPPLIER);
    }
}
