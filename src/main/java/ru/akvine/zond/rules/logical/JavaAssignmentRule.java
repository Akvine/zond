package ru.akvine.zond.rules.logical;

import org.springframework.stereotype.Component;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.support.javaapi.JavaApiChecks;

@Component
public final class JavaAssignmentRule extends AbstractJavaApiRule {
    public JavaAssignmentRule() {
        super(JavaApiChecks.Kind.ASSIGNMENT, RuleCodes.JAVA_ASSIGNMENT_RULE_CODE,
                "Проверяет совместимость типов при присваивании, инициализации и возврате из метода");
    }
}
