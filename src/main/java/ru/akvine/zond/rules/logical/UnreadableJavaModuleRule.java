package ru.akvine.zond.rules.logical;

import org.springframework.stereotype.Component;
import ru.akvine.zond.enums.Confidence;
import ru.akvine.zond.enums.ErrorLevel;
import ru.akvine.zond.enums.ErrorType;
import ru.akvine.zond.rules.EnterpriseRule;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.support.Review;
import ru.akvine.zond.rules.support.jpms.ModuleChecks;

@Component
public class UnreadableJavaModuleRule extends EnterpriseRule {
    public UnreadableJavaModuleRule() {
        super(RuleCodes.UNREADABLE_JAVA_MODULE_RULE_CODE,
                "Проверяет доступность модуля через прямые и транзитивные requires",
                ErrorLevel.MAJOR, ErrorType.LOGICAL, Confidence.PROBABLE);
    }

    @Override
    public void inspect(Review scan) {
        ModuleChecks.inspect(scan, ModuleChecks.Kind.READS);
    }
}
