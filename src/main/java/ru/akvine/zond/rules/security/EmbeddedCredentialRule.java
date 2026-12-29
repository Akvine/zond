package ru.akvine.zond.rules.security;

import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.support.privacy.SensitiveFindings.Group;

@Component
public class EmbeddedCredentialRule extends AbstractSensitiveLiteralRule {
    public EmbeddedCredentialRule() {
        super(RuleCodes.EMBEDDED_CREDENTIAL_RULE_CODE, Group.INLINE, ErrorLevel.CRITICAL,
                "Ищет учётные данные в строках, комментариях, адресах, командах и HTTP-заголовках",
                "Передавайте учётные данные отдельно от адреса и загружайте при запуске. Проверьте необходимость отзыва.");
    }
}
