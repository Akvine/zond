package ru.akvine.zond.rules.logical;

import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.Confidence;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.rules.EnterpriseRule;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.support.Review;
import ru.akvine.zond.rules.support.grpc.GrpcObservers;

@Component
public class UnfinishedGrpcResponseRule extends EnterpriseRule {
    public UnfinishedGrpcResponseRule() {
        super(RuleCodes.UNFINISHED_GRPC_RESPONSE_RULE_CODE,
                "Метод gRPC отправляет данные и выходит без завершения ответа",
                ErrorLevel.MAJOR, ErrorType.LOGICAL, Confidence.SUSPICION);
    }

    @Override
    public void inspect(Review scan) {
        GrpcObservers.inspect(scan, GrpcObservers.Kind.UNFINISHED);
    }
}
