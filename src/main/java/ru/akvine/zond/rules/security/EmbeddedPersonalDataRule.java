package ru.akvine.zond.rules.security;

import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.support.privacy.SensitiveFindings.Group;

@Component
public class EmbeddedPersonalDataRule extends AbstractSensitiveLiteralRule {
    public EmbeddedPersonalDataRule() {
        super(RuleCodes.EMBEDDED_PERSONAL_DATA_RULE_CODE, Group.IDENTIFIER, ErrorLevel.MAJOR,
                "Сверяет назначение поля и формат телефона, реквизитов карты или личного документа",
                "Проверьте происхождение данных. Реальные идентификаторы замените обезличенными примерами.");
    }
}
