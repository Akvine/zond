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
public class UncheckedStreamSkipRule extends EnterpriseRule {
    public UncheckedStreamSkipRule() {
        super(RuleCodes.UNCHECKED_STREAM_SKIP_RULE_CODE,
                "Следующее чтение зависит от непроверенного результата пропуска данных",
                ErrorLevel.MAJOR, ErrorType.LOGICAL, Confidence.PROBABLE);
    }

    @Override
    public void inspect(Review scan) {
        BlockReads.report(scan, BlockReads.Kind.SKIPPED,
                "Проверьте фактическое смещение. Даже при наличии данных skip может "
                        + "пропустить меньше запрошенного");
    }
}
