package ru.akvine.zond.rules.logical;

import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.Confidence;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.rules.EnterpriseRule;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.support.Review;
import ru.akvine.zond.rules.support.sql.RelationalQueries;

@Component
public class LastValueDefaultFrameRule extends EnterpriseRule {
    public LastValueDefaultFrameRule() {
        super(RuleCodes.LAST_VALUE_DEFAULT_FRAME_RULE_CODE,
                "Рамка LAST_VALUE с ORDER BY заканчивается на текущей строке или её группе",
                ErrorLevel.MINOR, ErrorType.LOGICAL, Confidence.SUSPICION);
    }

    @Override
    public void inspect(Review scan) {
        RelationalQueries.inspect(scan, RelationalQueries.Kind.LAST_VALUE);
    }
}
