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
public class DuplicateProtoMemberRule extends EnterpriseRule {
    public DuplicateProtoMemberRule() {
        super(RuleCodes.DUPLICATE_PROTO_MEMBER_RULE_CODE,
                "В одном типе Protobuf повторяется имя или номер без разрешённого псевдонима",
                ErrorLevel.CRITICAL, ErrorType.LOGICAL, Confidence.PROBABLE);
    }

    @Override
    public void inspect(Review scan) {
        ProtoSchemaChecks.inspect(scan, ProtoSchemaChecks.Kind.DUPLICATE);
    }
}
