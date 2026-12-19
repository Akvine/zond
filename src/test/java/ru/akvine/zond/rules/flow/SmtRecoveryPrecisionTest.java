package ru.akvine.zond.rules.flow;

import com.microsoft.z3.Solver;
import com.microsoft.z3.Status;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static com.github.javaparser.ast.expr.BinaryExpr.Operator.EQUALS;
import static org.assertj.core.api.Assertions.assertThat;
import static ru.akvine.zond.rules.flow.SmtBackend.Verdict;
import static ru.akvine.zond.rules.flow.SmtFormula.*;

public class SmtRecoveryPrecisionTest {
    @ParameterizedTest
    @CsvSource({"true,1", "true,2", "false,1", "false,2"})
    public void interruptedCheckReleasesBothScopesAndKeepsSubsequentQueriesIndependent(
            boolean incremental, int interruptedCheck) {
        SmtOptions options = new SmtOptions(true, 2000, 30, true, incremental, true);
        List<Solver> checks = new ArrayList<>();
        // Воспроизводим UNKNOWN без зависимости от быстродействия машины.
        try (Z3Backend backend = new Z3Backend(options, (solver, assumptions) -> {
            checks.add(solver);
            return checks.size() == interruptedCheck ? Status.UNKNOWN : solver.check(assumptions);
        })) {
            assertThat(backend.classify(equalsZero(0))).isEqualTo(SmtBackend.Proof.UNKNOWN);
            assertThat(backend.incomplete()).isTrue();
            assertThat(checks).hasSize(interruptedCheck);
            assertThat(checks.getLast().getNumScopes()).isZero();
            assertThat(checks.getLast().getAssertions()).isEmpty();

            SmtBackend.Proof never = backend.classify(equalsZero(42));
            assertThat(never.verdict()).isEqualTo(Verdict.NEVER);
            assertThat(never.example()).containsEntry("value", "42");
            assertThat(backend.incomplete()).isFalse();
            assertThat(backend.classify(equalsZero(0)).verdict()).isEqualTo(Verdict.ALWAYS);
            assertThat(checks).allMatch(solver -> solver.getNumScopes() == 0);
        }
    }

    private static SmtBackend.Query equalsZero(int value) {
        Input input = new Input("value", Kind.INT);
        Comparison goal = new Comparison(input, EQUALS, new Literal(0, false));
        return new SmtBackend.Query(List.of(), Map.of(input, IntegralRange.of(value, value, false)), goal);
    }
}
