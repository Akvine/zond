package ru.akvine.zond.rules.logical;

import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.Confidence;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.rules.EnterpriseRule;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.support.Review;
import ru.akvine.zond.rules.support.text.UnicodePositions;

@Component
public class NarrowedCodePointRule extends EnterpriseRule {
    public NarrowedCodePointRule() {
        super(RuleCodes.NARROWED_CODE_POINT_RULE_CODE,
                "Кодовая точка Unicode приводится к char без проверки диапазона",
                ErrorLevel.MAJOR, ErrorType.LOGICAL, Confidence.PROBABLE);
    }

    @Override
    public void inspect(Review scan) {
        UnicodePositions.narrowing(scan);
    }
}
