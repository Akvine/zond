package ru.akvine.zond.rules.resources;

import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.Confidence;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.rules.EnterpriseRule;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.support.Review;
import ru.akvine.zond.rules.support.deployment.DockerChecks;

@Component
public class DockerStalePackageIndexRule extends EnterpriseRule {
    public DockerStalePackageIndexRule() {
        super(RuleCodes.DOCKER_STALE_PACKAGE_INDEX_RULE_CODE,
                "Ищет apt-get update и установку пакетов в разных слоях образа",
                ErrorLevel.MINOR, ErrorType.RESOURCE, Confidence.PROBABLE);
    }

    @Override
    public void inspect(Review scan) {
        DockerChecks.inspect(scan, DockerChecks.Kind.PACKAGES);
    }
}
