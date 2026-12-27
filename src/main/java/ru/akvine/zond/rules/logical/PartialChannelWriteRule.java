package ru.akvine.zond.rules.logical;

import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.Confidence;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.rules.EnterpriseRule;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.support.Review;
import ru.akvine.zond.rules.support.io.NioTransfers;

@Component
public class PartialChannelWriteRule extends EnterpriseRule {
    public PartialChannelWriteRule() {
        super(RuleCodes.PARTIAL_CHANNEL_WRITE_RULE_CODE,
                "Запись в канал может оставить часть буфера непереданной",
                ErrorLevel.MAJOR, ErrorType.LOGICAL, Confidence.SUSPICION);
    }

    @Override
    public void inspect(Review scan) {
        NioTransfers.writes(scan);
    }
}
