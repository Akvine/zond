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
public class IgnoredGrpcConfigurationRule extends EnterpriseRule {
    public IgnoredGrpcConfigurationRule() {
        super(RuleCodes.IGNORED_GRPC_CONFIGURATION_RULE_CODE,
                "Результат настройки неизменяемого клиента gRPC не используется",
                ErrorLevel.MAJOR, ErrorType.LOGICAL, Confidence.PROBABLE);
    }

    @Override
    public void inspect(Review scan) {
        GrpcClients.inspect(scan, GrpcClients.Kind.UNUSED);
    }
}
