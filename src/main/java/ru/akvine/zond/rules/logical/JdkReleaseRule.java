package ru.akvine.zond.rules.logical;

import org.springframework.stereotype.Component;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.support.javaapi.JavaApiChecks;

@Component
public final class JdkReleaseRule extends AbstractJavaApiRule {
    public JdkReleaseRule() {
        super(JavaApiChecks.Kind.RELEASE, RuleCodes.JDK_RELEASE_RULE_CODE,
                "Проверяет доступность API по версии Java, явно заданной для компиляции модуля");
    }
}
