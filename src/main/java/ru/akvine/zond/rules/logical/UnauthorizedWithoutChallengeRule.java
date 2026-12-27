package ru.akvine.zond.rules.logical;

import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.Confidence;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.rules.EnterpriseRule;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.support.Review;
import ru.akvine.zond.rules.support.web.ResponseContracts;

@Component
public class UnauthorizedWithoutChallengeRule extends EnterpriseRule {
    public UnauthorizedWithoutChallengeRule() {
        super(RuleCodes.UNAUTHORIZED_WITHOUT_CHALLENGE_RULE_CODE,
                "В ответе 401 не виден заголовок WWW-Authenticate с описанием способа аутентификации",
                ErrorLevel.MAJOR, ErrorType.LOGICAL, Confidence.SUSPICION);
    }

    @Override
    public void inspect(Review scan) {
        ResponseContracts.inspect(scan, ResponseContracts.Kind.CHALLENGE);
    }
}
