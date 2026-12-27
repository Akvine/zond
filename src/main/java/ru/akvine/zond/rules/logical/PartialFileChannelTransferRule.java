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
public class PartialFileChannelTransferRule extends EnterpriseRule {
    public PartialFileChannelTransferRule() {
        super(RuleCodes.PARTIAL_FILE_CHANNEL_TRANSFER_RULE_CODE,
                "Результат передачи между каналами не проверяется",
                ErrorLevel.MAJOR, ErrorType.LOGICAL, Confidence.PROBABLE);
    }

    @Override
    public void inspect(Review scan) {
        NioTransfers.transfers(scan);
    }
}
