package ru.akvine.zond.rules.logical;

import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.Confidence;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.rules.EnterpriseRule;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.support.Review;
import ru.akvine.zond.rules.support.jdbc.SpringRowCursor;

@Component
public class SpringRowMapperMovesCursorRule extends EnterpriseRule {
    public SpringRowMapperMovesCursorRule() {
        super(RuleCodes.SPRING_ROW_MAPPER_MOVES_CURSOR_RULE_CODE,
                "Обработчик одной строки сам передвигает курсор Spring JDBC",
                ErrorLevel.MAJOR, ErrorType.LOGICAL, Confidence.PROBABLE);
    }

    @Override
    public void inspect(Review scan) {
        SpringRowCursor.inspect(scan);
    }
}
