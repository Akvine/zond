package ru.akvine.zond.rules.logical;

import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.Confidence;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.rules.EnterpriseRule;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.support.Review;
import ru.akvine.zond.rules.support.protobuf.ProtoCompatibility;

@Component
public class RenumberedProtoMemberRule extends EnterpriseRule {
    public RenumberedProtoMemberRule() {
        super(RuleCodes.RENUMBERED_PROTO_MEMBER_RULE_CODE,
                "За прежним именем поля или значения Protobuf закреплён другой номер",
                ErrorLevel.CRITICAL, ErrorType.LOGICAL, Confidence.PROBABLE);
    }

    @Override
    public void inspect(Review scan) {
        ProtoCompatibility.inspect(scan, ProtoCompatibility.Kind.NUMBER);
    }
}
