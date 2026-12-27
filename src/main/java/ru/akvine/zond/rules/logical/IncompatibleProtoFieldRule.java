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
public class IncompatibleProtoFieldRule extends EnterpriseRule {
    public IncompatibleProtoFieldRule() {
        super(RuleCodes.INCOMPATIBLE_PROTO_FIELD_RULE_CODE,
                "Изменена несовместимая часть формата поля Protobuf под прежним номером",
                ErrorLevel.CRITICAL, ErrorType.LOGICAL, Confidence.PROBABLE);
    }

    @Override
    public void inspect(Review scan) {
        ProtoCompatibility.inspect(scan, ProtoCompatibility.Kind.TYPE);
    }
}
