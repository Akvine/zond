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
public class UnreservedProtoRemovalRule extends EnterpriseRule {
    public UnreservedProtoRemovalRule() {
        super(RuleCodes.UNRESERVED_PROTO_REMOVAL_RULE_CODE,
                "После удаления поля или значения Protobuf не зарезервированы его номер или имя",
                ErrorLevel.MAJOR, ErrorType.LOGICAL, Confidence.SUSPICION);
    }

    @Override
    public void inspect(Review scan) {
        ProtoCompatibility.inspect(scan, ProtoCompatibility.Kind.REMOVAL);
    }
}
