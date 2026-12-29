package ru.akvine.zond.rules.security;

import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.support.privacy.DiagnosticIndex.Group;

@Component
public class AuthorizationHeaderLoggingRule extends AbstractDiagnosticRule {
    public AuthorizationHeaderLoggingRule() {
        super(RuleCodes.AUTHORIZATION_HEADER_LOGGING_RULE_CODE, Group.AUTHORIZATION, ErrorLevel.CRITICAL,
                "Ищет значения заголовков Authorization и Proxy-Authorization, попадающие в журнал",
                "Уберите заголовок из записи или замените его признаком наличия авторизации.");
    }
}
