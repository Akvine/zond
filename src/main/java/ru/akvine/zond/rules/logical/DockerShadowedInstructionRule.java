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
public class DockerShadowedInstructionRule extends EnterpriseRule {
    public DockerShadowedInstructionRule() {
        super(RuleCodes.DOCKER_SHADOWED_INSTRUCTION_RULE_CODE,
                "Ищет повторные CMD, ENTRYPOINT и HEALTHCHECK в пределах одного этапа сборки",
                ErrorLevel.MINOR, ErrorType.LOGICAL, Confidence.PROBABLE);
    }

    @Override
    public void inspect(Review scan) {
        DockerChecks.inspect(scan, DockerChecks.Kind.SHADOWED);
    }
}
