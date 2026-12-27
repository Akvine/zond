package ru.akvine.zond.rules.logical;

import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.Confidence;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.rules.EnterpriseRule;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.support.Review;
import ru.akvine.zond.rules.support.web.ResponseContracts;

@Component
public class CreatedResourceWithoutLocationRule extends EnterpriseRule {
    public CreatedResourceWithoutLocationRule() {
        super(RuleCodes.CREATED_RESOURCE_WITHOUT_LOCATION_RULE_CODE,
                "Ответ 201 на POST без видимого адреса созданного ресурса",
                ErrorLevel.MINOR, ErrorType.LOGICAL, Confidence.SUSPICION);
    }

    @Override
    public void inspect(Review scan) {
        ResponseContracts.inspect(scan, ResponseContracts.Kind.CREATED);
    }
}
