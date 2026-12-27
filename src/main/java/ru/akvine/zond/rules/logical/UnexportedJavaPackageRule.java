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
public class UnexportedJavaPackageRule extends EnterpriseRule {
    public UnexportedJavaPackageRule() {
        super(RuleCodes.UNEXPORTED_JAVA_PACKAGE_RULE_CODE,
                "Ищет обращения к пакетам, которые модуль не экспортирует потребителю",
                ErrorLevel.MAJOR, ErrorType.LOGICAL, Confidence.PROBABLE);
    }

    @Override
    public void inspect(Review scan) {
        ModuleChecks.inspect(scan, ModuleChecks.Kind.ACCESS);
    }
}
