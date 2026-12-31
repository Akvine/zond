package ru.akvine.zond.rules.logical;

import org.springframework.stereotype.Component;
import ru.akvine.zond.rules.RuleCodes;
import ru.akvine.zond.rules.support.javaapi.JavaApiChecks;

@Component
public final class JdkInvocationRule extends AbstractJavaApiRule {
    public JdkInvocationRule() {
        super(JavaApiChecks.Kind.INVOCATION, RuleCodes.JDK_INVOCATION_RULE_CODE,
                "Ищет невозможные вызовы методов и конструкторов JDK с учётом перегрузок и типов аргументов");
    }
}
