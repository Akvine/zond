package ru.akvine.zond.rules.flow;

import com.github.javaparser.StaticJavaParser;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.expr.Expression;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.List;
import java.util.Map;
import java.util.Set;

import static com.github.javaparser.ast.expr.BinaryExpr.Operator.*;
import static org.assertj.core.api.Assertions.assertThat;
import static ru.akvine.zond.rules.flow.SmtBackend.*;
import static ru.akvine.zond.rules.flow.SmtFormula.*;

public class SmtExamplesPrecisionTest {
    private static final Input INDEX = new Input("index", Kind.INT);
    private static final Input LENGTH = new Input("items", Kind.LENGTH);
    private static final Input BLOCKS = new Input("blocks", Kind.INT);
    private static final Literal ZERO = new Literal(0, false);
    private static final Literal ONE = new Literal(1, false);
    private static final IntegralRange NON_NEGATIVE = IntegralRange.of(0, Integer.MAX_VALUE, false);
    private static final SmtOptions OPTIONS = new SmtOptions(true, 2000, 30, true, true, true);

    @ParameterizedTest
    @ValueSource(ints = {2, 3, 8, 16, 1024})
    public void completeBlocksRequireBothAProofAndAFeasiblePath(int stride) {
        Query query = blockQuery(stride, stride - 1, NON_NEGATIVE, LESS);
        Proof answer = new SmtExamples(query).classify().orElseThrow();
        assertThat(answer.verdict()).isEqualTo(Verdict.ALWAYS);
        assertThat(SmtWitness.verifies(query, answer)).isTrue();
        Query impossible = blockQuery(stride, 0, IntegralRange.constant(Integer.MAX_VALUE, false), LESS);
        assertThat(new SmtExamples(impossible).classify()).isEmpty();
    }

    @Test
    public void weakGuardsAndOffsetsOutsideABlockCannotProveSafety() {
        for (Query query : List.of(
                blockQuery(4, -1, NON_NEGATIVE, LESS),
                blockQuery(4, 4, NON_NEGATIVE, LESS),
                blockQuery(4, 0, NON_NEGATIVE, LESS_EQUALS),
                blockQuery(4, 0, IntegralRange.full(false), LESS))) {
            assertThat(SmtImplications.implies(query, true)).isFalse();
            assertThat(new SmtExamples(query).classify().orElse(Proof.UNKNOWN)).isEqualTo(Proof.UNKNOWN);
        }
    }

    @Test
    public void directLengthGuardCanReuseTheFullPath() {
        Fact guard = fact(new Comparison(INDEX, LESS, LENGTH), INDEX, LENGTH);
        Query query = new Query(List.of(guard), Map.of(INDEX, NON_NEGATIVE, LENGTH, NON_NEGATIVE),
                new InBounds(INDEX, LENGTH));
        assertThat(new SmtExamples(query).classify().orElseThrow().verdict()).isEqualTo(Verdict.ALWAYS);
    }

    @Test
    public void remainderChainFindsBothOutcomesWithoutAssumingThatOneExampleProvesAnything() {
        Input money = new Input("money", Kind.LONG);
        Input remainder = new Input("minor", Kind.LONG);
        Fact assigned = fact(new Comparison(remainder, EQUALS, new Cast("long",
                new Operation(money, REMAINDER, new Literal(100, false)))), money, remainder);
        Fact lower = fact(new Comparison(remainder, GREATER, new Literal(10, false)), remainder);
        Query query = new Query(List.of(assigned, lower),
                Map.of(money, IntegralRange.full(true), remainder, IntegralRange.of(11, 99, true)),
                new Comparison(remainder, LESS, new Literal(20, false)));
        assertThat(new SmtExamples(query).classify()).contains(Proof.UNKNOWN);
        Query oneResult = new Query(query.path(), Map.of(money, IntegralRange.constant(112, true),
                remainder, IntegralRange.of(11, 99, true)), query.goal());
        assertThat(new SmtExamples(oneResult).classify()).isEmpty();
    }

    @Test
    public void onlyAnUnconditionalDivisionCanProveTheDivisorNonZero() {
        Input divisor = new Input("n", Kind.INT);
        Operation quotient = new Operation(ONE, DIVIDE, divisor);
        Comparison goal = new Comparison(divisor, EQUALS, ZERO);
        Map<Input, IntegralRange> domains = Map.of(divisor, IntegralRange.full(false));
        Fact guarded = fact(new Comparison(new Select(goal, ONE, quotient), EQUALS, ONE), divisor);
        Query conditional = new Query(List.of(guarded), domains, goal);
        assertThat(new SmtExamples(conditional).classify()).contains(Proof.UNKNOWN);
        Query direct = new Query(List.of(fact(new Comparison(quotient, EQUALS, ONE), divisor)), domains, goal);
        Proof result = new SmtExamples(direct).classify().orElseThrow();
        assertThat(result.verdict()).isEqualTo(Verdict.NEVER);
        assertThat(SmtWitness.verifies(direct, result)).isTrue();
    }

    @Test
    public void unrelatedContradictionAndInvalidJavaValuesCannotCreateExamples() {
        Fact positive = fact(new Comparison(INDEX, GREATER, ZERO), INDEX);
        Fact negative = fact(new Comparison(INDEX, LESS, ZERO), INDEX);
        Query impossible = new Query(List.of(positive, negative), Map.of(INDEX, IntegralRange.full(false)),
                new Comparison(INDEX, EQUALS, ONE));
        assertThat(new SmtExamples(impossible).classify()).isEmpty();
        for (Input input : List.of(LENGTH, new Input("flag", Kind.FLAG), new Input("ref", Kind.NULLNESS))) {
            Query query = new Query(List.of(), Map.of(input, IntegralRange.full(false)),
                    new Comparison(input, LESS, ZERO));
            assertThat(new SmtWitness().evaluate(query, Map.of(input, -1L))).isEmpty();
            assertThat(new SmtExamples(query).classify()).isEmpty();
        }
    }

    @Test
    public void lengthIsOnlyRequiredForTheBranchWhereItIsRead() {
        Input absent = new Input("items", Kind.NULLNESS);
        Map<Input, IntegralRange> domains = Map.of(absent, IntegralRange.constant(1, false),
                LENGTH, IntegralRange.constant(8, false));
        Comparison lengthTest = new Comparison(LENGTH, EQUALS, new Literal(8, false));
        Query impossible = new Query(List.of(), domains, lengthTest);
        Fact choice = fact(new Choice(List.of(fact(new Comparison(absent, EQUALS, ONE), absent)),
                List.of(fact(lengthTest, LENGTH))), LENGTH, absent);
        Query lazy = new Query(List.of(choice), domains, new Comparison(absent, EQUALS, ONE));
        try (Z3Backend backend = new Z3Backend(OPTIONS)) {
            assertThat(backend.classify(impossible)).isEqualTo(Proof.UNKNOWN);
            Proof reachable = backend.classify(lazy);
            assertThat(reachable.verdict()).isEqualTo(Verdict.ALWAYS);
            assertThat(SmtWitness.verifies(lazy, reachable)).isTrue();
            assertThat(SmtWitness.verifies(impossible, reachable)).isFalse();
        }
    }

    @Test
    public void integerAndFloatingProbesAreIndependentAndUnsupportedInputConsumesNoQuery() {
        MethodDeclaration method = StaticJavaParser.parseMethodDeclaration("double run(){return 1.0 / 0.0;}");
        Expression expr = method.getBody().orElseThrow().getStatement(0).asReturnStmt().getExpression().orElseThrow();
        SmtOptions budget = new SmtOptions(true, 2000, 1, true, true, true);
        try (SmtSession session = new SmtSession(budget)) {
            assertThat(session.violation(method, expr, false)).isEqualTo(Verdict.UNKNOWN);
            assertThat(session.violation(method, expr, true)).isEqualTo(Verdict.ALWAYS);
            assertThat(session.violation(method, expr, false)).isEqualTo(Verdict.UNKNOWN);
        }
    }

    @Test
    public void aNegativeIndexStillRequiresAnExistingArray() {
        Input absent = new Input("items", Kind.NULLNESS);
        Map<Input, IntegralRange> domains = Map.of(INDEX, IntegralRange.of(-1, 0, false),
                LENGTH, IntegralRange.constant(1, false), absent, IntegralRange.of(0, 1, false));
        Fact choice = fact(new Choice(List.of(fact(new Comparison(INDEX, LESS, ZERO), INDEX),
                fact(new Comparison(absent, EQUALS, ONE), absent)),
                List.of(fact(new Comparison(INDEX, EQUALS, ZERO), INDEX),
                        fact(new Comparison(absent, EQUALS, ZERO), absent))), INDEX, absent);
        Query query = new Query(List.of(choice), domains, new InBounds(INDEX, LENGTH));
        Proof invalid = new Proof(Verdict.NEVER, Map.of("index", "-1", "items", "null", "items.length", "1"));
        assertThat(SmtWitness.verifies(query, invalid)).isFalse();
        assertThat(new SmtExamples(query).classify()).isEmpty();
        try (Z3Backend backend = new Z3Backend(OPTIONS)) {
            assertThat(backend.classify(query).verdict()).isEqualTo(Verdict.ALWAYS);
        }
    }

    @Test
    public void rejectedModelIsIncompleteAndCannotPolluteTheNextCall() {
        Fact premise = fact(new Comparison(INDEX, EQUALS, ZERO), INDEX);
        Query query = new Query(List.of(premise), Map.of(INDEX, NON_NEGATIVE),
                new Comparison(INDEX, NOT_EQUALS, ZERO));
        try (Z3Backend backend = new Z3Backend(OPTIONS, (solver, assumptions) -> solver.check())) {
            assertThat(backend.classify(query)).isEqualTo(Proof.UNKNOWN);
            assertThat(backend.incomplete()).isTrue();
            Query clean = new Query(List.of(), query.domains(), new Comparison(INDEX, LESS, ZERO));
            assertThat(backend.classify(clean).verdict()).isEqualTo(Verdict.NEVER);
            assertThat(backend.incomplete()).isFalse();
        }
    }

    @Test
    public void knownNullArrayHasNoReadableLengthEvenWithoutAnExplicitNullFact() {
        MethodDeclaration method = StaticJavaParser.parseMethodDeclaration(
                "int run(int[] items){ return items.length - items.length; }");
        FlowState state = new FlowState();
        state.assign("items", FlowValue.nullValue("null", method));
        Fact goal = fact(new Comparison(new Operation(LENGTH, MINUS, LENGTH), EQUALS, ZERO), LENGTH);
        try (SmtSession session = new SmtSession(OPTIONS)) {
            assertThat(session.prove(method, state, goal)).isEqualTo(Proof.UNKNOWN);
        }
    }

    @Test
    public void buildingTooLargeATheoryIsReportedWithoutChargingSolverBudget() {
        String nested = "if (x > 0) {".repeat(14) + "return 1 / x;" + "}".repeat(14) + "return 0;";
        String sum = "return 1 / (" + "x + ".repeat(55) + "x);";
        try (Z3Backend backend = new Z3Backend(OPTIONS)) {
            for (String code : List.of(nested, sum)) {
                MethodDeclaration method = StaticJavaParser.parseMethodDeclaration("int run(int x) {" + code + "}");
                Expression place = method.findFirst(com.github.javaparser.ast.expr.BinaryExpr.class,
                        binary -> binary.getOperator() == DIVIDE).orElseThrow();
                TheoryProbe probe = backend.probe();
                assertThat(probe.violation(method, place, false)).isEqualTo(Verdict.UNKNOWN);
                assertThat(probe.queried()).isFalse();
                assertThat(probe.incomplete()).isTrue();
                assertThat(probe.constructionLimit()).isTrue();
            }
        }
    }

    @Test
    public void arrayReadOnTheLeftMustCompleteBeforeDivisionIsReachable() {
        try (SmtSession session = new SmtSession(OPTIONS)) {
            for (String left : List.of("a[a.length]", "(i / 0)", "(i % 0)", "a[i]")) {
                MethodDeclaration method = StaticJavaParser.parseMethodDeclaration(
                        "int run(int[] a, int i) { a[i] = 0; return " + left + " / a[i]; }");
                Expression place = method.getBody().orElseThrow().getStatement(1)
                        .asReturnStmt().getExpression().orElseThrow();
                assertThat(session.violation(method, place, false)).as(left)
                        .isEqualTo(left.equals("a[i]") ? Verdict.ALWAYS : Verdict.UNKNOWN);
            }
        }
    }

    private static Fact fact(Condition condition, Input... inputs) {
        return new Fact(condition, Set.of(inputs), 4, true);
    }

    private static Query blockQuery(int stride, int offset, IntegralRange indices,
                                    com.github.javaparser.ast.expr.BinaryExpr.Operator comparison) {
        Literal width = new Literal(stride, false);
        Operation quotient = new Operation(LENGTH, DIVIDE, width);
        Fact count = fact(new Comparison(BLOCKS, EQUALS, new Cast("int", quotient)), BLOCKS, LENGTH);
        Fact guard = fact(new Comparison(INDEX, comparison, BLOCKS), INDEX, BLOCKS);
        Term access = new Operation(new Operation(INDEX, MULTIPLY, width), PLUS, new Literal(offset, false));
        return new Query(List.of(count, guard), Map.of(INDEX, indices, BLOCKS, NON_NEGATIVE, LENGTH, NON_NEGATIVE),
                new InBounds(access, LENGTH));
    }
}
