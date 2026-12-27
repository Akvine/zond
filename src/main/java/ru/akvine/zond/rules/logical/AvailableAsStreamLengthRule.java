package ru.akvine.zond.rules.logical;

import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.Confidence;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.rules.EnterpriseRule;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.support.Review;
import ru.akvine.zond.rules.support.io.StreamAvailability;

@Component
public class AvailableAsStreamLengthRule extends EnterpriseRule {
    public AvailableAsStreamLengthRule() {
        super(RuleCodes.AVAILABLE_AS_STREAM_LENGTH_RULE_CODE,
                "Оценка InputStream.available() принята за полную длину потока",
                ErrorLevel.MAJOR, ErrorType.LOGICAL, Confidence.SUSPICION);
    }

    @Override
    public void inspect(Review scan) {
        StreamAvailability.of(scan).stream().filter(problem -> !problem.unfilled())
                .forEach(problem -> problem.report(scan));
    }
}
