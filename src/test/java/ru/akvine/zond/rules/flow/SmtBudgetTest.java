package ru.akvine.zond.rules.flow;

import com.github.javaparser.StaticJavaParser;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.microsoft.z3.Status;
import org.junit.jupiter.api.Test;
import org.springframework.mock.env.MockEnvironment;

import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static ru.akvine.zond.rules.flow.SmtBackend.Verdict;

public class SmtBudgetTest {
    private static final SmtOptions OPTIONS = new SmtOptions(true, 2000, 3, true, true, true);
    private final MethodDeclaration method = StaticJavaParser.parseMethodDeclaration("int input(int x){ return x; }");
    private final SmtFormula.Fact goal = SmtFormula.zero(StaticJavaParser.parseExpression("x & 1"), Map.of("x","int"));

    @Test
    public void pressureIsLocalToOneMethodAndRecovers() {
        SmtBudget budget = new SmtBudget(SmtOptions.DEFAULT);
        int shortCheck = budget.allowance(4, false);
        assertThat(shortCheck).isLessThan(budget.allowance(70, false));
        budget.completed(1L, true, shortCheck);
        assertThat(budget.retry(shortCheck)).isTrue();
        assertThat(budget.allowance(4, false)).isEqualTo(100);
        assertThat(new SmtBudget(SmtOptions.DEFAULT).allowance(4, false)).isEqualTo(shortCheck);
        budget.completed(10L, false, 100);
        budget.completed(10L, false, 100);
        assertThat(budget.allowance(4, false)).isEqualTo(shortCheck);
    }

    @Test
    public void reservesTimeForAnActualFailureWhenProbingAnOrdinaryBranch() {
        SmtBudget budget = new SmtBudget(SmtOptions.from(new MockEnvironment()
                .withProperty("zond.smt.method-timeout-ms", "120")));
        assertThat(budget.allowance(100, false, SmtBudget.Priority.PATH)).isEqualTo(30);
        assertThat(budget.allowance(4, false, SmtBudget.Priority.RUNTIME_ERROR)).isEqualTo(60);
        budget.completed(TimeUnit.MILLISECONDS.toNanos(18), false, 30);
        assertThat(budget.allowance(100, false, SmtBudget.Priority.PATH)).isEqualTo(25);
        assertThat(budget.allowance(4, false, SmtBudget.Priority.RUNTIME_ERROR)).isEqualTo(51);
        assertThat(budget.allowance(4, true, SmtBudget.Priority.PATH)).isEqualTo(51);
    }

    @Test
    public void methodCeilingIsSeparateFromPerCheckTimeout() {
        MockEnvironment env = new MockEnvironment().withProperty("zond.smt.method-timeout-ms", "80")
                .withProperty("zond.smt.adaptive", "false");
        SmtBudget budget = new SmtBudget(SmtOptions.from(env));
        assertThat(budget.allowance(100, false)).isEqualTo(40);
        budget.completed(TimeUnit.MILLISECONDS.toNanos(60), true, 40);
        assertThat(budget.allowance(100, false)).isEqualTo(10);
        assertThat(budget.retry(10)).isFalse();
        budget.completed(TimeUnit.MILLISECONDS.toNanos(20), false, 10);
        assertThat(budget.available()).isFalse();
        assertThat(budget.reason()).contains("времени");
        assertThat(budget.allowance(1, false)).isZero();
        assertThatThrownBy(() -> SmtOptions.from(env.withProperty("zond.smt.method-timeout-ms","-1")))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    public void oneRetryIsChargedAndOnlyACompleteProofIsCached() {
        FlowState state = new FlowState();
        state.assign("x", FlowValue.number(2, 2));
        AtomicInteger checks = new AtomicInteger();
        try (SmtSession session = new SmtSession(OPTIONS, () -> new Z3Backend(OPTIONS,
                (solver, assumptions) -> checks.incrementAndGet() == 1 ? Status.UNKNOWN : solver.check(assumptions)))) {
            assertThat(session.prove(method, state, goal).verdict()).isEqualTo(Verdict.ALWAYS);
            assertThat(session.prove(method, state, goal).verdict()).isEqualTo(Verdict.ALWAYS);
            assertThat(session.budget(method).used()).isEqualTo(2);
            assertThat(checks).hasValue(3);
        }
    }

    @Test
    public void rejectedOrExhaustedWorkNeverBecomesACachedAnswer() {
        FlowState state = new FlowState();
        state.assign("x", FlowValue.number(1, 1));
        AtomicInteger checks = new AtomicInteger();
        try (SmtSession session = new SmtSession(OPTIONS, () -> new Z3Backend(OPTIONS,
                (solver, assumptions) -> checks.incrementAndGet() <= 2 ? Status.UNKNOWN : solver.check(assumptions)))) {
            assertThat(session.prove(method, state, goal).verdict()).isEqualTo(Verdict.UNKNOWN);
            assertThat(session.budget(method).used()).isEqualTo(2);
            assertThat(session.prove(method, state, goal).verdict()).isEqualTo(Verdict.NEVER);
            assertThat(session.budget(method).available()).isFalse();
            state.assign("x", FlowValue.number(2, 2));
            assertThat(session.prove(method, state, goal).verdict()).isEqualTo(Verdict.UNKNOWN);
            assertThat(session.budget(method.clone()).available()).isTrue();
        }
    }
}
