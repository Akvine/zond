package ru.akvine.zond.rules.logical;

import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.Confidence;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.rules.EnterpriseRule;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.support.Review;
import ru.akvine.zond.rules.support.io.BlockReads;

@Component
public class ShortReadRejectedRule extends EnterpriseRule {
    public ShortReadRejectedRule() {
        super(RuleCodes.SHORT_READ_REJECTED_RULE_CODE,
                "Одно чтение потока может вернуть меньше данных, чем запрошено",
                ErrorLevel.MAJOR, ErrorType.LOGICAL, Confidence.PROBABLE);
    }

    @Override
    public void inspect(Review scan) {
        BlockReads.report(scan, BlockReads.Kind.REJECTED,
                "Для блока фиксированной длины дочитайте оставшуюся часть. Для байтов "
                        + "подойдут readFully или readNBytes с проверкой EOF");
    }
}
