package ru.akvine.zond.rules.resources;

import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.Confidence;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.rules.EnterpriseRule;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.support.Review;
import ru.akvine.zond.rules.support.deployment.KubeResources;

@Component
public class MissingJavaMemoryLimitRule extends EnterpriseRule {
    public MissingJavaMemoryLimitRule() {
        super(RuleCodes.MISSING_JAVA_MEMORY_LIMIT_RULE_CODE,
                "Для JVM с настроенной кучей отсутствует ограничение памяти в манифесте",
                ErrorLevel.MAJOR, ErrorType.RESOURCE, Confidence.SUSPICION);
    }

    @Override
    public void inspect(Review scan) {
        KubeResources.inspect(scan, KubeResources.Kind.MEMORY);
    }
}
