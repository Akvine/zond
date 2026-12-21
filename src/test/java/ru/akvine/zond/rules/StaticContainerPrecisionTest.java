package ru.akvine.zond.rules;

import org.junit.jupiter.api.Test;
import ru.akvine.zond.rules.codesmell.ConstantInterfaceRule;
import ru.akvine.zond.rules.codesmell.UtilityClassConstructorRule;

import static org.assertj.core.api.Assertions.assertThat;

public class StaticContainerPrecisionTest {
    @Test
    public void roleMetadataAndInheritedBehaviorAreContracts() {
        String code = """
                import io.jmix.security.role.annotation.ResourceRole;
                @ResourceRole(code = Admin.CODE) interface Admin { String CODE = "admin"; }
                @io.jmix.security.role.annotation.RowLevelRole(code = User.CODE)
                interface User { String CODE = "user"; }
                interface Task extends Runnable { String TYPE = "job"; }
                interface Values { int SIZE = 1; }
                """;
        ConstantInterfaceRule rule = new ConstantInterfaceRule();
        assertThat(RuleTests.lines(rule, code)).containsExactly(6);
        assertThat(RuleTests.lines(rule, code.replace("io.jmix.security.role.annotation", "custom")))
                .containsExactly(2, 3, 6);
    }

    @Test
    public void instanceInitializersAndNonStaticMembersNeedAnInstance() {
        assertThat(RuleTests.lines(new UtilityClassConstructorRule(), """
                class Owner { class Part {} static void prepare() {} }
                class Runner { { start(); } static void start() {} }
                class Tools { interface Callback {} static void call() {} }
                class MathTools { static class Point {} static int square(int i) { return i * i; } }
                """)).containsExactly(3, 4);
    }
}
