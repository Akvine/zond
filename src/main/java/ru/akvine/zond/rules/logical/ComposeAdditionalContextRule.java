package ru.akvine.zond.rules.logical;

import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.Confidence;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.rules.EnterpriseRule;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.support.Review;
import ru.akvine.zond.rules.support.deployment.ComposeChecks;

@Component
public class ComposeAdditionalContextRule extends EnterpriseRule {
    public ComposeAdditionalContextRule() {
        super(RuleCodes.COMPOSE_ADDITIONAL_CONTEXT_RULE_CODE,
                "Ищет ссылки дополнительных контекстов сборки на отсутствующий сервис или сервис без сборки",
                ErrorLevel.MAJOR, ErrorType.LOGICAL, Confidence.PROBABLE);
    }

    @Override
    public void inspect(Review scan) {
        ComposeChecks.inspect(scan, ComposeChecks.Kind.CONTEXT);
    }
}
