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
public class DockerMissingBuildArgumentRule extends EnterpriseRule {
    public DockerMissingBuildArgumentRule() {
        super(RuleCodes.DOCKER_MISSING_BUILD_ARGUMENT_RULE_CODE,
                "Ищет переменные в FROM, которые не объявлены через ARG до первого этапа сборки",
                ErrorLevel.MAJOR, ErrorType.LOGICAL, Confidence.PROBABLE);
    }

    @Override
    public void inspect(Review scan) {
        DockerChecks.inspect(scan, DockerChecks.Kind.UNDEFINED);
    }
}
