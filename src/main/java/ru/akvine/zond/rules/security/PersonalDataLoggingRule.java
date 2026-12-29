package ru.akvine.zond.rules.security;

import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.support.privacy.DiagnosticIndex.Group;

@Component
public class PersonalDataLoggingRule extends AbstractDiagnosticRule {
    public PersonalDataLoggingRule() {
        super(RuleCodes.PERSONAL_DATA_LOGGING_RULE_CODE, Group.PERSONAL, ErrorLevel.MAJOR,
                "Ищет открытые адреса почты, телефоны и личные идентификаторы в диагностических записях",
                "Проверьте необходимость записи. Используйте внутренний идентификатор или маску.");
    }
}
