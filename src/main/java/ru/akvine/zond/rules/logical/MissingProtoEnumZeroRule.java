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
public class MissingProtoEnumZeroRule extends EnterpriseRule {
    public MissingProtoEnumZeroRule() {
        super(RuleCodes.MISSING_PROTO_ENUM_ZERO_RULE_CODE,
                "Перечисление proto3 не начинается со значения 0",
                ErrorLevel.MAJOR, ErrorType.LOGICAL, Confidence.PROBABLE);
    }

    @Override
    public void inspect(Review scan) {
        ProtoSchemaChecks.inspect(scan, ProtoSchemaChecks.Kind.ENUM_ZERO);
    }
}
