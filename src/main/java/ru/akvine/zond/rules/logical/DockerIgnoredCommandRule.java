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
public class DockerIgnoredCommandRule extends EnterpriseRule {
    public DockerIgnoredCommandRule() {
        super(RuleCodes.DOCKER_IGNORED_COMMAND_RULE_CODE,
                "Ищет CMD, который не работает с оболочкой ENTRYPOINT или передаётся JVM как команда sh",
                ErrorLevel.MAJOR, ErrorType.LOGICAL, Confidence.PROBABLE);
    }

    @Override
    public void inspect(Review scan) {
        DockerChecks.inspect(scan, DockerChecks.Kind.IGNORED);
    }
}
