package ru.akvine.zond.rules.security;

import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.support.privacy.SensitiveFindings.Group;

@Component
public class EmbeddedEmailRule extends AbstractSensitiveLiteralRule {
    public EmbeddedEmailRule() {
        super(RuleCodes.EMBEDDED_EMAIL_RULE_CODE, Group.EMAIL, ErrorLevel.MAJOR,
                "Ищет встроенные адреса электронной почты с учётом служебных ящиков и примеров",
                "Проверьте назначение адреса. Для тестов используйте example.org, рабочие контакты задавайте в защищённых настройках.");
    }
}
