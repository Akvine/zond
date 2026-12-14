package ru.akvine.zond.rules;

import static org.assertj.core.api.Assertions.assertThat;

import static ru.akvine.zond.rules.flow.FlowAnalysis.Kind.*;

import com.github.javaparser.ast.body.MethodDeclaration;

import org.junit.jupiter.api.Test;

import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.rules.flow.FlowAnalysis;
import ru.akvine.zond.rules.flow.FlowAnalysis.Kind;
import ru.akvine.zond.rules.flow.FlowInterpreter;
import ru.akvine.zond.rules.flow.FlowSummary;
import ru.akvine.zond.rules.flow.FlowValue;
import ru.akvine.zond.rules.flow.SmtOptions;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

class AdvancedPrecisionTest {
    private List<Integer> lines(Kind kind, String code) {
        List<SourceFile> sources = RuleTests.project(Map.of("Sample.java", "import java.util.*; class Sample {\n" + code + "}"));
        return FlowAnalysis.of(sources, new SmtOptions(true, 2000, 30, true, true, true)).findings(Set.of(kind)).stream()
                .map(f -> f.finding().node().getBegin().orElseThrow().line - 1).sorted().toList();
    }

    @Test
    public void transfersPredicatesArgumentsAndSsaVersions() {
        assertThat(lines(DIVISION_BY_ZERO, """
                private static int sum(int x, int y) { int copy = x; x++; copy += y; return copy; }
                private static boolean ten(int x, int y) { return x + y == 10; }
                private static int div(int x, int y) { return 100 / (x + y - 10); }
                int call(int x, int y) { if (x + y == 10) return 100 / (sum(x, y) - 10); return 0; }
                int pred(int x, int y) { if (ten(x, y)) return 100 / (x + y - 10); return 0; }
                int nested(int x, int y) { if (x + y == 10) return div(x, y); return 0; }
                int safe(int x, int y) { if (ten(x, y)) return 100 / (sum(x, y) - 9); return 0; }
                int changed(int x, int y) { if (ten(x, y)) { x++; return div(x,y); } return 0; }
                """)).containsExactly(4, 5, 6);
    }

    @Test
    public void arrayCellsFollowAliasesAndRememberStoredVersions() {
        assertThat(lines(DIVISION_BY_ZERO, """
                int symbolic(int x) { int[] a = {x, x}; return 1 / (a[0] - x); }
                int alias() { int[] a = {1, 2}; int[] b = a; b[1] = 0; return 5 / a[1]; }
                int zero() { int[] a = new int[2]; return 1 / a[0]; }
                int ok(int x) { int[] a = {x, 1}; int[] b = a; b[0] = x + 1; return 1 / (a[0] - x); }
                int changed(int x) { int[] a = {x}; x++; return 1 / (a[0] - x); }
                int maybe(int i) { int[] a = {0, 0}; a[i] = 1; return 1 / a[0]; }
                int inc() { int[] a = {0}; a[0]++; return 1 / a[0]; }
                """)).containsExactly(1, 2, 3);
    }

    @Test
    public void distinctInstancesAndLinkedFields() {
        assertThat(lines(DIVISION_BY_ZERO, """
                static final class Box { int value; Box next; int get() { return value; } }
                int bad() { Box b = new Box(); Box c = new Box(); b.value=0; c.value=1; return 1 / b.get(); }
                int ok() { Box b = new Box(); Box c = new Box(); b.value=0; c.value=1; return 1 / c.get(); }
                int deep(Box b, Box c) { b.next=c; c.value=0; b.value=2; return 1 / b.next.value; }
                int rebound(Box b, Box c) { b.next=c; b.next.value=0; b.next=new Box(); b.next.value=1; return 1 / c.value; }
                int safe(Box b, Box c) { b.next=c; c.value=0; b.next.value=1; return 1 / c.value; }
                """)).containsExactly(2, 4, 5);
    }

    @Test
    public void constructorAndMethodEffectsFollowReceiver() {
        assertThat(lines(DIVISION_BY_ZERO, """
                static final class Box {
                    int n; Box(int n) { this.n=n; } void change(int n) { this.n=n; } int read() { return n; }
                }
                int bad() { Box b = new Box(0); return 1 / b.read(); }
                int ok() { Box b = new Box(1); return 1 / b.read(); }
                int write() { Box b = new Box(1); Box other=b; other.change(0); return 1 / b.read(); }
                int safe() { Box b = new Box(0); b.change(1); return 1 / b.read(); }
                """)).containsExactly(4, 6);
    }

    @Test
    public void propagatesTypedExceptionalExitsThroughCalls() {
        assertThat(lines(DIVISION_BY_ZERO, """
                private static void guard(int n) { if (n == 0) throw new IllegalArgumentException(); }
                private static void outer(int n) { guard(n); }
                int test(int d) {
                    try { outer(d); return 10 / d; }
                    catch (IllegalStateException ex) { return 0; }
                    catch (IllegalArgumentException ex) { return 10 / d; }
                }
                static final class Box { int value; }
                private static void fail(Box b) { b.value = 0; throw new IllegalStateException(); }
                int field(Box b) {
                    b.value = 1;
                    try { fail(b); } catch (IllegalStateException ex) { return 10 / b.value; }
                    return 0;
                }
                """)).containsExactly(6, 12);
    }

    @Test
    public void inductionRespectsStrideBreakAndOverflow() {
        assertThat(lines(DIVISION_BY_ZERO, """
                int up() { int i=0; for (;i<10;i+=3) {} return 1 / (i-12); }
                int down() { int i=11; while(i>=2) { i-=3; } return 1 / (i+1); }
                int dynamic(int n) { if(n<0) return 1; int i=0; while(i<n) i++; return 1 / (n-i); }
                int stopped(boolean b) { int i=0; for (;i<10;i+=3) { if(b) break; } return 1 / (i-12); }
                int modified() { int i=0; for (;i<10;i+=3) { i++; } return 1 / (i-12+1); }
                int wrap() { int i=2147483646; for(;i<2147483647;i+=2) { if(i<0) break; } return 1/(i+2147483647); }
                """)).containsExactly(1, 2, 3);
    }

    @Test
    public void distinguishesFloatingArithmeticFromIntegralDivision() {
        String code = """
                double nan() { return 0d / 0.0; }
                double inf(double n) { double z = -0d; return n / z; }
                float overflow() { return Float.MAX_VALUE * 2; }
                double invalid() { return Math.sqrt(-1.0); }
                double ok() { return 2.0 / 3; }
                double unknown(double x) { return 1.0 / x; }
                boolean check() { return Double.isNaN(0d / 0d); }
                double widened() { return Float.MAX_VALUE * 2d; }
                double guard(double x) { if (Double.isFinite(x) && Double.isNaN(x)) return 1d / 0d; return x; }
                """;
        assertThat(lines(NON_FINITE_ARITHMETIC, code)).containsExactly(1, 2, 3, 4);
        assertThat(lines(DIVISION_BY_ZERO, code)).isEmpty();
    }

    @Test
    public void passesFloatingValuesThroughCallsAndPreservesSignedZero() {
        assertThat(lines(DIVISION_BY_ZERO, """
                private static double reciprocal(double x) { return 1d / x; }
                int negative() { return reciprocal(-0.0) < 0 ? 1 / (int) Double.NaN : 1; }
                int positive() { return reciprocal(+0.0) < 0 ? 1 / 0 : 1; }
                int rounded() { float f = 16777216f; return 1 / (int) ((f + 1f) - f); }
                int ordered() { return Double.NaN == Double.NaN ? 1 / 0 : 1; }
                """)).containsExactly(2, 4);
    }

    @Test
    public void projectsExpressionsAndHeapContentsIntoCallee() {
        assertThat(lines(DIVISION_BY_ZERO, """
                private static int div(int n) { return 100 / (n - 10); }
                private static int read(int[] data, int n) { return 1 / (data[0] - n); }
                int sum(int x, int y) { if (x + y == 10) return div(x + y); return 0; }
                int cell(int x) { int[] a = {x}; return read(a, x); }
                int changed(int x) { int[] a = {x}; x++; return read(a, x); }
                int safe(int x, int y) { if (x + y == 10) return div(x + y + 1); return 0; }
                """)).containsExactly(3, 4);
    }

    @Test
    public void preservesAliasesAndCyclesAcrossArguments() {
        assertThat(lines(DIVISION_BY_ZERO, """
                static final class Box { Box next; int n; }
                private static int linked(Box b) { return 1 / b.next.n; }
                private static int update(Box a, Box b) { b.n=1; return 1/a.n; }
                private static void set(Box b) { b.next.n = 1; }
                int deep(Box b, Box c) { b.next=c; c.n=0; return linked(b); }
                int cycle(Box b) { b.next=b; b.n=0; return linked(b); }
                int safe(Box b) { b.n=0; return update(b,b); }
                int invalidated(Box b, Box c) { b.next=c; c.n=0; set(b); return 1/c.n; }
                """)).containsExactly(5, 6);
    }

    @Test
    public void preservesCheckedNullableGetterWithoutBody() {
        SourceFile source = RuleTests.project(Map.of("Sample.java", """
                class Sample {
                    int test(Provider p, Provider q) {
                        int size = p.getValue() != null ? p.getValue().length() : 0;
                        return size + q.getValue().length();
                    }
                }
                """)).getFirst();
        MethodDeclaration method = source.nodesOf(MethodDeclaration.class).getFirst();
        FlowSummary getter = FlowSummary.unknown().withReturned(FlowValue.maybeNull("@Nullable", method));
        FlowInterpreter flow = new FlowInterpreter(call -> call.getNameAsString().equals("getValue")
                ? Optional.of(getter) : Optional.empty(), true);
        flow.run(method, Map.of());
        assertThat(flow.findings()).filteredOn(f -> f.kind() == POSSIBLE_NULL_DEREFERENCE)
                .extracting(f -> f.node().getBegin().orElseThrow().line).containsExactly(4);
    }

    @Test
    public void joinsSsaVersionsAndGuardsPartialOperations() {
        assertThat(lines(DIVISION_BY_ZERO, """
                private static int shift(int x) { int r; if (x > 0) r=x+1; else r=x-1; return r; }
                private static int guarded(int x) { return x == 0 ? 1 : 10 / x; }
                int yes(int n) { if (n > 0) return 1 / (shift(n) - n - 1); return 0; }
                int no(int n) { if (n <= 0) return 1 / (shift(n) - n + 1); return 0; }
                int safe(int n) { if (n > 0) return 1 / (shift(n) - n + 1); return 0; }
                int partial(int n) { return 1 / (guarded(n) - (n == 0 ? 1 : 10 / n)); }
                int possible(int n) { return 1 / (guarded(n) - (n == 0 ? 2 : 10 / n)); }
                """)).containsExactly(3, 4, 6);
    }

    @Test
    public void provesCongruenceInsideLoop() {
        assertThat(lines(DIVISION_BY_ZERO, """
                int even() { int r=0; for(int i=0;i<100;i+=2) r += 1 / (i%2); return r; }
                int odd() { int r=0; for(int i=1;i<100;i+=2) r += 1 / (i%2); return r; }
                """)).containsExactly(1);
    }

    @Test
    public void arrayReferenceContentsAndInBoundsIndexRanges() {
        assertThat(lines(DIVISION_BY_ZERO, """
                static final class Box { int value; }
                int range(int i) { int[] a={0,0,1}; if (i<0 || i>=2) return 1; return 10/a[i]; }
                int mixed(int i) { int[] a={0,1}; if (i<0 || i>=2) return 1; return 10/a[i]; }
                int nested(Box b) { Box[] a={b}; b.value=0; return 10/a[0].value; }
                int changed(Box b) { Box[] a={b}; b.value=0; a[0].value=1; return 10/b.value; }
                int filled() { int[] a=new int[3]; Arrays.fill(a,1); return 10/a[0]; }
                """)).containsExactly(2, 4);
        assertThat(lines(NULL_DEREFERENCE, """
                int empty() { String[] s = new String[1]; return s[0].length(); }
                int filled() { String[] s = new String[1]; s[0]="ok"; return s[0].length(); }
                """)).containsExactly(1);
    }

    @Test
    public void separatesFinallyAndReceiverUpdatesOnExceptionalPath() {
        assertThat(lines(DIVISION_BY_ZERO, """
                static final class Box {
                    int n;
                    void error() { n=0; throw new IllegalStateException(); }
                    void reset() { n=0; }
                    int own() { reset(); return 10 / n; }
                }
                int test(Box b) {
                    b.n=2;
                    try { b.error(); } catch (IllegalStateException ex) { return 1/b.n; }
                    return 0;
                }
                private static void guard(int x) {
                    try { if (x==0) throw new IllegalArgumentException(); } finally { int y = 1; }
                }
                int run(int x) {
                    try { guard(x); } catch (IllegalArgumentException ex) { return 1/x; }
                    return 0;
                }
                """)).containsExactly(5, 9, 16);
    }

    @Test
    public void honorsDestinationTypeForArrayAndFieldConversions() {
        String code = """
                static final class Box { double n; volatile int v; }
                double init() { double[] a={0}; return 1/a[0]; }
                double assign() { float[] a=new float[2]; a[1]=0; return 1/a[1]; }
                double field(Box b) { b.n=0; return 1/b.n; }
                int concurrent(Box b) { b.v=0; return 1/b.v; }
                """;
        assertThat(lines(NON_FINITE_ARITHMETIC, code)).containsExactly(2, 3, 4);
        assertThat(lines(DIVISION_BY_ZERO, code)).isEmpty();
    }

    @Test
    public void symbolicGetterAndArrayReadResolveAtCallSite() {
        assertThat(lines(DIVISION_BY_ZERO, """
                static final class Box { int n; int current() { return n; } }
                private static int first(int[] a) { return a[0]; }
                private static int read(Box b) { return b.n; }
                int getter(int x) { Box b=new Box(); b.n=x; return 10/(b.current()-x); }
                int field(Box b, int x) { b.n=x; return 10/(read(b)-x); }
                int array(int x) { int[] a={x}; return 10/(first(a)-x); }
                int safe(int x) { int[] a={x}; int[] b=a; b[0]=x+1; return 10/(first(a)-x); }
                int reassigned(int x) { Box b=new Box(); b.n=x; x++; return 10/(b.current()-x); }
                """)).containsExactly(4, 5, 6);
    }

    @Test
    public void projectsArrayLengthIntoCallee() {
        assertThat(lines(DIVISION_BY_ZERO, """
                private static int read(int[] a, int x) { return 1/(a.length + x - 10); }
                int bad(int[] values, int n) { if (values.length + n == 10) return read(values,n); return 0; }
                int ok(int[] values, int n) { if (values.length + n == 11) return read(values,n); return 0; }
                """)).containsExactly(2);
    }
}
