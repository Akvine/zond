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
public class ReservedProtoMemberRule extends EnterpriseRule {
    public ReservedProtoMemberRule() {
        super(RuleCodes.RESERVED_PROTO_MEMBER_RULE_CODE,
                "Поле или значение enum использует зарезервированное имя либо номер Protobuf",
                ErrorLevel.CRITICAL, ErrorType.LOGICAL, Confidence.PROBABLE);
    }

    @Override
    public void inspect(Review scan) {
        ProtoSchemaChecks.inspect(scan, ProtoSchemaChecks.Kind.RESERVED);
    }
}
