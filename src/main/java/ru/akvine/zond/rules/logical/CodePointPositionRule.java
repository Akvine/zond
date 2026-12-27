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
public class CodePointPositionRule extends EnterpriseRule {
    public CodePointPositionRule() {
        super(RuleCodes.CODE_POINT_POSITION_RULE_CODE,
                "Количество кодовых точек используется как индекс UTF-16 той же строки",
                ErrorLevel.MAJOR, ErrorType.LOGICAL, Confidence.SUSPICION);
    }

    @Override
    public void inspect(Review scan) {
        UnicodePositions.inspect(scan);
    }
}
