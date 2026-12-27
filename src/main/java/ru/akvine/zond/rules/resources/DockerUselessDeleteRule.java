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
public class DockerUselessDeleteRule extends EnterpriseRule {
    public DockerUselessDeleteRule() {
        super(RuleCodes.DOCKER_USELESS_DELETE_RULE_CODE,
                "Ищет удаление отдельного архива из предыдущего слоя Dockerfile без уменьшения итогового образа",
                ErrorLevel.MINOR, ErrorType.RESOURCE, Confidence.SUSPICION);
    }

    @Override
    public void inspect(Review scan) {
        DockerChecks.inspect(scan, DockerChecks.Kind.DELETED);
    }
}
