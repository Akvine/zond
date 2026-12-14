package ru.akvine.zond.rules;

import static org.assertj.core.api.Assertions.assertThat;

import static ru.akvine.zond.rules.flow.FlowAnalysis.Kind.*;

import org.junit.jupiter.api.Test;
import org.springframework.mock.env.MockEnvironment;

import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.rules.flow.FlowAnalysis;
import ru.akvine.zond.rules.flow.FlowAnalysis.Located;
import ru.akvine.zond.rules.flow.SmtOptions;
import ru.akvine.zond.rules.logical.DivisionByZeroRule;

import java.util.List;
import java.util.Map;
import java.util.Set;

class SmtAnalysisTest {
    private static final String SYSTEM = """
            int system(int x, int y) {
                if (x < 0 || x > 100 || y < 0 || y > 100) return 0;
                if (x + y == 10 && x - y == 2) return 100 / (x - 6);
                return 0;
            }
            """;
    private static final SmtOptions ON = new SmtOptions(true, 2000, 30, true, true, true);

    private List<SourceFile> project(String methods) {
        return RuleTests.project(Map.of("Sample.java", "import java.util.*; class Sample {\n" + methods + "}"));
    }

    private List<Integer> lines(String methods, FlowAnalysis.Kind kind) {
        return FlowAnalysis.of(project(methods), ON).findings(Set.of(kind)).stream()
                .map(f -> f.finding().node().getBegin().orElseThrow().line - 1).sorted().toList();
    }

    @Test
    public void linearSystemRequiresBothSatisfiabilityAndImpossibilityOfASafeExecution() {
        List<SourceFile> sources = project(SYSTEM + """
                int wrapped(int x, int y) {
                    if (x + y == 10 && x - y == 2) return 100 / (x - 6);
                    return 0;
                }
                """);
        // Также подходит x = Integer.MIN_VALUE + 6 и y = Integer.MIN_VALUE + 4.
        List<Located> errors = FlowAnalysis.of(sources, ON).findings(Set.of(DIVISION_BY_ZERO));
        assertThat(errors).hasSize(1);
        assertThat(errors.getFirst().finding().message()).contains("SMT", "x = 6", "y = 4");
        assertThat(errors.getFirst().finding().node().getBegin().orElseThrow().line).isEqualTo(4);
    }

    @Test
    public void optionsSeparateCachedScansAndCanHideCounterexamples() {
        List<SourceFile> sources = project(SYSTEM);
        MockEnvironment off = new MockEnvironment().withProperty("zond.smt.enabled", "false");
        AbstractFlowRule rule = new DivisionByZeroRule();
        rule.configureSmt(off);
        // Линейная система теперь решается также без Z3. Побитовая формула требует SMT.
        assertThat(rule.checkProject(sources)).singleElement().satisfies(v ->
                assertThat(v.message()).doesNotContain("SMT"));
        List<SourceFile> bits = project("int bits(int x, int y) { return 1/((x^y)^(y^x)); }");
        assertThat(rule.checkProject(bits)).isEmpty();
        MockEnvironment env = new MockEnvironment().withProperty("zond.smt.timeout-ms", "2000")
                .withProperty("zond.smt.max-queries-per-method", "25")
                .withProperty("zond.smt.incremental", "false")
                .withProperty("zond.smt.cache.enabled", "false")
                .withProperty("zond.smt.counterexamples", "false");
        rule.configureSmt(env);
        assertThat(SmtOptions.from(env)).isEqualTo(new SmtOptions(true, 2000, 25, false, false, false));
        assertThat(rule.checkProject(sources)).singleElement().satisfies(v ->
                assertThat(v.message()).contains("SMT").doesNotContain("x = 6", "y = 4"));
        assertThat(rule.checkProject(bits)).singleElement().satisfies(v ->
                assertThat(v.message()).contains("SMT"));
        assertThat(FlowAnalysis.of(sources, ON)).isSameAs(FlowAnalysis.of(sources, ON));
    }

    @Test
    public void infeasibleBranchDoesNotGenerateADivisionFinding() {
        String code = """
                int f(int n, int m) {
                    if (n + m == 7 && (n ^ m) == 0) return 1 / 0;
                    return 0;
                }
                """;
        assertThat(lines(code, DIVISION_BY_ZERO)).isEmpty();
        assertThat(lines(code, CONSTANT_CONDITION)).containsExactly(2);
    }

    @Test
    public void definitionsAndGuardsAreInvalidatedOnAssignmentAndAtJoins() {
        assertThat(lines("""
                int f(int a,int b) { int sum = a+b; if (sum == 5) return 1/(a+b-5); return 0; }
                int g(int a,int b) { int sum = a+b; a++; if (sum == 5) return 1/(a+b-5); return 0; }
                int h(int a,int b) { if(a+b != 7) return 0; b=0; return 1/(a+b-7); }
                int branch(int x,int y,boolean flag) { if(flag && x+y != 2) return 0; return 1/(x+y-2); }
                int changed(int a,int b) { if (a+b++ == 0) return 1/(a+b); return 0; }
                """, DIVISION_BY_ZERO)).containsExactly(1);
    }

    @Test
    public void shiftsCastsRemainderAndLongArithmeticFollowJava() {
        assertThat(lines("""
                int f(int n) { if ((n & 3) == 0) return 1/(n%4); return 0; }
                int g(int n) { if (n < 0) return 1/((n >>> 63)-1); return 0; }
                long h(long x, long y) { if (x+y == -1L) return 1L/(x+y+1L); return 0; }
                int c(int x) { if ((byte)x == -1) return 1/((x & 255)-255); return 0; }
                int d(int x) { if ((char)x == 65535) return 1/((x & 65535)-65535); return 0; }
                int safe(int n) { if (n < 0) return 1/(n >>> 31); return 0; }
                int wrap(int n) { if (n * 2 == 8) return 1/(n-4); return 0; }
                """, DIVISION_BY_ZERO)).containsExactly(1, 2, 3, 4, 5);
    }

    @Test
    public void indexProofHandlesConstantAndSymbolicSizes() {
        assertThat(lines("""
                int f(int x,int y) { int[] a = new int[10]; if (x+y == 20) return a[x+y]; return 0; }
                int g(int x,int y) { if (x+y == 2) return List.of(1,2).get(x+y); return 0; }
                int h(int x,int y,int[] a) { if (x+y == a.length) return a[x+y]; return 0; }
                int good(int x,int y) { if (x+y == 1) return List.of(1,2).get(x+y); return 0; }
                int change(int x,int y,int[] a) { if (x+y == a.length) { a = new int[10]; return a[x+y]; } return 0; }
                """, INDEX_OUT_OF_BOUNDS)).containsExactly(1, 2, 3);
    }

    @Test
    public void disjunctionsPreserveNullnessAndArithmeticRelations() {
        String code = """
                int f(int x, int y, String s) {
                    if ((x+y == 4 && s == null) || (x+y == 6 && s != null)) {
                        if (x+y == 4) return s.length();
                        return s.length();
                    }
                    return 0;
                }
                """;
        assertThat(lines(code, NULL_DEREFERENCE)).containsExactly(3);
        assertThat(lines(code, POSSIBLE_NULL_DEREFERENCE)).isEmpty();
    }

    @Test
    public void savedBooleanIsLinkedToTheValuesAtItsDefinition() {
        assertThat(lines("""
                int bad(int a, int b) { boolean ok=a+b==0; if (ok) return 1/(a+b); return 0; }
                int safe(int a, int b) { boolean ok=a+b==0; a++; if (ok) return 1/(a+b); return 0; }
                int replaced(int a,int b,boolean x) { boolean ok=a+b==0; ok=x; if (ok) return 1/(a+b); return 0; }
                int limit(int a, int b) { if (a+b==Integer.MAX_VALUE) return 1/(a+b+1-Integer.MIN_VALUE); return 0; }
                """, DIVISION_BY_ZERO)).containsExactly(1, 4);
    }

    @Test
    public void unsupportedOrMutableValuesCannotBecomeProofs() {
        assertThat(lines("""
                int field;
                int f(int x,int y) { if (x+field==y) { refresh(); return 1/(x+field-y); } return 0; }
                int effect(int n) { if (next()+n == 0) return 1/(next()+n); return 0; }
                double floating(double d) { if (d == 0) return 1/d; return d; }
                int plain(int n) { if(n == 0) return 1/n; return 0; }
                """, DIVISION_BY_ZERO)).containsExactly(5);
    }
}
