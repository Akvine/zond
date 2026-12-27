package ru.akvine.zond.rules.logical;

import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.Confidence;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.rules.EnterpriseRule;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.support.Review;
import ru.akvine.zond.rules.support.identifiers.UuidChecks;

@Component
public class InvalidUuidLiteralRule extends EnterpriseRule {
    public InvalidUuidLiteralRule() {
        super(RuleCodes.INVALID_UUID_LITERAL_RULE_CODE,
                "Проверяет разбор UUID из известной строки и восстановление после удаления разделителей",
                ErrorLevel.MAJOR, ErrorType.LOGICAL, Confidence.PROBABLE);
    }

    @Override
    public void inspect(Review scan) {
        UuidChecks.inspect(scan, UuidChecks.Kind.PARSE);
    }
}
