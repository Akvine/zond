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
public class LostProtoPresenceRule extends EnterpriseRule {
    public LostProtoPresenceRule() {
        super(RuleCodes.LOST_PROTO_PRESENCE_RULE_CODE,
                "После изменения схемы Protobuf теряется различие между значением по умолчанию и отсутствием поля",
                ErrorLevel.MAJOR, ErrorType.LOGICAL, Confidence.SUSPICION);
    }

    @Override
    public void inspect(Review scan) {
        ProtoCompatibility.inspect(scan, ProtoCompatibility.Kind.PRESENCE);
    }
}
