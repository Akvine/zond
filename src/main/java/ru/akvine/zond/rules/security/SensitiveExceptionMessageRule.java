package ru.akvine.zond.rules.security;

import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.support.privacy.DiagnosticIndex.Group;

@Component
public class SensitiveExceptionMessageRule extends AbstractDiagnosticRule {
    public SensitiveExceptionMessageRule() {
        super(RuleCodes.SENSITIVE_EXCEPTION_MESSAGE_RULE_CODE, Group.EXCEPTION, ErrorLevel.MAJOR,
                "Ищет секреты и персональные данные в сообщениях исключений и проверок аргументов",
                "Передавайте код ошибки без исходного значения. Сообщение может попасть в лог или ответ клиенту.");
    }
}
