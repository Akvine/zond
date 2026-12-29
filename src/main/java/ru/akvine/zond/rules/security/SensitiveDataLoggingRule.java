package ru.akvine.zond.rules.security;

import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.support.privacy.DiagnosticIndex.Group;

@Component
public class SensitiveDataLoggingRule extends AbstractDiagnosticRule {
    public SensitiveDataLoggingRule() {
        super(RuleCodes.SENSITIVE_DATA_LOGGING_RULE_CODE, Group.SECRET, ErrorLevel.CRITICAL,
                "Ищет пароли, токены, одноразовые коды и данные карт в логах, консоли и диагностическом контексте",
                "Уберите значение из записи или маскируйте его перед выводом.");
    }
}
