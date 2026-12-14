package ru.akvine.zond.rules.flow;

import com.github.javaparser.StaticJavaParser;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.expr.BinaryExpr;
import com.github.javaparser.ast.expr.Expression;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;

import static com.github.javaparser.ast.expr.BinaryExpr.Operator.*;
import static org.assertj.core.api.Assertions.assertThat;
import static ru.akvine.zond.rules.flow.SmtBackend.*;
import static ru.akvine.zond.rules.flow.SmtFormula.*;

public class WitnessAndSliceTest {
    private static final Input X = new Input("x", Kind.INT);
    private static final Literal ZERO = new Literal(0, false);
    private static final Literal ONE = new Literal(1, false);
    private static final SmtOptions OPTIONS = new SmtOptions(true, 2000, 20, true, true, true);

    @Test
    public void replayUsesJavaOverflowDomainsAndPathConditions() {
        Comparison goal = new Comparison(new Operation(X, PLUS, ONE), LESS, ZERO);
        Fact positive = new Fact(new Comparison(X, GREATER, ZERO), Set.of(X), 2, false);
        Query query = new Query(List.of(positive), Map.of(X, IntegralRange.full(false).excluding(2)), goal);
        assertThat(SmtWitness.verifies(query, new Proof(Verdict.ALWAYS, Map.of("x", "2147483647")))).isTrue();
        assertThat(SmtWitness.verifies(query, new Proof(Verdict.ALWAYS, Map.of("x", "1")))).isFalse();
        assertThat(SmtWitness.verifies(query, new Proof(Verdict.NEVER, Map.of("x", "1")))).isTrue();
        assertThat(SmtWitness.verifies(query, new Proof(Verdict.NEVER, Map.of("x", "-1")))).isFalse();
        assertThat(SmtWitness.verifies(query, new Proof(Verdict.NEVER, Map.of("x", "2")))).isFalse();
        assertThat(SmtWitness.verifies(query, new Proof(Verdict.ALWAYS, Map.of()))).isFalse();
    }

    @Test
    public void replayEvaluatesOnlyTheSelectedArmAndRejectsAnExecutedDivisionByZero() {
        Comparison isZero = new Comparison(X, EQUALS, ZERO);
        Operation quotient = new Operation(ONE, DIVIDE, X);
        Select safe = new Select(isZero, new Cast("char", new Literal(-1, false)), quotient);
        Map<Input, IntegralRange> domains = Map.of(X, IntegralRange.full(false));
        Query legal = new Query(List.of(), domains, new Comparison(safe, EQUALS, new Literal(65535, false)));
        Query invalid = new Query(List.of(), domains, new Comparison(quotient, EQUALS, ZERO));
        Proof witness = new Proof(Verdict.ALWAYS, Map.of("x", "0"));
        assertThat(SmtWitness.verifies(legal, witness)).isTrue();
        assertThat(SmtWitness.verifies(invalid, witness)).isFalse();
    }

    @Test
    public void unrelatedContradictionCannotProveAnErrorOnAnUnreachablePath() {
        MethodDeclaration method = StaticJavaParser.parseMethodDeclaration("int run(int x, int y) { return x; }");
        FlowState state = new FlowState();
        state.assign("x", FlowValue.number(0, 0));
        state.assign("y", FlowValue.number(1, 1));
        Fact goal = SmtFormula.zero(StaticJavaParser.parseExpression("x & 1"), Map.of("x", "int"));
        Fact impossible = SmtFormula.zero(StaticJavaParser.parseExpression("y & 1"), Map.of("y", "int"));
        try (SmtSession session = new SmtSession(OPTIONS)) {
            assertThat(session.prove(method, state, goal).verdict()).isEqualTo(Verdict.ALWAYS);
            state.smt = state.smt.assume(impossible);
            assertThat(session.prove(method, state, goal).verdict()).isEqualTo(Verdict.UNKNOWN);
        }
    }

    @Test
    public void backwardSliceEliminatesOnlyDeadScalarComputations() {
        try (Z3Backend backend = new Z3Backend(OPTIONS)) {
            assertThat(probe(backend, "long trace = pos + 7L; data[pos] = 0;")).isEqualTo(Verdict.ALWAYS);
            assertThat(probe(backend, "long trace = pos + 7L; data[pos] = 1;")).isEqualTo(Verdict.NEVER);
            assertThat(probe(backend, "long trace = 1 / pos; data[pos] = 0;")).isEqualTo(Verdict.UNKNOWN);
            assertThat(probe(backend, "data[pos] = 0; other[pos] = 1;")).isEqualTo(Verdict.UNKNOWN);
            assertThat(probe(backend, "data[pos] = 0; update(data);")).isEqualTo(Verdict.UNKNOWN);
        }
    }

    public Verdict probe(Z3Backend backend, String statements) {
        MethodDeclaration method = StaticJavaParser.parseMethodDeclaration("""
                int read(int[] data, int[] other, int pos) {
                    %s
                    return 1 / data[pos];
                }
                """.formatted(statements));
        Expression goal = method.getBody().orElseThrow().getStatements().getLast().orElseThrow()
                .asReturnStmt().getExpression().orElseThrow();
        return backend.probe().violation(method, goal, false);
    }

    @Test
    public void maskedShiftDistancesAndMixedSignsRetainAllFeasibleJavaResults() {
        IntegralRange signed = IntegralRange.full(false);
        assertThat(signed.arithmetic(UNSIGNED_RIGHT_SHIFT, IntegralRange.constant(-1, true)))
                .isEqualTo(IntegralRange.of(0, 1, false));
        assertThat(signed.arithmetic(SIGNED_RIGHT_SHIFT, IntegralRange.constant(63, false)))
                .isEqualTo(IntegralRange.of(-1, 0, false));
        assertThat(signed.arithmetic(LEFT_SHIFT, IntegralRange.constant(32, false))).isEqualTo(signed);
        assertThat(IntegralRange.of(-3, 5, true).arithmetic(UNSIGNED_RIGHT_SHIFT, IntegralRange.constant(1, false)))
                .isEqualTo(IntegralRange.of(0, 2, true).union(IntegralRange.of(Long.MAX_VALUE - 1, Long.MAX_VALUE, true)));
        assertThat(signed.arithmetic(BINARY_OR, IntegralRange.constant(1, false)).contains(0)).isFalse();
        assertThat(signed.arithmetic(BINARY_OR, IntegralRange.of(0, 1, false)).contains(0)).isTrue();
        assertThat(IntegralRange.of(3, 9, false).arithmetic(XOR, IntegralRange.constant(-1, false)))
                .isEqualTo(IntegralRange.of(-10, -4, false));
        for (BinaryExpr.Operator op : List.of(LEFT_SHIFT, SIGNED_RIGHT_SHIFT, UNSIGNED_RIGHT_SHIFT)) {
            IntegralRange range = IntegralRange.of(-7, 11, false).arithmetic(op, IntegralRange.of(30, 34, true));
            for (int value = -7; value <= 11; value++) {
                for (int distance = 30; distance <= 34; distance++) {
                    int actual = switch (op) {
                        case LEFT_SHIFT -> value << distance;
                        case SIGNED_RIGHT_SHIFT -> value >> distance;
                        default -> value >>> distance;
                    };
                    assertThat(range.contains(actual)).isTrue();
                }
            }
        }
    }
}
