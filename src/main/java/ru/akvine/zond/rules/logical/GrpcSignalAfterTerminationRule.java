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
public class GrpcSignalAfterTerminationRule extends EnterpriseRule {
    public GrpcSignalAfterTerminationRule() {
        super(RuleCodes.GRPC_SIGNAL_AFTER_TERMINATION_RULE_CODE,
                "Поток gRPC получает сигнал после завершения",
                ErrorLevel.CRITICAL, ErrorType.LOGICAL, Confidence.PROBABLE);
    }

    @Override
    public void inspect(Review scan) {
        GrpcObservers.inspect(scan, GrpcObservers.Kind.AFTER_END);
    }
}
