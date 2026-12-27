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
public class MultipleUnaryGrpcResponsesRule extends EnterpriseRule {
    public MultipleUnaryGrpcResponsesRule() {
        super(RuleCodes.MULTIPLE_UNARY_GRPC_RESPONSES_RULE_CODE,
                "Обработчик gRPC отправляет несколько ответов вопреки схеме одного ответа",
                ErrorLevel.CRITICAL, ErrorType.LOGICAL, Confidence.PROBABLE);
    }

    @Override
    public void inspect(Review scan) {
        GrpcObservers.inspect(scan, GrpcObservers.Kind.MULTIPLE);
    }
}
