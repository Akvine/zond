package ru.akvine.zond.rules.concurrency;

import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.Confidence;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.rules.EnterpriseRule;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.support.Review;
import ru.akvine.zond.rules.support.concurrent.NullRaceWinner;

@Component
public class AnyOfNullWinnerRule extends EnterpriseRule {
    public AnyOfNullWinnerRule() {
        super(RuleCodes.ANY_OF_NULL_WINNER_RULE_CODE,
                "Ошибка участника anyOf может вытеснить корректный ответ",
                ErrorLevel.MAJOR, ErrorType.CONCURRENCY, Confidence.PROBABLE);
    }

    @Override
    public void inspect(Review scan) {
        NullRaceWinner.inspect(scan);
    }
}
