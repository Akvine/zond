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
public class ExpiredGrpcDeadlineRule extends EnterpriseRule {
    public ExpiredGrpcDeadlineRule() {
        super(RuleCodes.EXPIRED_GRPC_DEADLINE_RULE_CODE,
                "Для вызова gRPC установлен неположительный срок ожидания",
                ErrorLevel.MAJOR, ErrorType.LOGICAL, Confidence.PROBABLE);
    }

    @Override
    public void inspect(Review scan) {
        GrpcClients.inspect(scan, GrpcClients.Kind.EXPIRED);
    }
}
