package ru.akvine.zond.rules.performance;

import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.Confidence;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.rules.EnterpriseRule;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.support.Review;
import ru.akvine.zond.rules.support.deployment.DockerChecks;

@Component
public class DockerDependencyCacheRule extends EnterpriseRule {
    public DockerDependencyCacheRule() {
        super(RuleCodes.DOCKER_DEPENDENCY_CACHE_RULE_CODE,
                "Ищет копирование исходного кода перед раздельной загрузкой зависимостей Maven и Gradle без кеша BuildKit",
                ErrorLevel.MINOR, ErrorType.PERFORMANCE, Confidence.SUSPICION);
    }

    @Override
    public void inspect(Review scan) {
        DockerChecks.inspect(scan, DockerChecks.Kind.DEPENDENCIES);
    }
}
