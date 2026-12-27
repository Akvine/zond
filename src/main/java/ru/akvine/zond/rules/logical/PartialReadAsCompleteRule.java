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
public class PartialReadAsCompleteRule extends EnterpriseRule {
    public PartialReadAsCompleteRule() {
        super(RuleCodes.PARTIAL_READ_AS_COMPLETE_RULE_CODE,
                "После частичного чтения используется весь массив",
                ErrorLevel.MAJOR, ErrorType.LOGICAL, Confidence.PROBABLE);
    }

    @Override
    public void inspect(Review scan) {
        BlockReads.report(scan, BlockReads.Kind.WHOLE_ARRAY,
                "Передайте фактическое число прочитанных элементов или заполните блок до "
                        + "конца. В хвосте массива могут остаться нули или предыдущие данные");
    }
}
