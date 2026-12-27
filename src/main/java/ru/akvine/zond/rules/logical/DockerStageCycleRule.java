package ru.akvine.zond.rules.logical;

import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.Confidence;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.rules.EnterpriseRule;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.support.Review;
import ru.akvine.zond.rules.support.deployment.DockerChecks;

@Component
public class DockerStageCycleRule extends EnterpriseRule {
    public DockerStageCycleRule() {
        super(RuleCodes.DOCKER_STAGE_CYCLE_RULE_CODE,
                "Ищет циклы зависимостей между этапами Dockerfile через FROM и COPY --from",
                ErrorLevel.CRITICAL, ErrorType.LOGICAL, Confidence.PROBABLE);
    }

    @Override
    public void inspect(Review scan) {
        DockerChecks.inspect(scan, DockerChecks.Kind.CYCLE);
    }
}
