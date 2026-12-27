package ru.akvine.zond.rules.logical;

import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.Confidence;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.rules.EnterpriseRule;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.support.Review;
import ru.akvine.zond.rules.support.io.BufferAccess;

@Component
public class InaccessibleBufferArrayRule extends EnterpriseRule {
    public InaccessibleBufferArrayRule() {
        super(RuleCodes.INACCESSIBLE_BUFFER_ARRAY_RULE_CODE,
                "У буфера нет доступного массива",
                ErrorLevel.MAJOR, ErrorType.LOGICAL, Confidence.PROBABLE);
    }

    @Override
    public void inspect(Review scan) {
        BufferAccess.array(scan);
    }
}
