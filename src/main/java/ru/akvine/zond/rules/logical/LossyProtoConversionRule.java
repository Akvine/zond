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
public class LossyProtoConversionRule extends EnterpriseRule {
    public LossyProtoConversionRule() {
        super(RuleCodes.LOSSY_PROTO_CONVERSION_RULE_CODE,
                "При чтении старых данных Protobuf может измениться значение или нарушиться требование UTF-8",
                ErrorLevel.MAJOR, ErrorType.LOGICAL, Confidence.SUSPICION);
    }

    @Override
    public void inspect(Review scan) {
        ProtoCompatibility.inspect(scan, ProtoCompatibility.Kind.DOMAIN);
    }
}
