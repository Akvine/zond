package ru.akvine.zond.rules.logical;

import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.Confidence;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.rules.EnterpriseRule;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.support.Review;
import ru.akvine.zond.rules.support.protobuf.ProtoSchemaChecks;

@Component
public class InvalidProtoFieldNumberRule extends EnterpriseRule {
    public InvalidProtoFieldNumberRule() {
        super(RuleCodes.INVALID_PROTO_FIELD_NUMBER_RULE_CODE,
                "Номер поля Protobuf выходит за допустимые диапазоны",
                ErrorLevel.CRITICAL, ErrorType.LOGICAL, Confidence.PROBABLE);
    }

    @Override
    public void inspect(Review scan) {
        ProtoSchemaChecks.inspect(scan, ProtoSchemaChecks.Kind.TAG);
    }
}
