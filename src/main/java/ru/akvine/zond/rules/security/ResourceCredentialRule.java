package ru.akvine.zond.rules.security;

import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.support.privacy.SensitiveFindings.Group;

@Component
public class ResourceCredentialRule extends AbstractSensitiveLiteralRule {
    public ResourceCredentialRule() {
        super(RuleCodes.RESOURCE_CREDENTIAL_RULE_CODE, Group.SETTING, ErrorLevel.CRITICAL,
                "Ищет секреты в ресурсах приложения, файлах окружения, выгрузках и миграциях",
                "Замените встроенное значение ссылкой на защищённый источник. Для примеров используйте явные заглушки.");
    }
}
