package ru.akvine.zond.rules.logical;

import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.Confidence;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.rules.EnterpriseRule;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.support.Review;
import ru.akvine.zond.rules.support.grpc.GrpcClients;

@Component
public class UntimedBlockingGrpcRule extends EnterpriseRule {
    public UntimedBlockingGrpcRule() {
        super(RuleCodes.UNTIMED_BLOCKING_GRPC_RULE_CODE,
                "Для вызова нового блокирующего клиента gRPC не виден срок ожидания",
                ErrorLevel.MAJOR, ErrorType.LOGICAL, Confidence.SUSPICION);
    }

    @Override
    public void inspect(Review scan) {
        GrpcClients.inspect(scan, GrpcClients.Kind.UNTIMED);
    }
}
